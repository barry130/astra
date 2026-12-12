# 轻听服务端推荐 v2

Astral、qt-pc、qt-uniappx 使用本契约。云端数据用于推荐/FM，不提供客户端在线历史列表，不存音频与播放URL（共享曲库可保存经校验的公开封面 `picUrl` 仅用于后台展示）。首版不依赖 embedding、LLM、GPU、向量数据库。

## 客户端接口

上送完整样例：[qt-recommendation-batch-v2.json](qt-recommendation-batch-v2.json)。

App 使用 `Authorization: Bearer <token>` 和既有四个系统头（X-App-Ut / X-App-Version / X-Device / X-OS）。新推荐接口也兼容 satoken 请求头；同时携带时 satoken 优先，客户端不要混用两个账号的凭据。身份只来自会话，batchId/installationId 不能改变归属。管理端维持既有 Cookie/CSRF 或 satoken 认证方式。

| 方法与路径 | 用途 | 权限 |
| --- | --- | --- |
| POST /api/v1/app/recommend/listens/batch | 批量播放、元数据、特征补传 | user:qt:recommend:write |
| POST /api/v1/app/recommend/listens/anonymous-batch | 未登录匿名播放、元数据与特征贡献（按 installationId 隔离） | 公开（按 IP 限流 20 次/分钟） |
| POST /api/v1/app/recommend/features/status | 对账本机已有特征的补传资格与回执 | user:qt:recommend:write |
| GET /api/v1/app/recommend/daily?taste=heart&platforms=qq,wyy&limit=30 | 每日推荐 | user:qt:recommend:read |
| POST /api/v1/app/recommend/fm | 下一批 FM | user:qt:recommend:read |
| PUT /api/v1/app/recommend/preference | 喜欢/屏蔽/恢复中立 | user:qt:recommend:write |

建议10–20次播放或10–15分钟批发；最多200 plays、200 tracks、100 featureReports，总JSON ≤512KiB。可以只有 plays 或只有 featureReports，至少一类非空。上传/FM 每用户每分钟20次，daily/preference 30次。响应统一 `{code,msg,data,timestamp}`，先检查业务 code，再处理逐项确认。

### 播放与逐项确认

客户端累计真实 playing 时长，暂停/缓冲/seek 不计入。每次播放会话结束后只产生一条最终 event；不足30000ms 不入队。不能满30秒先上报一次、结束后改同一个 event。后端只作数值校验：30000–86400000ms，结束不早于开始，listenedMs 不超过墙钟间隔+2s，不重做客户端计时。

- endReason：completed / user_next / user_stop / playback_error / interrupted。
- playSource：manual / playlist / daily_recommend / fm / other。
- 业务时间为带偏移的 ISO-8601；允许离线补传，拒绝2000年前及超出当前时间5分钟的时间。timeZone 必须为有效时区，但不改变每日推荐日界。
- 去重键：登录态为（登录用户、play、eventId）或（登录用户、feature、reportId），与 batchId / installationId 无关，队列按账号隔离；匿名态为（installationId、kind、eventId），且按 `(installationId, songId)` 追踪该安装实例的合格播放资格，特征证据按 `(song_id, installation_id, evidence_key)` 独立保存。
- 重传相同 ID、相同内容返回 duplicate；同 ID 改内容返回 rejected/id_conflict。新增播放使用新 eventId；更新特征使用新 reportId、更晚 analyzedAt。
- 播放凭据和累计次数/时长/完成次数/首末时间在同一事务中提交；服务器失败或网络断开时重试原ID，不会多计。下游没有观察到<30s行为，因此不能据此推断负反馈。
- 有效 plays 先于 featureReports 处理。无特征不影响播放入库，格式错误的单条报告不阻塞有效播放；根JSON/版本/批量超限整批拒绝。

成功响应的 data 示例：

```json
{
  "batchId": "batch-001",
  "plays": [{"index":0,"id":"event-001","status":"accepted","code":null,"message":null}],
  "featureReports": [{"index":0,"id":"report-001","status":"retryable","code":"qualified_play_required","message":"send the qualified play first"}],
  "tracks": [{"index":0,"id":"song-001","status":"accepted","code":null,"message":null}]
}
```

