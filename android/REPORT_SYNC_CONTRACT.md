# 巡检报告同步接口约定

## 受管模式与版本代码 7

眼镜直连和员工手机中转均由服务器授权。以 `/api/inspection` 为根路径，管理员调用 `POST /pairings` 签发与员工、终端绑定的一次性码。员工通过 `POST /sessions` 登录，用返回的短期 Bearer 访问本人任务。先持久化快照再 `POST /tasks/{id}/ack`。进度走 `POST /tasks/{id}/progress`，报告与原图仍按下述三阶段协议上传。退单申请走 `POST /tasks/{id}/return-request`，由管理员决定。详见 [接口、权限与恢复](../deploy/EMPLOYEE.md)。

下文的固定终端令牌、手机自行退单和本地导出规则仅适用于旧兼容模式及演练包。受管部署关闭固定终端令牌。

## 兼容协议

> 2026-11-17 服务器模式扩展：当前客户端依次执行本文的报告 POST、每张照片的 PUT、最后 finalize。**报告 POST 的 2xx 只代表元数据已接收，整份报告须在 finalize 2xx 后才标为 succeeded。** 接口实现见 [server/app.py](../server/app.py)，本机验证见[回环测试](../server/tests/README.md)。早期仅上传 JSON 的候选 APK 不能完成新增照片归档。

## 退单与恢复（版本代码 6）

手机分别记录现场执行、服务器回执和归档进度。现场完成与调度退单交错时保留已完成的现场报告和照片。上传遇到 409 需回到原派单服务按任务编号核对。只有明确的退单回执才能将同步项标为 `returned` 并停止归档，保留实际操作人、时间、原因。手机申请理由独立保留。普通冲突、查询失败都不能推断为已退回。眼镜上的手机确认只代表手机收到记录。

升级前备份原库和照片，停止旧版写入。新服务启动时在同一事务内完成数据库迁移至版本 2。仅排队和已领取的任务占用终端。旧服务不支持退单，升级时先更新服务，再更新手机和眼镜。

管理员或任务所属终端可向 `/api/inspection/tasks/{task_id}/return` 发送含 `reason` 的 POST，通过同一路径前缀的 `/status` 查询结果。退单保留首次操作人、原因、时间及已上传内容。确认退回后旧单号不可重派，迟到的领取确认、报告、照片和归档请求不能改写退单。已归档报告不可退回。

手机在原服务确认前保留待处理记录。丢失响应后重试或重新领取，管理台退单也需手机重新联网核对。离线眼镜还需收到对应的 `task.return`，可从手机历史重发。手机本地导入的未完成任务在本机退回，无需访问服务器。

## 0.2.1 的归档边界

服务器地址和会话凭证只允许手机领取与回传该服务的任务。它们不会把旧记录批量转为待上传报告。来源判定在首次保存时完成。

| 来源 | 手机端行为 |
| --- | --- |
| 本机演示、演示机柜、离线新建或文件导入 | 保留完整的本地报告、照片与导出功能。外部 JSON 中的地址、来源声明和 `demo=false` 均不能授权回传。现场标记还须通过私有台账校验 |
| 已确认的 HTTPS 领取 | 保存原服务地址的摘要。只有原地址能够接收对应的报告。领取后如会话已变化，须重新领取确认。明确声明 `demo=true` 的服务器任务不进入现场流程 |
| HTTPS 领取的 v1 任务缺少 `demo` | 可回传原派单服务。只有私有台账独立核对通过才能显示现场标记。否则手机提示“v1 任务 · 无现场标记”，本地报告保留原有保守的演示标记 |
| 0.2.0 和更早的记录、无法确认来源的积压单 | 保留原状态、完成时间和数据，不补发到新配置的服务。已成功项仍显示原状态。未完成项或积压单请单独核对原派单系统，必要时由管理人员另行安排复核 |

Room 从版本 3 升至 4 时只为同步表增加可空的 `serverBinding` 列，旧行留空。首次领取的地址摘要记录在手机私有任务快照中，完成时把地址摘要、任务 ID 和冻结报告内容绑定到同一事务中的队列行。该摘要用于检测错配，不能替代 HTTPS 身份验证或企业授权。历史重发和同号导入不更换归档地址。恢复、后台批处理、手动重试和网络请求均核对来源，未获授权的条目不占用发送批次。

版本代码 4 会在报告提交、每张照片发送和最终归档前分别核对当前会话。注销、到期或重新输入凭证后，旧批次停止启动后续请求，待重试记录仍可从本地恢复。已经发出的请求可能已被服务端处理，重新授权后按原任务编号幂等重试。手机先核验全单照片，再在每个 PUT 前读取单张有大小上限的原件，重新验证长度和 SHA-256，直接发送已核验的字节。被换图时保留原记录并停止归档，需先核对原始备份。

v1 服务器每项最多归档 30 张照片。手机新领取服务器任务时先检查必拍数量，超过上限会拒绝领取并保留原活动单。完成步骤时只计算该项选中的照片，允许重拍。超过上限时手机拒绝本次提交，眼镜收到回执后可在当前项核对并明确移除多余照片，再次提交。手机不会自行删减证据。文件导入和离线任务沿用原要求。

