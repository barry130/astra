-- Astral v5.1 签到不可变覆盖账本（statistics 域）
-- 背景：统计口径 E1~E4 只能证伪不能证明；当前态无法证明历史窗口内未发生暂停/改版/晚绑定。
-- 本迁移落地 L1 转换账本：checkin_coverage_event 由数据库触发器在同一事务内捕获 6 张覆盖相关表的
-- 完整 before/after 白名单投影（明确 jsonb_build_object 列清单，绝不用整行 to_jsonb 减凭据键，
-- 未来新增列不会泄露），append-only（禁改禁删）。任何 Java 写入口（含无审计的日历/账号写口）都无法绕过。
-- L2 日结算：checkin_coverage_settlement（header：cohort 数 + 内容 hash + 事件链水位）+
-- checkin_coverage_plan（稠密账号×业务日行，planned=false 为墓碑，保证 cohort 密度可复核）。
-- 账本落地后统计读侧对"结算且链校验通过"的过去业务日给出 coverageComplete=true 与可计算的
-- coverageRate；当日/未来/账本启用（bootstrap）前的历史仍恒 false（推演，不是事实）。
--
-- 触发器行取号契约（区别于 Java SequenceMetaObjectHandler 常规填充）：
--   checkin_coverage_event 的主键由 checkin_coverage_next_id() 在 sequence_segment 行锁内取
--   GREATEST(current_max_value, max_value, MAX(表内已用 id)) + 1，并在同一事务内抬升
--   current_max_value 与 max_value。Java 号段内存缓冲的上界 = 行内 max_value，因此本取法
--   永不消费 Java 已保留号段，也不与 Java 后续发号重叠；不使用 BIGSERIAL。
--   settlement/plan 行仍由 Java 侧 SequenceMetaObjectHandler 按 checkin_coverage_settlement_id /
--   checkin_coverage_plan_id 正常填充（该专属内部 DB 入口的安全取号如上，写死在函数内）。

-- ============ 1) 取号函数与号段种子 ============

-- sequence_segment 在宿主基线迁移已存在，此处 IF NOT EXISTS 仅为独立 schema（真实 PG 测试
-- 夹具按文件逐个执行本迁移）兜底，生产环境为空转；列定义与宿主保持一致。
CREATE TABLE IF NOT EXISTS "sequence_segment" (
    "id" BIGSERIAL PRIMARY KEY,
    "biz_key" VARCHAR(128) NOT NULL,
    "min_value" BIGINT NOT NULL DEFAULT 1,
    "max_value" BIGINT NOT NULL,
    "current_max_value" BIGINT,
    "step" BIGINT NOT NULL DEFAULT 100,
    "version" BIGINT NOT NULL DEFAULT 0,
    "create_time" TIMESTAMP,
    "update_time" TIMESTAMP
);

CREATE OR REPLACE FUNCTION checkin_coverage_next_id(p_table TEXT) RETURNS BIGINT AS $fn$
DECLARE
    v_biz TEXT;
    v_cur BIGINT;
    v_max BIGINT;
    v_row BIGINT;
    v_id BIGINT;
BEGIN
    v_biz := p_table || '_id';
    SELECT COALESCE(current_max_value, 0), COALESCE(max_value, 0) INTO v_cur, v_max
      FROM sequence_segment WHERE biz_key = v_biz FOR UPDATE;
    IF v_cur IS NULL AND v_max IS NULL THEN
        -- 自愈：段行缺失时按项目惯例预留 [1, 1000000] 段后重新加锁读取。
        INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step)
        SELECT v_biz, 1, 1000000, 1000000, 100
         WHERE NOT EXISTS (SELECT 1 FROM sequence_segment WHERE biz_key = v_biz);
        SELECT COALESCE(current_max_value, 0), COALESCE(max_value, 0) INTO v_cur, v_max
          FROM sequence_segment WHERE biz_key = v_biz FOR UPDATE;
    END IF;
    EXECUTE format('SELECT COALESCE(MAX(id), 0) FROM %I', p_table) INTO v_row;
    v_id := GREATEST(v_cur, v_max, v_row) + 1;
    UPDATE sequence_segment
       SET current_max_value = v_id,
           max_value = GREATEST(COALESCE(max_value, 0), v_id),
           version = COALESCE(version, 0) + 1,
           update_time = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
     WHERE biz_key = v_biz;
    RETURN v_id;
END
$fn$ LANGUAGE plpgsql;

-- 统一事件追加（链证据核心）：在 sequence_segment 行锁内完成 取号 + 滚动链哈希 + 插入——
-- 追加全串行化、无并发分叉；该行锁持有至提交，故事件 id 严格按提交顺序分配（后取号者必须
-- 等待前者提交后才能获得锁）——这是围栏表 checkin_coverage_fence 定界与重放时间序的根基。
-- event.id 严格单调但允许缺口（事务回滚烧号、Java/触发器路径交错），链完整性由滚动 hash
-- 证明，绝不要求 id 连续；prev 取同锁内当前最大 id 行的 id 与 chain_hash。
-- 全部写入口（触发器/基线/未来维护）必须走本函数，禁止绕过直插。
-- 锁序（机制闭合）：捕获经 DEFERRABLE INITIALLY DEFERRED constraint trigger 在 COMMIT 阶段
-- 执行——业务语句与全部父行锁（site→account→definition/trigger/calendar）已按全序取得，
-- append 只取段行锁这一把锁、不查询/锁定任何源表，捕获路径结构性无环；与 002 的
-- ct_checkin_* binding 约束同语句时按触发器名字字母序（ct_* < trg_cov_*）binding 先执行，
-- "父行锁在前、段锁最后"全序在 COMMIT 阶段仍成立。进入本函数即置事务本地封口标记
-- （checkin.coverage_chain_sealed），六源表后续 DML 由 BEFORE STATEMENT 守卫在语句入口
-- 以 55000 fail-closed——杜绝 SET CONSTRAINTS ... IMMEDIATE 强制提前捕获后继续源写。
CREATE OR REPLACE FUNCTION checkin_coverage_capture_append(
    p_table_name TEXT, p_op TEXT, p_row_id BIGINT, p_site_id BIGINT,
    p_before TEXT, p_after TEXT) RETURNS BIGINT AS $fn$