index 对应请求中该类数组下标；不可只按 trackId 清队列。accepted / duplicate 清对应项；rejected 需隔离或修正，不能无限重试；retryable 保留原ID退避重试。qualified_play_required 的报告需先补送该账号的合格播放。只有成功业务响应中的逐项确认可用于删除队列；数据库故障不会返回假成功。

### 特征补传与旧缓存恢复

`POST /api/v1/app/recommend/features/status` 请求示例：

```json
{"items":[{"platform":"qq","trackId":"song-001","reportId":"report-001"}]}
```

响应 `data` 为按输入顺序排列的数组：

```json
[{"platform":"qq","trackId":"song-001","reportId":"report-001","qualified":true,"received":false}]
```

每次1–100项、请求体≤64KiB、每用户每分钟20次。`qualified` 表示当前登录账号已有该曲目的≥30秒合格播放，且平台字典仍启用；`received` 表示该账号的相同报告ID、相同平台与歌曲身份已有成功回执。账号由登录会话决定，接口仅对账客户端提供的键，不返回歌曲列表、播放次数、时长或时间。实现为一次平台字典读取和一条参数化批量索引查询。

两端在启动/后续队列刷新时扫描本地特征缓存，每轮最多100条、间隔至少2分钟并轮转；仅补传有资格且尚未成功的报告，不生成历史播放事件。旧缓存缺报告ID时在本地分配并保留；缺少有效采样/原始特征的旧自动分析缓存在下一次真实播放时重新分析，手动标签与服务端标签保持隔离。

回执须匹配batchId、数组下标与原始eventId/reportId，重复或非法下标不清队列。accepted/duplicate先持久化特征回执再删除待发项；永久拒绝和本地坏报文先保存原始数据、code、message，再移出发送队列，保存失败保留原队列。qualified_play_required停放等待资格对账；其它retryable按退避重试。旧后端对空style返回的invalid automatic source，在新对账接口可用后仅自动重试一次，ID保持不变。其它永久拒绝不自动循环发送。

PC的SQLite队列ID带账号与条目类型，线上reportId/eventId保持不变；移动端队列、合格播放标记和回执均按账号持久化。两端丢弃账号切换后的过期响应。推荐功能来源开关与上报独立，未识别到标签不影响合格播放上报。部署顺序建议Astral在前、客户端在后；对账接口尚未部署时，正常播放上报仍可继续。

### 歌曲与特征

platform 以服务端启用的「推荐音源平台」字典（qt_rec_platform）为准；初始值 qq/wyy/kg/kw/bili/bd（波点）/migu（咪咕音乐）/qs（汽水音乐）。咪咕沿用客户端现有编码 migu；新增汽水统一约定 qs。后续在「系统管理 → 字典管理」增加并启用字典项，下一批上报及下一次推荐请求自动支持，无需发版/重启。平台编码保持稳定，非空且最多16字符；local/podcast/broadcast 默认未注册，不接收。停用项不接受新的上报/筛选，也不进入后续推荐；既有历史保留。trackId 原样保留（包括bili分P），最多256字符；事件/报告/批次/设备ID最多64字符，建议UUID。不同平台不会按歌名合并。title/album 最多512字符，recordingVersion128，isrc32。artists 最多20项、每项256字符，单歌手字符串作为完整数组元素，不能暴力拆 AC/DC。

首次播放没有元数据也接受歌曲占位；无title前不参与推荐。tracks 仅在该账号（或匿名安装实例）存在合格播放（含本批）时接受，否则返回 `rejected/qualified_play_required`；只填空字段，不让客户端反复改写共享标题/歌手。可在重复 plays 批次中补齐 tracks；省略/null/空artists不擦除已存信息。`tracks` 与 `featureReports` 均可选携带 `picUrl`（仅允许公开域名或公网 IP 的 `http`/`https` 地址，≤2048 字符，拒绝控制字符、`userinfo`、本机/内网/保留网段地址），仅在曲目尚无封面时补填，后台展示时使用 `referrerPolicy="no-referrer"` 与懒加载。

统一32标签（原25标签 + 7个 Discogs 风格组标签）：pop, ballad, rock, metal, punk, indie, electronic, dance, lofi, ambient, hiphop, rnb, soul, funk, folk, country, guofeng, acg, jazz, blues, reggae, latin, classical, soundtrack, instrumental, brass-military, children, folk-world-country, funk-soul, hip-hop, non-music, stage-screen。多维多标签，非互斥分类。每报告0–15个已过客户端门槛的候选，score [0,1]；不凑数量。若曲目分析后仅包含 `["non-music"]` 单一标签，则不进入音乐推荐候选。