升级后仍能读取和重放已提交的旧步骤。若旧服务曾派发单项必拍超过 30 张的任务，已保存的该项仍按原必拍数量在本地处理。此类快照和旧版已提交的超限步骤无法通过当前 v1 服务器校验，请保留本地原件并联系派单方核对。手机本地完成不能作为服务器回执。

## 当前手机流程

在显式加载的私有配置中设置 `inspection.syncUrl`，例如 `https://example.invalid/api/inspection/reports`。只支持 HTTPS，禁止重定向、URL 中的用户信息、查询串和片段。无地址只保留手机本地记录。用于测试的明文环回替身不会成为生产配置。

用“输入或清除本次会话凭证”输入当前设备的短期令牌。令牌只驻留手机进程内，8 小时、进程退出或主动清空后需重新输入。旧 `inspection.syncToken` 不再编入 APK。无有效会话时不发请求，任务与待发记录保留。工作线程不能把退出本次执行当作已发送成功。

| 调用顺序 | 动作 | 允许记录的状态 |
| --- | --- | --- |
| 一 | POST /api/inspection/reports | 2xx 代表元数据接收 |
| 二 | PUT /api/inspection/reports/{taskId}/photos/{photoId} | 逐张发送与原始元数据相符的图片，按实际 MIME 指定 Content-Type。没有照片时跳过 |
| 三 | POST /api/inspection/reports/{taskId}/finalize | 2xx 后持久化整单同步成功 |

请求使用 `Authorization: Bearer <本次会话令牌>`。元数据为 UTF-8 JSON，`Idempotency-Key` 固定为原任务 ID。服务端应按租户与幂等键保存唯一结果，支持同内容重复请求。应用逐一校验照片大小、SHA-256 和引用关系。POST、PUT 及 finalize 根据 HTTP 状态判定结果，不把响应正文写入日志。领取服务器任务单独限制响应不超过 2 MiB。

## v1 元数据和本地报告

手机在核对待发送的原始报告及绑定后，通过 `InspectionReportCodec.encodeForUpload` 生成兼容现有严格 v1 模型的副本。照片二进制不在 JSON 内。原始报告保留 `mode`、`demo`、各类状态统计、选填工程师、步骤请求标识以及适用的本机复检关联 `recheckOf`。向现有服务器发送时省略这些扩展字段，避免旧服务器拒绝未知属性。`flaggedStepCount` 包括异常、关机、待机与不涉及，和单纯的异常数量有区别。

以下合成示例用于检查服务器数据模型。服务端实际接收还需匹配已派发的任务、模板和身份。

```json
{
  "schemaVersion": 1,
  "taskId": "example-chiller-01",
  "generatedAt": "2026-12-18T03:15:00+08:00",
  "status": "completed",
  "completedStepCount": 3,
  "totalStepCount": 3,
  "flaggedStepCount": 1,
  "template": {"id":"demo-template","name":"演示冷机","version":1},
  "asset": {"id":"demo-device","code":"SAMPLE-01","name":"演示冷机一","location":"演示区域"},
  "assignee": {"id":"demo-1","name":"演示巡检员"},
  "schedule": {"date":"2026-12-18","timeSlot":"03:00","shift":"夜班"},
  "steps": [
    {
      "step":{"id":"asset-confirm","type":"asset_check","title":"确认","instruction":"核验实物","requirements":{}},
      "completion":{"expectedStepId":"asset-confirm","revision":1,"confirmed":true,"assetCode":"SAMPLE-01"},
      "photos":[]
    },
    {
      "step":{"id":"pressure","type":"photo_check","title":"冷凝压力","instruction":"读取仪表","requirements":{"resultRequired":true,"abnormalNoteRequired":true},"fields":[{"id":"p","kind":"number","label":"冷凝压力","unit":"kPa","max":958,"maxExclusive":true}]},
      "completion":{"expectedStepId":"pressure","revision":2,"confirmed":true,"result":"abnormal","readings":{"p":"958"},"note":"已复核，等于上限","faultTime":"03:12","photoIds":[]},
      "photos":[]
    },
    {
      "step":{"id":"review","type":"review_submit","title":"复核","instruction":"核对记录","requirements":{}},
      "completion":{"expectedStepId":"review","revision":3,"confirmed":true},
      "photos":[]
    }
  ]
}
```

## 重试与验收

- 在 `android/` 运行 `./gradlew :phone-app:testDebugUnitTest --tests '*ReportOriginTest' --tests '*SubmissionParityTest'`。使用合成记录检查旧版数据库迁移、积压单零连接、重启、同地址投递范围及 11 个边界提交。以 `-PsiteCatalog=/绝对路径/合成台账.json` 运行时，应使用经过校验的独立测试映射。现场业务数据不得作为测试输入。
- 以下重试行为只适用于当前服务已授权的条目。临时网络失败、408、429 或 5xx 按退避策略重试。中断后恢复过期发送状态，包括旧记录的发送时间缺失或小于等于零。
- 3xx 和其他 4xx 作为永久拒绝，不自动重发。查明并处理原因后，操作者可确认重新发送。成功项不得重置。
- 在已授权的环回测试替身分别验证重复元数据、照片上传中断、丢失最终响应、超大响应、证书不信任、跨域重定向、凭证过期和存储写入失败。
- 验收检查报告、照片和最终确认均唯一且任务归属一致。主机替身结果、手机确认和生产服务器接收需分开记录。