DECLARE
    v_biz TEXT := 'checkin_coverage_event_id';
    v_cur BIGINT; v_max BIGINT; v_row BIGINT; v_id BIGINT;
    v_prev_id BIGINT; v_prev TEXT; v_hash TEXT; v_now TIMESTAMP;
BEGIN
    -- 链封口标记（事务本地）：本事务进入追加后，六源表后续 DML 由 BEFORE STATEMENT 守卫
    -- checkin_coverage_source_guard 在语句入口（取任何行锁之前）以 55000 fail-closed。
    -- 正常 deferred 路径追加发生在 COMMIT 阶段（其后无源语句），守卫零触发；防
    -- SET CONSTRAINTS ... IMMEDIATE 强制提前捕获后再取源表父行锁重新制造锁环。
    PERFORM set_config('checkin.coverage_chain_sealed', 'true', true);
    -- 锁序闭合（跨语句环消除）：本事务其余 deferred 约束（002 的 ct_checkin_* binding 断言 +
    -- DEFERRABLE FK fk_checkin_account_job）若在段锁之后才取锁，可与并发事务源阶段行锁构成
    -- "段锁→父行锁"反向等待环（例：T1 队列 [cap(site), FK(account→definition)] 先持段锁再等
    -- definition 行锁；T2 源阶段已持 definition 行锁、COMMIT 队列 cap 等段锁——成环）。
    -- 在取段锁之前按名把它们全部提前执行完毕（均为叶子校验、不再触发捕获；捕获触发器保持
    -- DEFERRED、不在此列，避免递归重排追加顺序），此后本事务 COMMIT 阶段唯一新增锁只剩
    -- 段锁。SET CONSTRAINTS 在触发器函数内执行的合法性由真实 PG 双连接回归证实。
    SET CONSTRAINTS ct_checkin_account_job_binding, ct_job_definition_checkin_binding,
        fk_checkin_account_job IMMEDIATE;
    SELECT COALESCE(current_max_value, 0), COALESCE(max_value, 0) INTO v_cur, v_max
      FROM sequence_segment WHERE biz_key = v_biz FOR UPDATE;
    IF v_cur IS NULL AND v_max IS NULL THEN
        INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step)
        SELECT v_biz, 1, 1000000, 1000000, 100
         WHERE NOT EXISTS (SELECT 1 FROM sequence_segment WHERE biz_key = v_biz);
        SELECT COALESCE(current_max_value, 0), COALESCE(max_value, 0) INTO v_cur, v_max
          FROM sequence_segment WHERE biz_key = v_biz FOR UPDATE;
    END IF;
    SELECT COALESCE(MAX(id), 0) INTO v_row FROM checkin_coverage_event;
    v_id := GREATEST(v_cur, v_max, v_row) + 1;
    UPDATE sequence_segment
       SET current_max_value = v_id,
           max_value = GREATEST(COALESCE(max_value, 0), v_id),
           version = COALESCE(version, 0) + 1,
           update_time = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
     WHERE biz_key = v_biz;
    SELECT id, chain_hash INTO v_prev_id, v_prev FROM checkin_coverage_event ORDER BY id DESC LIMIT 1;
    -- clock_timestamp()：语句真实执行时刻，比事务开始时刻（CURRENT_TIMESTAMP）更接近真实
    -- 写入；提交仍在其后——提交时刻的不确定性由围栏 checkin_coverage_fence 的保守区间收窄。
    v_now := (clock_timestamp() AT TIME ZONE 'UTC');
    v_hash := encode(sha256(convert_to(
        COALESCE(v_prev, '') || '|' || p_table_name || '|' || p_op || '|'
        || p_row_id::text || '|' || COALESCE(p_site_id::text, '') || '|'
        || COALESCE(p_before, '') || '|' || COALESCE(p_after, '') || '|'
        || to_char(v_now, 'YYYY-MM-DD HH24:MI:SS.US'), 'UTF8')), 'hex');
    INSERT INTO checkin_coverage_event
        (id, table_name, op, row_id, site_id, before_json, after_json, occurred_at, tx_id, chain_hash, prev_event_id)
    VALUES (v_id, p_table_name, p_op, p_row_id, p_site_id, p_before, p_after, v_now, txid_current(), v_hash, v_prev_id);
    RETURN v_id;
END
$fn$ LANGUAGE plpgsql;

-- 三张新表的号段段行（幂等；对齐"首次初始化预留 [1,1000000]、运行时从 1000001 起"惯例，
-- 同时满足"必须写显式 id/段行的迁移同迁移抬升 max_value"红线）。
INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step)
SELECT 'checkin_coverage_event_id', 1, 1000000, 1000000, 100
 WHERE NOT EXISTS (SELECT 1 FROM sequence_segment WHERE biz_key = 'checkin_coverage_event_id');
INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step)
SELECT 'checkin_coverage_settlement_id', 1, 1000000, 1000000, 100
 WHERE NOT EXISTS (SELECT 1 FROM sequence_segment WHERE biz_key = 'checkin_coverage_settlement_id');
INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step)
SELECT 'checkin_coverage_plan_id', 1, 1000000, 1000000, 100
 WHERE NOT EXISTS (SELECT 1 FROM sequence_segment WHERE biz_key = 'checkin_coverage_plan_id');
INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step)
SELECT 'checkin_coverage_fence_id', 1, 1000000, 1000000, 100
 WHERE NOT EXISTS (SELECT 1 FROM sequence_segment WHERE biz_key = 'checkin_coverage_fence_id');

-- ============ 2) L1 事件账本 ============

