# 巡检报告同步接口约定

> 2026-11-17 服务器模式扩展：当前客户端依次执行本文的报告 POST、每张照片的 PUT、最后 finalize。**报告 POST 的 2xx 只代表元数据已接收，整份报告须在 finalize 2xx 后才标为 succeeded。** 接口实现见 [server/app.py](../server/app.py)，本机验证见[回环测试](../server/tests/README.md)。早期仅上传 JSON 的候选 APK 不能完成新增照片归档。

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

手机通过 `InspectionReportCodec.encodeForUpload` 生成兼容现有严格 v1 模型的副本。照片二进制不在 JSON 内。原始报告保留 `mode`、`demo`、各类状态统计、选填工程师和步骤请求标识。向现有服务器发送时省略这些扩展字段，避免旧服务器拒绝未知属性。`flaggedStepCount` 包括异常、关机、待机与不涉及，和单纯的异常数量有区别。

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

- 临时网络失败、408、429 或 5xx 按退避策略重试。中断后恢复过期发送状态，包括旧记录的发送时间缺失或小于等于零。
- 3xx 和其他 4xx 作为永久拒绝，不自动重发。查明并处理原因后，操作者可确认重新发送。成功项不得重置。
- 在已授权的环回测试替身分别验证重复元数据、照片上传中断、丢失最终响应、超大响应、证书不信任、跨域重定向、凭证过期和存储写入失败。
- 验收检查报告、照片和最终确认均唯一且任务归属一致。主机替身结果、手机确认和生产服务器接收需分开记录。
