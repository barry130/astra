package com.astral.system.notify;

import com.astral.common.constant.NoticeConstants;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 通知事件注册表（代码注册，管理端只读）
 *
 * <p><b>为什么事件要写死在代码里</b>：事件的语义（何时触发、携带哪些数据、谁在调用）
 * 由发送方代码决定，不是运营可配的东西——把它做成自由文本就会出现「后台随便建事件、
 * 建完没人用、事件和模板对不上」的状态。代码注册事件 + 模板按 (事件 × 渠道) 绑定，
 * 两层各管各的：</p>
 *
 * <ul>
 *   <li>调用方（插件/告警引擎）：只写死事件码，如 {@link #QT_PASSWORD_RESET_CODE}；</li>
 *   <li>模板管理：后台新增/修改模板时 scene 必须选这里登记的事件、channel 必须是
 *       事件声明的渠道，且 variables 必须覆盖 payload 全部字段（发送侧按事件码解析模板，
 *       改文案不用动代码）；</li>
 *   <li>触发方（{@link NotifyEventDef#sender()}）：站内信的来源归属，随事件定义走，
 *       写入 {@code sys_notice.sender}。</li>
 * </ul>
 *
 * <p>新增事件的步骤：这里加一条定义（含 {@link NotifyEventDef#sender()} 触发方）→ 业务侧
 * {@code notifyPublisher.publish(事件码, payload)} → 管理端为该事件绑定模板 →
 * （如需插件可发）在通知中心配置该事件的订阅规则。</p>
 *
 * <p>演进路线：本注册表即未来消息中心「事件订阅规则」的事件源声明；
 * 阶段②③接入 SMS/站内信时扩展 {@link NotifyChannel}，阶段④规则表按事件码订阅。</p>
 */
public final class NotifyEventRegistry {

    /** 轻听：邮箱验证码（改密/找回密码）。客户端 POST /api/v1/app/user/email 传 body=该事件码 */
    public static final String QT_PASSWORD_RESET_CODE = "changePasswordByEmail";

    /** 系统告警：告警引擎 EMAIL 渠道通知（title=告警标题，content=告警内容） */
    public static final String SYSTEM_ALERT = "systemAlert";

    /** 反馈插件：反馈/需求状态变更通知提交人（payload.userId=提交人） */
    public static final String FEEDBACK_STATUS_CHANGED = "feedbackStatusChanged";
    /** 反馈插件：反馈/需求公开发布通知提交人 */
    public static final String FEEDBACK_PUBLISHED = "feedbackPublished";
    /** 反馈插件：管理员回复通知提交人 */
    public static final String FEEDBACK_ADMIN_REPLIED = "feedbackAdminReplied";
    /** 反馈插件：新反馈/需求提交，群发管理员（规则收件人 ROLE 展开） */
    public static final String FEEDBACK_NEW_SUBMISSION = "feedbackNewSubmission";
    /** 反馈插件：用户在反馈中回复，群发管理员 */
    public static final String FEEDBACK_USER_REPLIED = "feedbackUserReplied";

    /** 管理员调整用户角色后通知该用户（仅站内信）。 */
    public static final String USER_ROLES_CHANGED = "userRolesChanged";

    /** 触发方标识：轻听客户端（与 {@code sys_notice.sender} 同值域） */
    private static final String SENDER_QT = "qt";
    /** 触发方标识：宿主系统自身（告警、账号安全等） */
    private static final String SENDER_SYSTEM = "system";
    /** 触发方标识：反馈插件 */
    private static final String SENDER_FEEDBACK = "feedback";

    public static final String JOB_EXECUTION_FAILED = "jobExecutionFailed";
    public static final String JOB_CIRCUIT_OPENED = "jobCircuitOpened";
    public static final String JOB_CIRCUIT_RECOVERED = "jobCircuitRecovered";
    public static final String JOB_EFFECT_UNKNOWN = "jobEffectUnknown";
    public static final String CHECKIN_AUTHORIZATION_REQUIRED = "checkinAuthorizationRequired";
    public static final String CHECKIN_AUTHORIZATION_COMPLETED = "checkinAuthorizationCompleted";
    public static final String CHECKIN_DAILY_SUMMARY = "checkinDailySummary";

    private static final List<NotifyEventDef> EVENTS = List.of(
            jobEvent(JOB_EXECUTION_FAILED, "任务执行失败", "任务最终失败或已确认超时", "system"),
            jobEvent(JOB_CIRCUIT_OPENED, "任务熔断开启", "任务熔断器进入开启状态", "system"),
            jobEvent(JOB_CIRCUIT_RECOVERED, "任务熔断恢复", "任务熔断器恢复正常", "system"),
            jobEvent(JOB_EFFECT_UNKNOWN, "任务效果待核验", "外部动作效果尚未确认，需核验或人工处置", "system"),
            jobEvent(CHECKIN_AUTHORIZATION_REQUIRED, "签到账号需要授权", "账号凭据不可用且无法自动恢复", "checkin"),
            jobEvent(CHECKIN_AUTHORIZATION_COMPLETED, "签到账号授权完成", "目标站会话已验证", "checkin"),
            jobEvent(CHECKIN_DAILY_SUMMARY, "签到每日汇总", "按站点业务日汇总已验证成果与未完成账号", "checkin"),
            new NotifyEventDef(
                    QT_PASSWORD_RESET_CODE,
                    "找回密码验证码",
                    "轻听客户端邮箱验证码（修改密码/找回密码）。插件 qt 调用，验证码有效期 10 分钟",
                    List.of(
                            new NotifyEventField("code", "6 位数字验证码，有效期 10 分钟"),
                            new NotifyEventField("email", "收件邮箱（规则收件人可用 PAYLOAD_FIELD=email）")),
                    List.of(NotifyChannel.EMAIL, NotifyChannel.SMS, NotifyChannel.INAPP),
                    NoticeConstants.TYPE_NOTICE,
                    List.of(NotifyChannel.EMAIL),
                    SENDER_QT),
            new NotifyEventDef(
                    SYSTEM_ALERT,
                    "系统告警通知",
                    "告警引擎触发（/api/v1/admin/alert）。EMAIL 走模板渲染回退内置样式；SMS 走短信供应商池（systemAlert 短信模板必配，缺模板直接报 SMS002）；INAPP 按用户落库",
                    List.of(
                            new NotifyEventField("title", "告警标题（规则名/指标摘要）"),
                            new NotifyEventField("content", "告警内容纯文本，多行")),
                    List.of(NotifyChannel.EMAIL, NotifyChannel.SMS, NotifyChannel.INAPP),
                    NoticeConstants.TYPE_NOTICE,
                    List.of(),
                    SENDER_SYSTEM),
            new NotifyEventDef(
                    FEEDBACK_STATUS_CHANGED,
                    "反馈状态变更通知",
                    "feedback 插件触发：反馈/需求状态变更时通知提交人。订阅规则收件人建议 PAYLOAD_FIELD=userId",
                    List.of(
                            new NotifyEventField("feedbackId", "反馈ID"),
                            new NotifyEventField("userId", "提交人用户ID（INAPP 投递即收件人）"),
                            new NotifyEventField("feedbackTitle", "反馈标题"),
                            new NotifyEventField("statusName", "状态名（中文）")),
                    List.of(NotifyChannel.EMAIL, NotifyChannel.SMS, NotifyChannel.INAPP),
                    NoticeConstants.TYPE_NOTICE,
                    List.of(),
                    SENDER_FEEDBACK),
            new NotifyEventDef(
                    FEEDBACK_PUBLISHED,
                    "反馈公开发布通知",
                    "feedback 插件触发：反馈审核通过并公开发布时通知提交人",
                    List.of(
                            new NotifyEventField("feedbackId", "反馈ID"),
                            new NotifyEventField("userId", "提交人用户ID"),
                            new NotifyEventField("feedbackTitle", "反馈标题")),
                    List.of(NotifyChannel.EMAIL, NotifyChannel.SMS, NotifyChannel.INAPP),
                    NoticeConstants.TYPE_NOTICE,
                    List.of(),
                    SENDER_FEEDBACK),
            new NotifyEventDef(
                    FEEDBACK_ADMIN_REPLIED,
                    "管理员回复通知",
                    "feedback 插件触发：管理员回复反馈时通知提交人，站内信使用全部平台",
                    List.of(
                            new NotifyEventField("feedbackId", "反馈ID"),
                            new NotifyEventField("userId", "提交人用户ID"),
                            new NotifyEventField("feedbackTitle", "反馈标题")),
                    List.of(NotifyChannel.EMAIL, NotifyChannel.SMS, NotifyChannel.INAPP),
                    NoticeConstants.TYPE_NOTICE,
                    List.of(),
                    SENDER_FEEDBACK),
            new NotifyEventDef(
                    FEEDBACK_NEW_SUBMISSION,
                    "新反馈/需求提交通知",
                    "feedback 插件触发：新反馈/需求提交后群发管理员。订阅规则收件人建议 ROLE=ADMIN（按角色展开全部启用用户）；本事件只在管理端站内信呈现，平台填 app-windows 或 web 均可（管理端不按客户端平台过滤）",
                    List.of(new NotifyEventField("feedbackId", "反馈ID"), new NotifyEventField("feedbackTitle", "反馈标题")),
                    List.of(NotifyChannel.EMAIL, NotifyChannel.SMS, NotifyChannel.INAPP),
                    NoticeConstants.TYPE_NOTICE,
                    List.of(),
                    SENDER_FEEDBACK),
            new NotifyEventDef(
                    FEEDBACK_USER_REPLIED,
                    "用户回复反馈通知",
                    "feedback 插件触发：用户在反馈中回复后群发管理员。收件人建议 ROLE=ADMIN，站内信使用全部平台",
                    List.of(new NotifyEventField("feedbackId", "反馈ID"), new NotifyEventField("feedbackTitle", "反馈标题")),
                    List.of(NotifyChannel.EMAIL, NotifyChannel.SMS, NotifyChannel.INAPP),
                    NoticeConstants.TYPE_NOTICE,
                    List.of(),
                    SENDER_FEEDBACK),
            new NotifyEventDef(
                    USER_ROLES_CHANGED,
                    "用户角色变更通知",
                    "管理员增加或移除用户角色后通知该用户；事务提交成功后触发，相同角色重复保存不触发。收件人建议 PAYLOAD_FIELD=userId",
                    List.of(
                            new NotifyEventField("userId", "角色变更的用户ID"),
                            new NotifyEventField("addedRoles", "本次增加的角色名称，无则为空"),
                            new NotifyEventField("removedRoles", "本次移除的角色名称，无则为空"),
                            new NotifyEventField("changeSummary", "角色权限变更说明")),
                    List.of(NotifyChannel.EMAIL, NotifyChannel.SMS, NotifyChannel.INAPP),
                    NoticeConstants.TYPE_NOTICE,
                    List.of(),
                    SENDER_SYSTEM));

    private static NotifyEventDef jobEvent(String code, String name, String description, String sender) {
        return new NotifyEventDef(
                code,
                name,
                description,
                List.of(
                        new NotifyEventField("siteLabel", "站点标签"),
                        new NotifyEventField("accountLabel", "账号标签"),
                        new NotifyEventField("executionId", "执行 ID"),
                        new NotifyEventField("definitionId", "任务定义 ID"),
                        new NotifyEventField("userId", "通知接收用户 ID"),
                        new NotifyEventField("result", "执行结果"),
                        new NotifyEventField("reason", "错误类别"),
                        new NotifyEventField("occurredAt", "事件发生时间"),
                        new NotifyEventField("businessDate", "站点业务日期"),
                        new NotifyEventField("credentialVersion", "账号凭据版本"),
                        new NotifyEventField("suppressedCount", "静默窗口内抑制的事件数量"),
                        new NotifyEventField("successCount", "已验证成功账号数"),
                        new NotifyEventField("failedCount", "失败账号数"),
                        new NotifyEventField("waitingAuthCount", "待授权账号数"),
                        new NotifyEventField("missedCount", "漏签账号数"),
                        new NotifyEventField("detailUrl", "管理端详情链接")),
                List.of(NotifyChannel.EMAIL, NotifyChannel.SMS, NotifyChannel.INAPP),
                NoticeConstants.TYPE_NOTICE,
                List.of(),
                sender);
    }

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private NotifyEventRegistry() {}

    /** 全部已注册事件（管理端事件下拉/多选的数据源） */
    public static List<NotifyEventDef> list() {
        return EVENTS;
    }

    public static Optional<NotifyEventDef> find(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        return EVENTS.stream().filter(e -> e.code().equals(code)).findFirst();
    }

    public static boolean exists(String code) {
        return find(code).isPresent();
    }

    /**
     * 解析事件码/变量列表字段：优先按 JSON 数组解析，失败回退按逗号拆分。
     * <p>{@code allowed_scenes} 历史存储是逗号分隔，{@code variables} 是 JSON 数组，
     * 管理端写路径校验统一用这个宽松解析，两种存量格式都接受。</p>
     */
    public static List<String> parseList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = OBJECT_MAPPER.readValue(raw, new TypeReference<List<String>>() {});
            return parsed == null ? List.of() : parsed;
        } catch (Exception e) {
            return Arrays.stream(raw.replace("[", "")
                            .replace("]", "")
                            .replace("\"", "")
                            .split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
        }
    }

    /** 模板变量占位符：${varName} */
    private static final Pattern VARIABLE_PATTERN = Pattern.compile("\\$\\{([A-Za-z0-9_.\\-]+)}");

    /** 提取文本中 {@code ${var}} 形式的变量名（保序去重），模板变量校验的共同入口。 */
    public static List<String> extractVariables(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> found = new LinkedHashSet<>();
        Matcher matcher = VARIABLE_PATTERN.matcher(text);
        while (matcher.find()) {
            found.add(matcher.group(1));
        }
        return new ArrayList<>(found);
    }

    /** 变量名序列化为 JSON 数组串，保持 {@code sys_mail_template.variables} 的历史存储格式。 */
    public static String toJsonArray(List<String> values) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(values.get(i)).append('"');
        }
        return sb.append(']').toString();
    }

    /** 反馈双方的回复通知跨平台可见，平台定向统一为 all。 */
    public static boolean isFeedbackReply(String eventCode) {
        return FEEDBACK_ADMIN_REPLIED.equals(eventCode) || FEEDBACK_USER_REPLIED.equals(eventCode);
    }
}