CREATE TABLE IF NOT EXISTS "checkin_coverage_event" (
    "id" BIGINT NOT NULL,
    "table_name" VARCHAR(64) NOT NULL,
    "op" VARCHAR(1) NOT NULL,
    "row_id" BIGINT NOT NULL,
    "site_id" BIGINT,
    "before_json" TEXT,
    "after_json" TEXT,
    "occurred_at" TIMESTAMP NOT NULL,
    "tx_id" BIGINT NOT NULL DEFAULT txid_current(),
    "chain_hash" CHAR(64) NOT NULL,
    "prev_event_id" BIGINT,
    "create_time" TIMESTAMP NOT NULL DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
    CONSTRAINT "pk_checkin_coverage_event" PRIMARY KEY ("id")
);
COMMENT ON TABLE "checkin_coverage_event" IS '签到覆盖不可变转换账本：6 张覆盖相关表的业务变更同事务白名单投影，只追加';
COMMENT ON COLUMN "checkin_coverage_event"."id" IS '主键ID（触发器经 checkin_coverage_next_id 取号，不消费 Java 号段）';
COMMENT ON COLUMN "checkin_coverage_event"."table_name" IS '被捕获表名；B 行为该表启用时刻的全行基线';
COMMENT ON COLUMN "checkin_coverage_event"."op" IS '操作：I-插入 U-更新 D-删除 B-该表全行基线';
COMMENT ON COLUMN "checkin_coverage_event"."row_id" IS '被捕获行主键；bootstrap 行为 0';
COMMENT ON COLUMN "checkin_coverage_event"."site_id" IS '站点归属（仅 site/account 两表可归属，其余为空）';
COMMENT ON COLUMN "checkin_coverage_event"."before_json" IS '变更前白名单投影（jsonb_build_object 文本；新增列不自动进入）';
COMMENT ON COLUMN "checkin_coverage_event"."after_json" IS '变更后白名单投影（jsonb_build_object 文本；新增列不自动进入）';
COMMENT ON COLUMN "checkin_coverage_event"."occurred_at" IS '变更发生时刻（UTC，事务内）';
COMMENT ON COLUMN "checkin_coverage_event"."tx_id" IS '捕获所在数据库事务 id（txid_current，默认填充）';
COMMENT ON COLUMN "checkin_coverage_event"."chain_hash" IS '滚动链哈希：sha256(prev.chain_hash|本行规范内容)，追加在段行锁内串行计算；id 允许缺口，链由哈希证明';
COMMENT ON COLUMN "checkin_coverage_event"."prev_event_id" IS '链前驱事件 id（同锁内取当前最大 id 行，首行为 NULL）；证明前驱锚，不要求连续';
CREATE INDEX IF NOT EXISTS "idx_checkin_coverage_event_1" ON "checkin_coverage_event" ("table_name", "row_id");
CREATE INDEX IF NOT EXISTS "idx_checkin_coverage_event_2" ON "checkin_coverage_event" ("occurred_at");

-- append-only 守卫：任何 UPDATE/DELETE 直接报错。
CREATE OR REPLACE FUNCTION checkin_coverage_event_no_mutate() RETURNS trigger AS $fn$
BEGIN
    RAISE EXCEPTION 'checkin_coverage_event 是 append-only 账本，禁止 %', TG_OP;
END
$fn$ LANGUAGE plpgsql;
DROP TRIGGER IF EXISTS "trg_checkin_coverage_event_guard" ON "checkin_coverage_event";
CREATE TRIGGER "trg_checkin_coverage_event_guard"
    BEFORE UPDATE OR DELETE ON "checkin_coverage_event"
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_event_no_mutate();

-- ============ 3) L2 日结算 ============

CREATE TABLE IF NOT EXISTS "checkin_coverage_settlement" (
    "id" BIGINT NOT NULL,
    "site_id" BIGINT NOT NULL,
    "business_date" DATE NOT NULL,
    "cohort_count" BIGINT NOT NULL,
    "planned_count" BIGINT NOT NULL,
    "covered_count" BIGINT NOT NULL,
    "coverage_complete" BOOLEAN NOT NULL,
    "coverage_rate" DOUBLE PRECISION,
    "plan_hash" VARCHAR(64) NOT NULL,
    "event_watermark_start" BIGINT NOT NULL,
    "event_watermark_end" BIGINT NOT NULL,
    "chain_hash_at_end" CHAR(64) NOT NULL,
    "prev_settlement_id" BIGINT,
    "settled_at" TIMESTAMP NOT NULL,
    "settle_source" VARCHAR(32) NOT NULL,
    "create_time" TIMESTAMP NOT NULL DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
    CONSTRAINT "pk_checkin_coverage_settlement" PRIMARY KEY ("id")
);
-- 幂等语义：complete=true 的结算是该日终态（应用层短路返回）；complete=false 的候选结算
-- 不锁死日幂等——重结算可在新围栏下补记已证行（旧行保留，读侧按 id 最大者取最新）。
-- 同站点并发结算由 settleDay 的 site 行 FOR UPDATE 串行化，无需 UNIQUE 兜底。
COMMENT ON TABLE "checkin_coverage_settlement" IS '签到覆盖日结算 header：cohort 密度 + 内容 hash + 事件链水位，只插入';
COMMENT ON COLUMN "checkin_coverage_settlement"."site_id" IS '站点ID';
COMMENT ON COLUMN "checkin_coverage_settlement"."business_date" IS '站点业务日（结算前一完整业务日）';
COMMENT ON COLUMN "checkin_coverage_settlement"."cohort_count" IS '稠密 cohort 行数（含 planned=false 墓碑）';
COMMENT ON COLUMN "checkin_coverage_settlement"."planned_count" IS '计划内账号数（rate 分母）';
COMMENT ON COLUMN "checkin_coverage_settlement"."covered_count" IS '已验证成果账号数（rate 分子）';
COMMENT ON COLUMN "checkin_coverage_settlement"."coverage_complete" IS '该日正向证据链是否成立（bootstrap 后完整业务日且链校验通过）';
COMMENT ON COLUMN "checkin_coverage_settlement"."coverage_rate" IS '覆盖率 = covered/planned；planned=0 时为 NULL（未计算而非 0%）';
COMMENT ON COLUMN "checkin_coverage_settlement"."plan_hash" IS '稠密 plan 行内容 hash（SHA-256，规范序）';
COMMENT ON COLUMN "checkin_coverage_settlement"."event_watermark_start" IS '结算依据事件链起始水位（含）；空区间合法（无事件日）';
COMMENT ON COLUMN "checkin_coverage_settlement"."event_watermark_end" IS '结算依据事件链结束水位（含）；链证据=chain_hash_at_end 对齐该行哈希，不要求 id 连续';
COMMENT ON COLUMN "checkin_coverage_settlement"."chain_hash_at_end" IS '结算时事件链在 watermark_end 行的滚动哈希（复核整链未被截断/篡改）';
COMMENT ON COLUMN "checkin_coverage_settlement"."prev_settlement_id" IS '同站点上一业务日结算行（链向）';
COMMENT ON COLUMN "checkin_coverage_settlement"."settled_at" IS '结算时刻（UTC）';
COMMENT ON COLUMN "checkin_coverage_settlement"."settle_source" IS '结算入口（CHECKIN_DAILY_SUMMARY）';
CREATE INDEX IF NOT EXISTS "idx_checkin_coverage_settlement_1" ON "checkin_coverage_settlement" ("site_id", "business_date");