- PC 的 Discogs-EffNet 曲风报告按大类去重，同类取最高分，按分数降序一次提交最多 5 个有效正分候选。全部未知或零分时跳过曲风报告，合格播放仍独立上报。v2 接口保留原有 0–15 个候选的兼容范围。
- 服务端合并各来源证据后，从正分标签中按分数降序取前 5 个，同分按标签 ID 升序排列。取消原先的 0.25 截断，不补造标签。能量和速度分别依赖声学特征与可信 BPM，缺少相应证据时仍显示未知。
- 未识别到曲风时，`style` 可省略/null，也可传 `{"source":null,"candidates":[]}`（空候选也允许省略source）。候选非空时必须有合法source；空候选仍拒绝manual/server/text_hint等非法曲风来源。没有曲风候选不影响有效acoustic/BPM等字段的接收与分析。
- acg、guofeng 仅允许明确tag；DSP不允许 instrumental / 人声整曲判定。未知人声为 `{"value":"unknown","source":null,"score":null}`。
- source 顶层可省略，各字段仍保留来源；自动来源允许tag/model/dsp，language另允许text_hint。manual/server 在任何自动来源字段均拒绝，避免共享标签循环确认。个人手动标签继续留客户端。
- language：zh/ja/ko/en/und；文字线索不是已验证歌词语种，排序只弱参考，不作硬过滤。
- 模型来源要求真实 modelId/modelVersion。支持ced-tiny、apple-sound-analysis（Apple当前version1）与discogs-effnet；模型使用真实权重版本。rawTags最多12条，仅有模型身份时接受，缺稳定ID则省略，不编造。原始模型标签保留为证据，当前不跨引擎直接比较rawTags分数。
- tag可以没有sample/acoustic/featureVersion。声学缺项必须null/省略，不能补默认值；有声学值时要求acoustic-v1、sampleRateHz16000、durationMs6400、offsetMs有效。
- acoustic-v1：解码后Pre-EQ/Pre-音量/Pre-响度均衡，多声道均值单声道；rms线性[0,1]；crestFactor为100ms非静音块峰值/rms均值、截到12，线性[1,12]；centroidHz为1024-Hann/hop256、bin1..495幅度质心；flatness为bin12..360线性平坦度；onsetRate为62.5Hz通量峰值次数/秒；beatStrength为60–185BPM最佳lag自相关[0,1]。
- bands为同分母六频段功率占比：bin1..6 / 7..15 / 16..40 / 41..180 / 181..360 / 361..495；提供时六项齐全且和与1误差≤0.001。改变数学口径须升级featureVersion并先让后端支持。

## 每日推荐与FM

每日推荐按Asia/Shanghai日期、账号、口味taste、规范化平台集合和数量缓存，首次请求在服务器生成，无须午夜遍历全体用户。次日00:00到期；当天新数据不打乱已有推荐，显式屏蔽立即过滤缓存；探索快照还会按当前完整历史重新过滤已变为熟悉的歌手，保留recommendationId，不补入新歌。每日默认30、最多50首。空候选不缓存，补齐数据后可重试。

每日推荐、FM、管理端预览统一支持独立字段 `taste`（与 `mode=daily/fm/preview` 分开）：

| taste | 界面名称 | 服务端选歌规则 |
| --- | --- | --- |
| heart | 心动模式 | 根据收藏和近期、高频播放估算偏好，优先匹配曲风与听感，每位歌手最多 2 首 |
| familiar | 常听模式 | 按全部合格历史累计常听歌手，定向召回其作品并优先排序；辅以相近曲风、共同收听和热门；每歌手最多4首 |
| explore | 探索模式 | 只选择全部合格历史中未听过的歌手，同时结合曲风/声学相似度、共同收听及新鲜度排序；每歌手最多1首 |

省略或JSON null默认heart；空字符串、大小写变体及其他值返回业务码320。GET示例：`/api/v1/app/recommend/daily?taste=explore&platforms=qq,bd&limit=30`。响应回显taste，客户端的每日缓存也须区分taste。这里“未听过”指Astral收到的≥30秒合格播放，无法判断只在设备上保留或未上传的记录。

