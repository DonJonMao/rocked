# 巡检协议验证

从仓库根目录执行。所有示例均为合成数据。独立的心跳示例 `device-heartbeat.example.json` 只说明设备状态。退单示例 `task-return.example.json` 单独演示未完成任务的退回。复检示例 `task-recheck.example.json` 是独立的 v2 派单。其余文件串成一次任务 `task-building4-0001`，按下列次序进行。

| 顺序 | 发送 | 接收方完成条件 | 应答 |
|---|---|---|---|
| 1 | `task-dispatch.example.json` | 验证任务快照并持久化 | `task-ack.example.json` |
| 2 | `step-asset.example.json` | 第 1 步核对资产码和明确勾选 | `step-asset-ack.example.json` |
| 3 | `photo-upload.example.json` 与 `photo-0001.png` | 手机核实归属、真实格式、尺寸、文件大小和 SHA-256，保存到当前步骤 | `photo-ack.example.json` |
| 4 | `step-complete.example.json` | 第 2 步保存原始读数 958、异常说明、故障时间和照片引用 | `step-complete-ack.example.json` |
| 5 | `step-review.example.json` | 第 3 步明确复核，同一事务提交完成记录、历史及本机归档 | `step-review-ack.example.json`、`task-complete.example.json` |

示例中 `chiller-pressure` 的上限为闭边界。冷机源表的 `chiller-03` 是开边界，实测 958 不能选正常。示例 PNG 仅用作主机验证，不能计入现场证据。

## 复检与退单（版本代码 6）

- 仅关联复检的 `task.dispatch` 使用 `version: 2`。普通派单、所有回执和报告版本不变。协议文件沿用原文件名。旧端拒收 v2，手机与眼镜须配套升级。版本代码 5 已有 v1 复检含完整字段时仍可读，手机重发时写 v2。版本代码 4 旧 Web 文件没有关联字段，无法与普通任务区分，请从新版 Web 的原记录重新导出复检。
- 手机缺原件时可发送带 `requestOriginal: true` 的 `photo.ack`，必须同时为 `accepted: false` 和 `retryable: true`。按任务、照片编号取回原件，重新校验冻结的步骤归属、字节数、摘要与尺寸。此动作不修改原检查结论。

- 普通派单无需扩展字段。复检派单同时携带 `recheckOf` 和非空的 `requiredPhotoStepIds`。原单号和本单号必须不同。补拍步骤必须属于该快照且不得重复，每项至少拍一张，原模板的更高要求仍有效。本次人员和日程独立记录。
- 手机通过 `task.return` 通知眼镜终止指定的未完成协同任务，重复通知不重复处理。离线时从手机历史重发，按任务编号核对原单和当前任务。该消息不用于撤回已完成归档。原件无法恢复且手机已创建本机复检时，可用 `replacementTaskId` 指定接续的复检单。仅释放原眼镜任务，手机本地记录与服务器的派单状态保持不变。手机和眼镜需同时更新。

## 重试和兼容

- `revision` 始终是从 1 开始的步骤序号。`commandId` 按 `ProtocolCommandIds` 生成，`messageId` 标记一次传输。新端为每次明确提交分配 `requestId`，在 `step.ack` 中原样回显。待确认重试必须复用已持久化的完整提交，包含原时间、照片、原始读数和 `requestId`。明确拒绝后再次编辑提交须换新标识。
- 旧 v1 记录可解码缺少 `requestId` 的请求。新提交遇到缺号或错号 ACK 不推进。两端应配套升级。无模板来源的旧机柜保持正常或异常，按原规则必拍。旧快照可读出原班次，新带日程任务只接受白班、夜班。
- 双端 `task.ack` 和 `photo.ack` 可带 `retryable`。失败不等于已接收。`task.complete` 即使提前到达仍要核对末步持久化结果。持续在线丢失终态可以用相同末步重查。相同编号改写内容无效。
- 自主巡检在本机生成 `mode=local` 报告，双端为 `phone`。只有私有构建中的现场映射能将 `demo` 设为 false。历史报告保留执行人、可选值班工程师、各项来源、标准与原始值。工程师姓名仅作记录，不是审批凭据。旧版服务器模型禁止额外字段，`encodeForUpload` 投影回 v1 时省略本机模式、演示标记、新的分项统计、工程师和请求编号。本机报告保留这些元数据。演练只能使用隔离测试环境，禁止向生产服务发送演示数据。

## 可复验命令

```sh
KIT="$(mktemp -d)"
unzip -q Glass3_Review_Kit.zip -d "$KIT"
node "$KIT/Glass3_Review_Kit/verify-web.mjs" > "$KIT/recheck.json"
cmp "$KIT/Glass3_Review_Kit/Glass3_Building4_Cases.json" "$KIT/recheck.json"
gzip -dc android/protocol/src/test/resources/Glass3_Building4_Cases.json.gz | cmp - "$KIT/recheck.json"
python3 "$KIT/Glass3_Review_Kit/verify-examples.py"
(cd android && ./gradlew :protocol:testDebugUnitTest :protocol:testReleaseUnitTest)
```

基准生成用 Node 24，Schema 检查用 Python 3 与 jsonschema 4。测试资源是附件原始 JSON 的无时间戳 gzip 副本。SHA-256 和目录哈希在 `Building4ParityTest` 独立核对。该测试读取 Android 库实际打包目录，遍历 1,184 条断言与 120 种派单组合。`ProtocolAcceptanceTest` 校验同一组协议示例，`PhonePersistenceTest.actualExampleSessionCommitsEvidenceAndReportBeforeTerminalAck` 另在 Robolectric 中执行手机存储和证据导出。

## 私有现场映射

```sh
umask 077
mkdir -p "$HOME/.inspection"
python3 android/build-catalog.py --sample "$HOME/.inspection/site.json"
python3 android/build-catalog.py --mapping "$HOME/.inspection/site.json"
python3 android/catalog-smoke.py
(cd android && ./gradlew -PsiteCatalog="$HOME/.inspection/site.json" :glass-app:assembleDebug)
```

样例默认 `demo=true`，保留原始 30 行 ID、设备名称和模板归属。按实物核对并填入每一行 `code`、`location`，在 `assignees` 填写实际人员编号和姓名。资产码支持 1–64 位英文字母、数字及 `_ . / : -`。程序检查编号唯一、模板错绑、资产名称和 ID 对应、字段缺失、演示内容误用。编号与现场实物对应关系需负责人独立核实。完成核实才可显式设置 `demo=false` 并重新执行校验。双端需使用同一份映射。台账和生成 APK 必须私有保管。未显式传入参数的构建始终恢复演示目录，已创建任务保留创建时的快照。