CREATE TABLE IF NOT EXISTS "checkin_coverage_plan" (
    "id" BIGINT NOT NULL,
    "settlement_id" BIGINT NOT NULL,
    "site_id" BIGINT NOT NULL,
    "business_date" DATE NOT NULL,
    "account_id" BIGINT NOT NULL,
    "job_definition_id" BIGINT,
    "planned" BOOLEAN NOT NULL,
    "schedule_version" BIGINT,
    "calendar_state" VARCHAR(16),
    "create_time" TIMESTAMP NOT NULL DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
    CONSTRAINT "pk_checkin_coverage_plan" PRIMARY KEY ("id")
);
CREATE INDEX IF NOT EXISTS "idx_checkin_coverage_plan_1"
    ON "checkin_coverage_plan" ("site_id", "business_date", "account_id");
-- 稠密行按 settlement_id 归属：同一业务日允许多次结算（候选→已证补记），密度复核按
-- settlement_id 分组进行，不做 (site, date, account) 全局唯一。
COMMENT ON TABLE "checkin_coverage_plan" IS '签到覆盖日稠密计划行：账号×业务日逐行（含墓碑），只插入';
COMMENT ON COLUMN "checkin_coverage_plan"."settlement_id" IS '所属结算 header 行';
COMMENT ON COLUMN "checkin_coverage_plan"."account_id" IS '账号ID（当日 cohort 成员，含已归档）';
COMMENT ON COLUMN "checkin_coverage_plan"."job_definition_id" IS '账号绑定的任务定义ID（未绑定为空）';
COMMENT ON COLUMN "checkin_coverage_plan"."planned" IS '该日是否计划内（墓碑=false）';
COMMENT ON COLUMN "checkin_coverage_plan"."schedule_version" IS '结算时触发器调度版本（改版可证）';
COMMENT ON COLUMN "checkin_coverage_plan"."calendar_state" IS '日历口径状态（OPEN/EXCLUDED/UNKNOWN）';

CREATE OR REPLACE FUNCTION checkin_coverage_settle_no_mutate() RETURNS trigger AS $fn$
BEGIN
    RAISE EXCEPTION '% 是 append-only 结算数据，禁止 %', TG_TABLE_NAME, TG_OP;
END
$fn$ LANGUAGE plpgsql;
DROP TRIGGER IF EXISTS "trg_checkin_coverage_settlement_guard" ON "checkin_coverage_settlement";
CREATE TRIGGER "trg_checkin_coverage_settlement_guard"
    BEFORE UPDATE OR DELETE ON "checkin_coverage_settlement"
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_settle_no_mutate();
DROP TRIGGER IF EXISTS "trg_checkin_coverage_plan_guard" ON "checkin_coverage_plan";
CREATE TRIGGER "trg_checkin_coverage_plan_guard"
    BEFORE UPDATE OR DELETE ON "checkin_coverage_plan"
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_settle_no_mutate();

-- ============ 3b) 观察围栏（append-only） ============
-- 每行语义：seen_through（含）之前的事件 id 均已提交于 observed_at 之前。事件取号在
-- sequence_segment 行锁内进行且该锁持有至提交，故 id 严格按提交序分配；围栏写入时
-- MAX(id) 只见已提交行，不会覆盖未提交 id。结算尝试开始时先写围栏再读事件；verifyDay 用
-- [occurred_at, 最早覆盖该事件的围栏 observed_at] 作为提交时刻保守区间——区间跨业务日
-- 边界（dayStart/dayEnd）即该日不可证。无配置变更的正常日：前一结算围栏足以证明
-- dayStart 前全部已提交，可正向证明；当天有配置变更且无日内围栏的日保守判不可证。
CREATE TABLE IF NOT EXISTS "checkin_coverage_fence" (
    "id" BIGINT NOT NULL,
    "seen_through" BIGINT NOT NULL,
    "observed_at" TIMESTAMP NOT NULL,
    "create_time" TIMESTAMP NOT NULL DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
    CONSTRAINT "pk_checkin_coverage_fence" PRIMARY KEY ("id")
);
COMMENT ON TABLE "checkin_coverage_fence" IS '签到覆盖账本观察围栏：seen_through 前的事件均已提交于 observed_at 前；只追加';
COMMENT ON COLUMN "checkin_coverage_fence"."seen_through" IS '已观察提交的最大事件 id（含）';
COMMENT ON COLUMN "checkin_coverage_fence"."observed_at" IS '观察时刻（UTC）；被覆盖事件提交时刻的保守上界';
CREATE INDEX IF NOT EXISTS "idx_checkin_coverage_fence_1" ON "checkin_coverage_fence" ("seen_through");
DROP TRIGGER IF EXISTS "trg_checkin_coverage_fence_guard" ON "checkin_coverage_fence";
CREATE TRIGGER "trg_checkin_coverage_fence_guard"
    BEFORE UPDATE OR DELETE ON "checkin_coverage_fence"
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_settle_no_mutate();