探索按完整历史检查，不受1000首近期/200首高频画像采样影响；跨平台相同歌手名可识别，数组中任一合作歌手听过即排除。仅去首尾空格、忽略大小写，不拆分`AC/DC`或单元素歌手字符串、不猜艺名别名；歌手缺失时不参与探索。排除条件在召回LIMIT前执行，候选不足返回短/空列表，不用熟悉歌手补齐。

每日推荐、私人 FM 和管理端预览只从活跃共享曲库 `qt_rec_song` 选歌。个人收藏和播放记录用于判断偏好，不单独提供候选。心动和常听模式允许选中已收藏或刚听过的共享歌曲，不因歌曲本身的收藏或已听状态额外加减分。探索模式保留陌生歌手限制。主动屏蔽始终生效。

画像读取 `qt_like_song` 未删除行（含已同步的歌单成员）及推荐偏好 like，按原始 platform+sid 匹配共享曲库并去重。仅有收藏歌单头或尚未进入共享曲库的歌曲暂不能参与，不额外请求音乐平台、不虚构播放。取消收藏影响下一次生成和管理预览，当日快照保持稳定。缺少有效个人信号时从全站候选冷启动，标记 coldStart。

FM请求：

```json
{"requestId":"c33612de-e789-4a6d-a668-3ef1a28684b7","taste":"familiar","platforms":["qq","wyy"],"limit":10,"excludeSongIds":["1000042"]}
```

requestId 每次新取一批换新值，重试保持原值和参数。24h 内相同请求返回同一结果，不同参数（包括 taste）拒绝。切换口味取新批次也必须换 requestId。最多 20 首，excludeSongIds 最多 200 项。内部 songId 按十进制字符串传递，避免 JS 精度丢失。排除客户端指定的歌曲、显式 block 和最近 20 个有效 FM 批次已推送的歌曲（跨口味）。候选不足返回短列表或空列表，不放松屏蔽条件。

响应data：

```json
{
  "recommendationId":"b48c5da9-f8f2-4384-80b6-e05eec06d6df",
  "mode":"daily","taste":"heart","date":"2026-12-08","ruleVersion":1,
  "coldStart":false,"status":"ready","expiresAt":1796745600000,
  "items":[{"songId":"1000042","platform":"qq","trackId":"song-002","title":"另一首歌","artists":["歌手"],"album":null,"durationMs":240000,"recordingVersion":null,"isrc":null,"score":0.76,"reason":"taste"}]
}
```

score 表示排序分数。新结果的 reason 为 taste/co_listen/popular/explore/familiar_artist，旧快照仍可能包含 favorite。无候选时 status=insufficient_candidates、items=[]。coldStart 指无有效个人兴趣样本。客户端仍按 platform+trackId 用既有音源解析播放，失效歌曲可在下一批 excludeSongIds 排除。合格播放回传 recommendationId，后端只对本用户确实收到的歌曲归因，无效 ID 丢弃归因但不丢合格播放。

显式偏好PUT请求 `{"platform":"qq","trackId":"song-002","value":"block"}`，value为like/block/neutral；幂等绝对状态，neutral清除偏好。仅接收共享库歌曲，不制造播放次数，不改全站标签。

## 服务端分析与容量边界

每用户/歌曲/证据家族(tag、dsp、model:模型ID)（匿名上报按安装实例/歌曲/证据家族隔离）只保留最近analyzedAt的完整报告，报告ID的精简去重凭据保留。每首歌最多聚合最近64份当前证据；同模型先平均，再按tag=1、model=.7、dsp=.3合并，重复引擎输出不会提高模型分数。原报告保留版本与rawTags，分歧不强行归成唯一曲风。

能量基线为 `0.4×beatStrength + 0.3×clamp(onsetRate/6) + 0.2×clamp((centroidHz-800)/2700) + 0.1×clamp((bpm-60)/120)`；有效覆盖权重≥.6才计算，缺项重新归一，否则unknown。默认阈值.35/.65；rms保留作诊断，不把母带响度直接当兴趣。BPM默认最低置信度.3，先剔除未达门槛的证据，再按来源权重×score选取；同分依次比较来源权重与analyzedAt。人声与语种排除unknown/und后采用相同排序，缺失score按0参与排序；text_hint权重为.15。较新但低置信度的报告不能覆盖另一份更可靠的有效信号。BPM<90 slow、90–125 mid、>125 fast；不直接平均半拍/双拍冲突。mood当前unknown，声学量不足以可靠推出治愈/伤感。