-- ============ 4) 白名单投影函数（明确列清单；未来新增列不自动进入） ============

CREATE OR REPLACE FUNCTION checkin_coverage_proj_site(r "checkin_site") RETURNS TEXT
AS $fn$ SELECT jsonb_build_object(
    'id', r.id, 'site_code', r.site_code, 'name', r.name,
    'business_timezone', r.business_timezone, 'day_reset_at', r.day_reset_at,
    'enabled', r.enabled, 'archived_at', r.archived_at, 'version', r.version)::text
$fn$ LANGUAGE SQL STABLE;
-- checkin_account 凭据列（cookie_jar_cipher/browser_storage_cipher/access_token_cipher/
-- refresh_token_cipher/extra_secrets_cipher 等）永久排除，session/refresh/proxy 噪声列同样排除。
CREATE OR REPLACE FUNCTION checkin_coverage_proj_account(r "checkin_account") RETURNS TEXT
AS $fn$ SELECT jsonb_build_object(
    'id', r.id, 'site_id', r.site_id, 'label', r.label, 'expected_subject', r.expected_subject,
    'job_definition_id', r.job_definition_id, 'enabled', r.enabled,
    'archived_at', r.archived_at, 'version', r.version)::text
$fn$ LANGUAGE SQL STABLE;
CREATE OR REPLACE FUNCTION checkin_coverage_proj_definition(r "job_definition") RETURNS TEXT
AS $fn$ SELECT jsonb_build_object(
    'id', r.id, 'job_code', r.job_code, 'name', r.name, 'owner_namespace', r.owner_namespace,
    'handler_type', r.handler_type, 'status', r.status, 'archived_at', r.archived_at,
    'version', r.version)::text
$fn$ LANGUAGE SQL STABLE;
CREATE OR REPLACE FUNCTION checkin_coverage_proj_trigger(r "job_trigger") RETURNS TEXT
AS $fn$ SELECT jsonb_build_object(
    'id', r.id, 'definition_id', r.definition_id, 'name', r.name, 'type', r.type, 'status', r.status,
    'expression', r.expression, 'timezone', r.timezone, 'interval_seconds', r.interval_seconds,
    'anchor_at', r.anchor_at, 'window_start', r.window_start, 'window_end', r.window_end,
    'once_at', r.once_at, 'upstream_definition_id', r.upstream_definition_id,
    'calendar_id', r.calendar_id, 'calendar_version', r.calendar_version,
    'start_at', r.start_at, 'end_at', r.end_at, 'schedule_version', r.schedule_version,
    'misfire_policy', r.misfire_policy, 'misfire_grace_seconds', r.misfire_grace_seconds,
    'catch_up_limit', r.catch_up_limit, 'catch_up_age_seconds', r.catch_up_age_seconds,
    'jitter_seconds', r.jitter_seconds, 'archived_at', r.archived_at)::text
$fn$ LANGUAGE SQL STABLE;
CREATE OR REPLACE FUNCTION checkin_coverage_proj_calendar(r "job_calendar") RETURNS TEXT
AS $fn$ SELECT jsonb_build_object(
    'id', r.id, 'name', r.name, 'timezone', r.timezone,
    'excluded_weekdays', r.excluded_weekdays, 'enabled', r.enabled, 'version', r.version)::text
$fn$ LANGUAGE SQL STABLE;
CREATE OR REPLACE FUNCTION checkin_coverage_proj_calendar_date(r "job_calendar_date") RETURNS TEXT
AS $fn$ SELECT jsonb_build_object(
    'id', r.id, 'calendar_id', r.calendar_id, 'local_date', r.local_date,
    'action', r.action, 'remark', r.remark, 'version', r.version)::text
$fn$ LANGUAGE SQL STABLE;

-- ============ 5) 捕获函数与触发器 ============
-- INSERT/DELETE 全捕获；UPDATE 仅在覆盖相关列变化时捕获（排除 next_fire_at/last_materialized_at
-- 等运行时噪声，控制账本量）。捕获与源行变更同事务，无法被任何 Java 入口绕过。
-- 捕获走 DEFERRABLE INITIALLY DEFERRED constraint trigger：在 COMMIT 阶段（业务语句与全部
-- 父行锁已按全序取得之后）统一追加——源语句阶段零额外锁，捕获路径结构性无环；触发器名
-- 保持 trg_cov_* 前缀，字母序排在 002 的 ct_checkin_* binding 约束之后，同语句 binding
-- （父行校验）先于捕获（段锁）执行。
--
-- 源表写入守卫（BEFORE STATEMENT）：事务一旦经 capture_append 封口（checkin.coverage_chain_sealed），
-- 六源表的后续 DML 在语句入口——获取任何行锁之前——以 SQLSTATE 55000 fail-closed。防
-- SET CONSTRAINTS ... IMMEDIATE 强制提前捕获后再取源表父行锁重新制造锁环；正常事务捕获
-- 发生于 COMMIT 阶段、其后无源语句，守卫零触发。
CREATE OR REPLACE FUNCTION checkin_coverage_source_guard() RETURNS trigger AS $fn$
BEGIN
    IF current_setting('checkin.coverage_chain_sealed', true) = 'true' THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = '覆盖事件链已封口：本事务已追加 checkin_coverage_event，禁止再写源表',
            HINT = 'SET CONSTRAINTS ... IMMEDIATE 提前捕获后不可继续源写；请将配置变更拆分为独立事务';
    END IF;
    RETURN NULL;
END
$fn$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION checkin_coverage_capture_site() RETURNS trigger AS $fn$
DECLARE v_before TEXT; v_after TEXT;
BEGIN
    IF TG_OP = 'INSERT' THEN
        v_after := checkin_coverage_proj_site(NEW);
    ELSIF TG_OP = 'UPDATE' THEN
        v_before := checkin_coverage_proj_site(OLD);
        v_after := checkin_coverage_proj_site(NEW);
    ELSE
        v_before := checkin_coverage_proj_site(OLD);
    END IF;
    PERFORM checkin_coverage_capture_append(
        TG_TABLE_NAME, left(TG_OP, 1), COALESCE(NEW.id, OLD.id), COALESCE(NEW.id, OLD.id), v_before, v_after);
    RETURN COALESCE(NEW, OLD);
END
$fn$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION checkin_coverage_capture_account() RETURNS trigger AS $fn$
DECLARE v_before TEXT; v_after TEXT;
BEGIN
    IF TG_OP = 'INSERT' THEN
        v_after := checkin_coverage_proj_account(NEW);
    ELSIF TG_OP = 'UPDATE' THEN
        v_before := checkin_coverage_proj_account(OLD);
        v_after := checkin_coverage_proj_account(NEW);
    ELSE
        v_before := checkin_coverage_proj_account(OLD);
    END IF;
    PERFORM checkin_coverage_capture_append(
        TG_TABLE_NAME, left(TG_OP, 1), COALESCE(NEW.id, OLD.id), COALESCE(NEW.site_id, OLD.site_id),
        v_before, v_after);
    RETURN COALESCE(NEW, OLD);
END
$fn$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION checkin_coverage_capture_definition() RETURNS trigger AS $fn$
DECLARE v_before TEXT; v_after TEXT;
BEGIN
    IF TG_OP = 'INSERT' THEN
        v_after := checkin_coverage_proj_definition(NEW);
    ELSIF TG_OP = 'UPDATE' THEN
        v_before := checkin_coverage_proj_definition(OLD);
        v_after := checkin_coverage_proj_definition(NEW);
    ELSE
        v_before := checkin_coverage_proj_definition(OLD);
    END IF;
    PERFORM checkin_coverage_capture_append(
        TG_TABLE_NAME, left(TG_OP, 1), COALESCE(NEW.id, OLD.id), NULL, v_before, v_after);
    RETURN COALESCE(NEW, OLD);
END
$fn$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION checkin_coverage_capture_trigger() RETURNS trigger AS $fn$
DECLARE v_before TEXT; v_after TEXT;
BEGIN
    IF TG_OP = 'INSERT' THEN
        v_after := checkin_coverage_proj_trigger(NEW);
    ELSIF TG_OP = 'UPDATE' THEN
        v_before := checkin_coverage_proj_trigger(OLD);
        v_after := checkin_coverage_proj_trigger(NEW);
    ELSE
        v_before := checkin_coverage_proj_trigger(OLD);
    END IF;
    PERFORM checkin_coverage_capture_append(
        TG_TABLE_NAME, left(TG_OP, 1), COALESCE(NEW.id, OLD.id), NULL, v_before, v_after);
    RETURN COALESCE(NEW, OLD);
END
$fn$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION checkin_coverage_capture_calendar() RETURNS trigger AS $fn$
DECLARE v_before TEXT; v_after TEXT;
BEGIN
    IF TG_OP = 'INSERT' THEN
        v_after := checkin_coverage_proj_calendar(NEW);
    ELSIF TG_OP = 'UPDATE' THEN
        v_before := checkin_coverage_proj_calendar(OLD);
        v_after := checkin_coverage_proj_calendar(NEW);
    ELSE
        v_before := checkin_coverage_proj_calendar(OLD);
    END IF;
    PERFORM checkin_coverage_capture_append(
        TG_TABLE_NAME, left(TG_OP, 1), COALESCE(NEW.id, OLD.id), NULL, v_before, v_after);
    RETURN COALESCE(NEW, OLD);
END
$fn$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION checkin_coverage_capture_calendar_date() RETURNS trigger AS $fn$
DECLARE v_before TEXT; v_after TEXT;
BEGIN
    IF TG_OP = 'INSERT' THEN
        v_after := checkin_coverage_proj_calendar_date(NEW);
    ELSIF TG_OP = 'UPDATE' THEN
        v_before := checkin_coverage_proj_calendar_date(OLD);
        v_after := checkin_coverage_proj_calendar_date(NEW);
    ELSE
        v_before := checkin_coverage_proj_calendar_date(OLD);
    END IF;
    PERFORM checkin_coverage_capture_append(
        TG_TABLE_NAME, left(TG_OP, 1), COALESCE(NEW.id, OLD.id), NULL, v_before, v_after);
    RETURN COALESCE(NEW, OLD);
END
$fn$ LANGUAGE plpgsql;

-- 触发器注册（幂等重建）：捕获 = DEFERRABLE INITIALLY DEFERRED constraint trigger（每 op
-- 一个，UPDATE 保留列过滤 WHEN）；守卫 = BEFORE STATEMENT（三 op 合一，见上）。
DROP TRIGGER IF EXISTS "trg_cov_checkin_site_ins" ON "checkin_site";
CREATE CONSTRAINT TRIGGER "trg_cov_checkin_site_ins" AFTER INSERT ON "checkin_site"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_site();
DROP TRIGGER IF EXISTS "trg_cov_checkin_site_upd" ON "checkin_site";
CREATE CONSTRAINT TRIGGER "trg_cov_checkin_site_upd" AFTER UPDATE ON "checkin_site"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN ((OLD.business_timezone, OLD.day_reset_at, OLD.enabled, OLD.archived_at)
       IS DISTINCT FROM (NEW.business_timezone, NEW.day_reset_at, NEW.enabled, NEW.archived_at))
    EXECUTE FUNCTION checkin_coverage_capture_site();
DROP TRIGGER IF EXISTS "trg_cov_checkin_site_del" ON "checkin_site";
CREATE CONSTRAINT TRIGGER "trg_cov_checkin_site_del" AFTER DELETE ON "checkin_site"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_site();