画像合并最多 1000 首近期、200 首高频、100 首最近收藏或主动喜欢的歌曲，全部累计数据仍保存。播放权重使用 log1p，默认半衰期 45 天，长期保留 .15 基础权重，收藏在画像内增加 2 点权重。取权重最高的 40 首作相似度样本。有曲风标签时，匹配度由最佳单曲相似度占 65%、整份画像的加权标签匹配占 35% 组成。缺少标签时沿用单曲相似度。

各路候选都经共享曲库过滤。热门最多 160 首、最新 80 首、6 个标签各 80 首、2 种能量各 60 首、按索引随机起点正向和回绕各 80 首、共同收听 200 首。常听模式另取 12 位常听歌手各 30 首。共同收听用一次查询从最多 10 首种子各找 20 位听众，取重合度最高的 30 人各 30 首近期歌曲，按共同听众数排序。心动模式日推和 FM 按匹配度 60%、歌手偏好 16%、共同收听 12%、热度 7%、随机扰动 5% 排序，预览提高随机扰动以便换一批。各模式按上述歌手配额控制多样性。

`V20261208004` 增加歌手规范化函数及 GIN 表达式索引，为常听歌手定向召回提供索引。歌手画像按当前用户全部历史聚合，成本随个人曲库增长。探索过滤可能检查多于返回上限的索引候选，以上数量仅限制召回结果，实际扫描行数取决于数据分布。

| 表 | 内容/增长 |
| --- | --- |
| qt_rec_song | 原始平台歌曲元数据、封面 `pic_url`、`catalog_active` 软归档标记及共享分析 |
| qt_rec_user_song | 每用户每歌曲一行累计次数、时长、首末时间 |
| qt_rec_event | 每play/report ID的永久去重摘要；play附最小行为信息 |
| qt_rec_evidence | 每用户/歌曲/来源家族一份最新分析 |
| qt_rec_anonymous_event | 匿名端按 `(installation_id, kind, event_id)` 的幂等去重账本 |
| qt_rec_anonymous_song | 匿名端按 `(installation_id, song_id)` 的合格播放资格与计数 |
| qt_rec_anonymous_evidence | 匿名端按 `(song_id, installation_id, evidence_key)` 的最新分析证据 |
| qt_rec_result | 每日/FM快照，过期7天后分批清理 |
| qt_rec_preference | 用户明确喜欢/屏蔽 |
| qt_rec_rule | 当前规则与版本 |

去重账本不能当普通日志随意删除，否则旧队列可能重复累计。快照清理后迟到播放仍累计，但不能保证归因。用户物理删除会FK级联删除私有记录；宿主逻辑删除不是物理清除。

1000日活、每人30–80次合格播放/日=3–8万事件/日，均值0.35–0.93次/秒；20次一批约1500–4000播放请求/日，另计补传/推荐。按播放账本含索引约0.8–1.2KB预算，24–96MB/日、0.7–2.9GB/月；还需当前特征、用户歌曲行、曲库、WAL、备份和余量。实际应通过pg_total_relation_size实测，这不是压测结论。轻负载可从2核4GB验证，与Astral其他插件同机优先4核8GB、至少80GB SSD。关注事务耗时、推荐延迟、CPU/IO、表增长再扩容。

## 管理与上线

导航入口为「轻听API → 曲风与推荐」页签，直达地址 /dashboard/qt?tab=recommendations；旧 /dashboard/qt/recommendations 自动跳转，不再显示独立侧栏入口。admin:qt:recommend:view查看，admin:qt:recommend:edit修改规则/重算、编辑/删除曲库与收听证据。仅有推荐查看权限的管理员也能看到轻听API入口及推荐页签，不会加载需要admin:qt:admin的版本/音源/加速管理接口。沿用宿主权限初始化和角色分配。管理路由均在/api/v1/admin/qt/recommend：overview、users(search/pageNum/pageSize)、catalog(platform/label/pageNum/pageSize)、users/{uid}/analysis(pageNum/pageSize)、users/{uid}/preview(nonce)、rules(GET/PUT)、reanalyze(POST,limit≤100)，以及编辑接口PUT/DELETE catalog/{songId}、PUT/DELETE users/{uid}/history/{songId}。