DROP TRIGGER IF EXISTS "trg_cov_checkin_account_ins" ON "checkin_account";
CREATE CONSTRAINT TRIGGER "trg_cov_checkin_account_ins" AFTER INSERT ON "checkin_account"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_account();
DROP TRIGGER IF EXISTS "trg_cov_checkin_account_upd" ON "checkin_account";
CREATE CONSTRAINT TRIGGER "trg_cov_checkin_account_upd" AFTER UPDATE ON "checkin_account"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN ((OLD.site_id, OLD.job_definition_id, OLD.enabled, OLD.archived_at)
       IS DISTINCT FROM (NEW.site_id, NEW.job_definition_id, NEW.enabled, NEW.archived_at))
    EXECUTE FUNCTION checkin_coverage_capture_account();
DROP TRIGGER IF EXISTS "trg_cov_checkin_account_del" ON "checkin_account";
CREATE CONSTRAINT TRIGGER "trg_cov_checkin_account_del" AFTER DELETE ON "checkin_account"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_account();

DROP TRIGGER IF EXISTS "trg_cov_job_definition_ins" ON "job_definition";
CREATE CONSTRAINT TRIGGER "trg_cov_job_definition_ins" AFTER INSERT ON "job_definition"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_definition();
DROP TRIGGER IF EXISTS "trg_cov_job_definition_upd" ON "job_definition";
CREATE CONSTRAINT TRIGGER "trg_cov_job_definition_upd" AFTER UPDATE ON "job_definition"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN ((OLD.owner_namespace, OLD.handler_type, OLD.status, OLD.archived_at)
       IS DISTINCT FROM (NEW.owner_namespace, NEW.handler_type, NEW.status, NEW.archived_at))
    EXECUTE FUNCTION checkin_coverage_capture_definition();
DROP TRIGGER IF EXISTS "trg_cov_job_definition_del" ON "job_definition";
CREATE CONSTRAINT TRIGGER "trg_cov_job_definition_del" AFTER DELETE ON "job_definition"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_definition();

DROP TRIGGER IF EXISTS "trg_cov_job_trigger_ins" ON "job_trigger";
CREATE CONSTRAINT TRIGGER "trg_cov_job_trigger_ins" AFTER INSERT ON "job_trigger"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_trigger();
DROP TRIGGER IF EXISTS "trg_cov_job_trigger_upd" ON "job_trigger";
CREATE CONSTRAINT TRIGGER "trg_cov_job_trigger_upd" AFTER UPDATE ON "job_trigger"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN ((OLD.definition_id, OLD.type, OLD.status, OLD.expression, OLD.timezone,
           OLD.interval_seconds, OLD.anchor_at, OLD.window_start, OLD.window_end,
           OLD.once_at, OLD.upstream_definition_id, OLD.calendar_id, OLD.calendar_version,
           OLD.start_at, OLD.end_at, OLD.schedule_version, OLD.misfire_policy,
           OLD.misfire_grace_seconds, OLD.catch_up_limit, OLD.catch_up_age_seconds,
           OLD.jitter_seconds, OLD.archived_at)
       IS DISTINCT FROM
          (NEW.definition_id, NEW.type, NEW.status, NEW.expression, NEW.timezone,
           NEW.interval_seconds, NEW.anchor_at, NEW.window_start, NEW.window_end,
           NEW.once_at, NEW.upstream_definition_id, NEW.calendar_id, NEW.calendar_version,
           NEW.start_at, NEW.end_at, NEW.schedule_version, NEW.misfire_policy,
           NEW.misfire_grace_seconds, NEW.catch_up_limit, NEW.catch_up_age_seconds,
           NEW.jitter_seconds, NEW.archived_at))
    EXECUTE FUNCTION checkin_coverage_capture_trigger();
DROP TRIGGER IF EXISTS "trg_cov_job_trigger_del" ON "job_trigger";
CREATE CONSTRAINT TRIGGER "trg_cov_job_trigger_del" AFTER DELETE ON "job_trigger"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_trigger();

DROP TRIGGER IF EXISTS "trg_cov_job_calendar_ins" ON "job_calendar";
CREATE CONSTRAINT TRIGGER "trg_cov_job_calendar_ins" AFTER INSERT ON "job_calendar"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_calendar();
DROP TRIGGER IF EXISTS "trg_cov_job_calendar_upd" ON "job_calendar";
CREATE CONSTRAINT TRIGGER "trg_cov_job_calendar_upd" AFTER UPDATE ON "job_calendar"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN ((OLD.timezone, OLD.excluded_weekdays, OLD.enabled)
       IS DISTINCT FROM (NEW.timezone, NEW.excluded_weekdays, NEW.enabled))
    EXECUTE FUNCTION checkin_coverage_capture_calendar();
DROP TRIGGER IF EXISTS "trg_cov_job_calendar_del" ON "job_calendar";
CREATE CONSTRAINT TRIGGER "trg_cov_job_calendar_del" AFTER DELETE ON "job_calendar"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_calendar();

DROP TRIGGER IF EXISTS "trg_cov_job_calendar_date_ins" ON "job_calendar_date";
CREATE CONSTRAINT TRIGGER "trg_cov_job_calendar_date_ins" AFTER INSERT ON "job_calendar_date"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_calendar_date();
DROP TRIGGER IF EXISTS "trg_cov_job_calendar_date_upd" ON "job_calendar_date";
CREATE CONSTRAINT TRIGGER "trg_cov_job_calendar_date_upd" AFTER UPDATE ON "job_calendar_date"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN ((OLD.calendar_id, OLD.local_date, OLD.action, OLD.remark)
       IS DISTINCT FROM (NEW.calendar_id, NEW.local_date, NEW.action, NEW.remark))
    EXECUTE FUNCTION checkin_coverage_capture_calendar_date();
DROP TRIGGER IF EXISTS "trg_cov_job_calendar_date_del" ON "job_calendar_date";
CREATE CONSTRAINT TRIGGER "trg_cov_job_calendar_date_del" AFTER DELETE ON "job_calendar_date"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION checkin_coverage_capture_calendar_date();


DROP TRIGGER IF EXISTS "trg_cov_checkin_site_guard" ON "checkin_site";
CREATE TRIGGER "trg_cov_checkin_site_guard"
    BEFORE INSERT OR UPDATE OR DELETE ON "checkin_site"
    FOR EACH STATEMENT EXECUTE FUNCTION checkin_coverage_source_guard();