「选择用户」「收听记录」「共享曲库」分别使用服务端分页和 `TablePagination`（总数、页码、每页 10/20/50/100、快速跳页）。页签和筛选区固定在顶部，分页固定在各自面板底部，只有列表内容滚动。用户详情分为「兴趣与预览」和「收听记录」，窄屏通过「切换用户」返回列表。用户证据按 `last_played_at DESC, song_id` 稳定排序。

预览不计入真实 FM 已推送记录，支持心动、常听、探索。切换用户、平台、口味或刷新画像只清空旧预览，点击「生成推荐/换一批」才请求候选。前端每次点击生成新的 `nonce` 并作为查询参数传给服务端，服务端把该随机种子用于排序散列。请求携带 AbortSignal，切换条件或卸载时取消过期请求。页面区分未请求、加载、失败和空结果，翻页或刷新时保留当前列表并避免越界空页。

曲库删除是软归档（`catalog_active=FALSE`），保留历史播放、证据与去重账本，避免破坏推荐账本；编辑仅允许修改标题、艺术家、专辑、封面、时长、录音版本与 ISRC，平台 ID 和已完成分析不变。收听证据编辑仅修正次数、收听时长与完成次数，不反向修改全站歌曲热度；删除证据会删除该用户对应歌曲的累计历史与私有证据，并在有证据被删除时重新聚合该歌曲的共享分析，但不删除共享曲目本身。

每批上传仅查询一次平台字典，各条目复用同一集合；推荐/筛选每请求查询一次，无进程白名单缓存。每日推荐/FM不传platforms或传空数组时使用当前全部启用平台，传入非空数组时校验字典项，数量上限跟随字典。FM使用同一requestId重试时，默认平台集合新增不会造成参数冲突，已停用平台会从旧快照中过滤。前端平台下拉复用该字典，点击「刷新分析」即可更新。`bd`只负责曲目身份与推荐筛选，媒体解析由客户端实现。

规则version乐观锁防并发覆盖，调整后每分钟分批重算100首（仅重算 `catalog_active=TRUE` 的活跃曲目）；PG advisory lock协调多实例。过期快照每分钟最多清理500行。系统内置定时任务 `system:qt-recommend-empty-tag-cleanup`（处理器 `QT_RECOMMEND_EMPTY_TAG_CLEANUP`，每6小时触发一次，每批扫描最多200首并按需 `YIELD` 续跑）将已按当前规则完成分析但无推荐标签（`analysis_json IS NOT NULL AND tags_json = '[]'`）的共享曲目软归档（`catalog_active = FALSE`），保留历史播放与幂等账本；后续新特征分析若产生有效标签，会自动恢复活跃。字典负责展示32标签及平台、速度、能量、来源、推荐原因，显示名称可改，协议ID不改。

`V20261212001` 递增已有规则版本，触发活跃曲目按新规则分批重算。保留原规则参数、原始证据、历史播放和已归档状态。等待重算的曲目不参加空标签清理。

Flyway新增V20261208001/V20261208002/V20261208003（波点字典初始项）/V20261208004（三种推荐口味索引与原因）/V20261208005（咪咕、汽水字典初始项）/V20261208006（置信度选取修正：仅递增已有规则版本，保留参数与历史，让存量分析进入分批重算）/V20261211001（匿名上报与按安装实例隔离的去重/资格/证据表、封面 `pic_url`、`catalog_active` 软归档及部分索引、7个 Discogs 标签字典项、无标签曲库定时归档任务），基础七表均有plugin schema JSON、宿主序列INPUT实体与Mapper。正常部署自动迁移，不需要外部密钥或新基础设施。字典迁移只补缺失项，保留现有名称、排序、启停状态和ID。客户端需要完成真实时长计时、按账号持久化队列、逐项确认、接口功能开关及平台播放解析后才能端到端启用。

部署后，在现有角色管理中给需要启用推荐的 App 用户角色授予 `user:qt:recommend:read` 与 `user:qt:recommend:write`；后台查看、规则修改分别授予上面的 view/edit 权限。新接口不会绕过现有角色授权，撤权后同一会话立即拒绝调用。推荐接口的参数错误为业务码320，权限不足为403（`errorCode=COMMON005`），客户端不能仅判断HTTP 200。