DROP TRIGGER IF EXISTS "trg_cov_checkin_account_guard" ON "checkin_account";
CREATE TRIGGER "trg_cov_checkin_account_guard"
    BEFORE INSERT OR UPDATE OR DELETE ON "checkin_account"
    FOR EACH STATEMENT EXECUTE FUNCTION checkin_coverage_source_guard();
DROP TRIGGER IF EXISTS "trg_cov_job_definition_guard" ON "job_definition";
CREATE TRIGGER "trg_cov_job_definition_guard"
    BEFORE INSERT OR UPDATE OR DELETE ON "job_definition"
    FOR EACH STATEMENT EXECUTE FUNCTION checkin_coverage_source_guard();
DROP TRIGGER IF EXISTS "trg_cov_job_trigger_guard" ON "job_trigger";
CREATE TRIGGER "trg_cov_job_trigger_guard"
    BEFORE INSERT OR UPDATE OR DELETE ON "job_trigger"
    FOR EACH STATEMENT EXECUTE FUNCTION checkin_coverage_source_guard();
DROP TRIGGER IF EXISTS "trg_cov_job_calendar_guard" ON "job_calendar";
CREATE TRIGGER "trg_cov_job_calendar_guard"
    BEFORE INSERT OR UPDATE OR DELETE ON "job_calendar"
    FOR EACH STATEMENT EXECUTE FUNCTION checkin_coverage_source_guard();
DROP TRIGGER IF EXISTS "trg_cov_job_calendar_date_guard" ON "job_calendar_date";
CREATE TRIGGER "trg_cov_job_calendar_date_guard"
    BEFORE INSERT OR UPDATE OR DELETE ON "job_calendar_date"
    FOR EACH STATEMENT EXECUTE FUNCTION checkin_coverage_source_guard();
-- ============ 6) bootstrap 全行基线 ============
-- 每表一行 op='B'：after_json = 该表全部现有行的白名单投影 jsonb 数组（行 id 升序，显式
-- ::text 匹配 capture_append 的 TEXT 参数），走同一滚动链。基线是事件重放的起点，必须全行
-- 投影——计数无法重建单行状态。幂等：已存在 B 行即返回 false。
-- 一致性：先按固定字母序对六表取 SHARE 锁（与 ROW EXCLUSIVE 冲突，阻断并发写），再查 B、
-- 再聚合——六段投影来自同一静止快照；并发 bootstrap 后进者在锁上排队，重查 B 后返回 false。
-- 首条 B 追加虽持有事件段锁，但段锁从不阻塞源表读，快照一致性完全由 SHARE 锁保证。
CREATE OR REPLACE FUNCTION checkin_coverage_bootstrap() RETURNS BOOLEAN AS $fn$
BEGIN
    LOCK TABLE "checkin_account" IN SHARE MODE;
    LOCK TABLE "checkin_site" IN SHARE MODE;
    LOCK TABLE "job_calendar" IN SHARE MODE;
    LOCK TABLE "job_calendar_date" IN SHARE MODE;
    LOCK TABLE "job_definition" IN SHARE MODE;
    LOCK TABLE "job_trigger" IN SHARE MODE;
    IF EXISTS (SELECT 1 FROM checkin_coverage_event WHERE op = 'B') THEN
        RETURN false;
    END IF;
    PERFORM checkin_coverage_capture_append('checkin_site', 'B', 0, NULL, NULL,
        (SELECT COALESCE(jsonb_agg(x.j ORDER BY x.rid), '[]'::jsonb)::text
           FROM (SELECT s.id AS rid, checkin_coverage_proj_site(s)::jsonb AS j FROM checkin_site s) x));
    PERFORM checkin_coverage_capture_append('checkin_account', 'B', 0, NULL, NULL,
        (SELECT COALESCE(jsonb_agg(x.j ORDER BY x.rid), '[]'::jsonb)::text
           FROM (SELECT a.id AS rid, checkin_coverage_proj_account(a)::jsonb AS j FROM checkin_account a) x));
    PERFORM checkin_coverage_capture_append('job_definition', 'B', 0, NULL, NULL,
        (SELECT COALESCE(jsonb_agg(x.j ORDER BY x.rid), '[]'::jsonb)::text
           FROM (SELECT d.id AS rid, checkin_coverage_proj_definition(d)::jsonb AS j FROM job_definition d) x));
    PERFORM checkin_coverage_capture_append('job_trigger', 'B', 0, NULL, NULL,
        (SELECT COALESCE(jsonb_agg(x.j ORDER BY x.rid), '[]'::jsonb)::text
           FROM (SELECT t.id AS rid, checkin_coverage_proj_trigger(t)::jsonb AS j FROM job_trigger t) x));
    PERFORM checkin_coverage_capture_append('job_calendar', 'B', 0, NULL, NULL,
        (SELECT COALESCE(jsonb_agg(x.j ORDER BY x.rid), '[]'::jsonb)::text
           FROM (SELECT c.id AS rid, checkin_coverage_proj_calendar(c)::jsonb AS j FROM job_calendar c) x));
    PERFORM checkin_coverage_capture_append('job_calendar_date', 'B', 0, NULL, NULL,
        (SELECT COALESCE(jsonb_agg(x.j ORDER BY x.rid), '[]'::jsonb)::text
           FROM (SELECT cd.id AS rid, checkin_coverage_proj_calendar_date(cd)::jsonb AS j FROM job_calendar_date cd) x));
    -- bootstrap 围栏：此刻已提交事件全部落在 seen_through 内（段锁提交序保证）。
    INSERT INTO checkin_coverage_fence (id, seen_through, observed_at)
    VALUES (checkin_coverage_next_id('checkin_coverage_fence'),
            (SELECT COALESCE(MAX(id), 0) FROM checkin_coverage_event),
            (clock_timestamp() AT TIME ZONE 'UTC'));
    RETURN true;
END
$fn$ LANGUAGE plpgsql;
