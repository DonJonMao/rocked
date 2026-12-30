# Glass 3 0.2.1 验收记录

## 2026-12-30 · 版本代码 7 管理端与员工端

服务端、Android、隔离网络和模拟 USB 结果见 [执行计划](../EXECUTION_PLAN.md)。员工模式按 [现场交接](FIELD_HANDOFF.md) 和 [员工验收表](SMOKE_TEST.md) 分别记录 USB、直连与手机中转。尚未完成眼镜真机验收。以下内容为旧版记录，不能用旧包摘要核验当前安装包。

## 2026-12-29 · 版本代码 6 源码复核

详细复现和测试范围见[执行计划](../EXECUTION_PLAN.md)。下方的私有包名、证书和摘要只描述历史构建。版本代码 6 须重新构建并按[真机验收表](SMOKE_TEST.md)检查。

- 先保存原单。眼镜显示手机已确认，只说明手机收到了现场记录。服务器退单后以实际回执为准，保留本地执行结果，未归档记录不得按已归档统计。
- 手机丢图时先在同一协同任务内请求原件。眼镜不会根据一条请求自动发送已关闭的历史任务原图。若任务已关闭，可以先通过已授权的 USB 取回原件核对。
- 双端都无法恢复时，从缺图记录建立关联复检，再核对新单号、执行人、日期、时段和班次。手机新建的补拍单只保存在本地。接续通知只释放尚在等待的眼镜任务，原服务器任务仍需单独核对。保留原单与补证单，不能用新照片改写旧报告。
- 版本代码 4 导出的 Web 复检文件需重新生成。先升级手机和眼镜再使用新版复检。旧版眼镜复检 ZIP 有照片但无清单时，参考[现场交接](FIELD_HANDOFF.md)的只读人工核对流程。

## 2026-12-19 · 版本代码 4

本轮从同仓库的 `glass3/0.2.1` 分支 `ad07d8104f532d61f965951749b6be80b84300cc` 继续，独立复核基线为 `680088e52dd6357ee2ec03e1391384dd106de1de`。附件 `Glass3_680088e_Regression_Kit (1).zip` 的 SHA-256 为 `66b9580a03b88f5113156097ef784f2c9ea93825e540c9f8bb4c642183f7eed6`，与同名无后缀包逐字节一致。下列证据均为主机结果。旧版本、原审查 01–23 项和现场待验项在后文保留。

### 当前私有安装包

构建机上的受控取件路径为 `/home/sn_maozhifang/rocked/android/.private/Glass3-Mac-0.2.1-build4-debug.zip`。同目录附同名 `.zip.sha256`。仅含眼镜 Debug APK，包名 `com.inspection.demo.glass`，版本 0.2.1（4），最低 API 29，目标 API 34，无原生库。手机模式另需配套手机应用及授权。旧包均保留，请按完整文件名与下表取件。

| 文件或签名 | SHA-256 |
|---|---|
| Glass3-Mac-0.2.1-build4-debug.zip | `afbccd436a8e6c38e152c7fdf87d1c8ffdfb8fcdd80233b0136c24027cc71f80` |
| apk/glass-app-debug.apk | `ae0435e0b363bbe94e6a433daca5df26e1182252835886c18876d7f6625fc091` |
| Android Debug 证书 | `54691e01b8330af8dc395e8dd1de0b193764161a8e31cd87c97bbf29aaa627f5` |
| 演示台账 | `9c04477cab2e113056dcdcf5dfe237fa469d7a2e709ea7a81235bd4c7e9602e5` |
| samples/synthetic.zip | `1dd16af565573ec919e2a05bba1831b63bf68f2b5b7fccbe87e2722832594d60` |

在 Mac 以已有 SSH 别名代入 `HOST`，也可通过其他已授权的私有通道取件。先核对整包，再在新目录核对载荷，按包内 README 准备 JDK 17、Android SDK Platform Tools、Build Tools 34 和 Python 3.8+。预检及升级前保留现有记录，禁止卸载、清数据或降级。

```bash
HOST='替换为已授权的构建机 SSH 别名'
ZIP=Glass3-Mac-0.2.1-build4-debug.zip
SUM=afbccd436a8e6c38e152c7fdf87d1c8ffdfb8fcdd80233b0136c24027cc71f80
umask 077
cd "$(mktemp -d "$HOME/Downloads/Glass3-XXXXXXXX")" &&
  scp "$HOST:/home/sn_maozhifang/rocked/android/.private/$ZIP" . &&
  printf '%s  %s\n' "$SUM" "$ZIP" | shasum -a 256 -c - &&
  unzip -q "$ZIP" && cd "${ZIP%.zip}" && shasum -a 256 -c SHA256SUMS
```

在 Linux 主机解压到含中文和空格的新目录，清单覆盖自身以外全部 16 项。比对构建 APK、包内脚本和手册，复核可执行位、apksigner v2 与 aapt2 信息。合成报告回读 11 步，冷机 958 kPa 异常、03:12、步骤关联、照片摘要及 PNG 实际解码 24×16 均正确。新脚本也可读取两份 0.2.0 及 0.2.1（3）包里的合成报告。证据见 `independent.log` 和 `old-samples.log`。

三份 `verify-Glass*.log` 分别记录 0.2.0 合并前、合并后和 0.2.1（3）升级至（4）的模拟 ADB 演练。使用同一最终 ZIP 复测只读、首装、同签升级、拒绝降级、异签和载荷篡改，全部通过。每次均使用包内的脚本重跑 7 项导出测试。取件副本与原件逐字节相同，文件权限 0600，旧包摘要未改变，见 `pickup.log`。实际运行计数和警告见[执行计划](../EXECUTION_PLAN.md)。

### 复现与改动

日志文件名相对于构建机私有目录 `~/rocked-021-recheck.cEDfcobd/`。本轮未改附件期待值、台账、协议示例、基准 gzip 或边界输入。按附件对基线做参考补丁适用性检查，保留现有生产代码中的历史回放、输入原值和来源校验。

| 目标 | 独立复现 | 修复与复验 |
|---|---|---|
| 错单、暂停与中止 | `base-glass.xml` 中取消、回工作台、中止、两种前项坏图及慢写共 6 项失败 | 保留建单前核对、取消空单、暂停查历史、选择原因并再次确认中止。重启恢复原草稿，原子写失败不释放，待手机回执及终态不能本机撤销。正常历史可导出。 |
| 前项坏图与拍摄归属 | 第 2 项交图后删图或同名换图，在后续终审、重启后都无法安全转出。另复现旧照片编号被复检占用、迟到回调错配、回调后换图 | 终审拒绝并指出项号和图号。待复查原单只读，复检以新 ID 重新核验、采集、确认。关联前复查请求、任务、当前步骤、原件和既有编号。清理时需确认无人引用。损坏的邻单保留原件，允许完好活动单拍照。见 `checkui-{before,after}.xml` 和 `neighbor-{before,after}.xml`。 |
| 镜腿、休眠与拍照 | 输入 122 仅存 1。新测在确认中止处按下、休眠、唤醒松开会误中止 | 暂停时取消未完成的按键。模拟镜腿 30 码中位数从 101 降至 59，错码 30/30 拒绝。B4-CHILLER-1 从 85 滑 21 击降至 39 滑 21 击。参见[逐码记录](GLASS3_SDK_NOTES.md#021-镜腿录入)。对照 `sdk.log` 核对实际 2.2.2-E 的媒体服务和 V2 拍照能力。未测真实广播顺序和耗时。 |
| 规则一致性 | `base.log` 和 `base.csv` 从 C0004 起共 86 个电气误收，与附件 CSV 相同。独立边界 Web 错 3 个、Python 错 4 个 | `final.log`、`final.csv`、`jvm.log`、`https-final.log`。Web 生成输入与附件、Kotlin 解压资源逐字节一致。1,184 例逐条相同，均为 547 允许、637 拒绝。另 11 例均为 4 允许、7 拒绝。全单校验断言拒绝原因。另验 120 组派单、12 份 Schema、机柜必拍、非法单 422 不入库和合法单归档。 |
| Web 数据和复检 | `web/before-13.log` 中 13 项失败。补全终审检查后，`web/reinspect-before-{unit,browser}.log` 复现已交项失图无出口 | 明确清除旧草稿多余字段，阻断非布尔确认、错误派单及残缺报告导出。仅移除当前失效引用，其他步骤照片不被删除。已交步骤坏引用可二次确认复检，原单、复检单和双份审计在同一 IndexedDB 事务写入。新单不带入工程师、草稿、照片或结论。写入失败可重试，过期确认被拒。缺少历史图像摘要，不能仅凭 Web 旧记录证明同尺寸替换前的内容。 |
| 手机上传与服务边界 | `phone/adjacent-before.xml` 复现元数据 POST 后同大小换图仍 PUT，`phone/session-before.xml` 复现清除会话后继续请求，`phone/limit-before.xml` 复现每项 31 张导致不可归档 | 对应 `*-after.xml` 已通过。逐次请求核验会话，发送前复查单张原件并直接发送已核字节。服务器单按实际选中引用检查单项上限 30，拒绝时仍可更正，不自动删图。文件导入保留 31 张回归。演示及来源未知积压不发送。已发出的请求不能撤回，历史超限记录需与派单方核对。见[同步约定](REPORT_SYNC_CONTRACT.md)。 |
| API 与旧回执 | `api/guard-before.log` 和 `api/dates-before.log` 共 27 个拒绝用例失败。严格解析后另发现 4 个旧回放失败及 OpenAPI 丢失类型 | 统一设备、班次、日期、人员、字段、选项和上下界，机柜新增步骤也须拍照。旧输入的兼容解析仅供查找匹配原回执，不能新增。见 `api/replay-before.log`、`api/openapi-route-before.log`、`api/typed-all.log` 和 `api/typed-console.log`。 |
| 离线报告取回 | `export-isolated-before.log` 和 `export-extended-before.log` 显示重算清单后仍误收错误资产、漏确认、958 误报正常、损坏 PNG 等 | `export-extended-after.log` 验证 13 类重算摘要的坏包均不得触发清理。脚本按包内快照复核状态、原因、读数与证据，单独通过原 1,184 和 11 例。模板和摘要来自同一份报告，无法独立证明原件来源。Mac 仍需对照可信台账和成片检查。 |

### 待现场验证

按[一页验收单](MAC_FIRST_RUN.md)先做只读预检。企业 SDK 2.2.2-E 建议 OTA 1.25.e005-20261016-150203 或以上，消费版须另核对可安装范围和服务支持。macOS、授权眼镜的型号、系统、API、ABI、SDK 授权、实际按键与休眠、厂商相机写入私有目录、成片、USB 导出及覆盖升级保留原数据均未实测。手机 AK/SK、蓝牙与 P2P、正式签名、真实台账及真实服务也未验证。详见[现场表](SMOKE_TEST.md)。

---

## 历史记录 · 0.2.1 版本代码 3

2026-12-18，在同一仓库的独立工作树、分支 `glass3/0.2.1` 上从 `680088e52dd6357ee2ec03e1391384dd106de1de` 开发。按二轮复核包先在原版复现，核对参考补丁，再分项补测。下面的“通过”限主机。原 0.2.0 的两套交付摘要、23 项审查记录和现场缺口保留在下方。

## 本地交付与签名（0.2.1）

私有演练版仅含眼镜 Debug APK，包名 `com.inspection.demo.glass`，0.2.1（3），最低 API 29，target 34，无原生库。受控取件位置为构建机 `~/rocked/android/.private/Glass3-Mac-0.2.1-debug.zip`，同目录有 `.zip.sha256`。请通过已有授权的文件通道取件。独立比对 ZIP 摘要，再解压到新目录。按包内 README 或[首轮验收单](MAC_FIRST_RUN.md)先校验清单，指定唯一已授权眼镜并使用下表证书只读预检。由持有人确认后才可加 `--install`。请先导出已有报告，不卸载、不清数据。

| 文件或签名 | SHA-256 |
|---|---|
| Glass3-Mac-0.2.1-debug.zip | `b3226dd91ba2265f2e29608855a6148e842aa5278a63e798fdabbfd155f3768b` |
| apk/glass-app-debug.apk | `3d151a53688e92f80c6c8faa46fe91507a90a4c25df8d4dbd46dbd426e324be6` |
| Android Debug 证书 | `54691e01b8330af8dc395e8dd1de0b193764161a8e31cd87c97bbf29aaa627f5` |
| 内置演示台账 | `9c04477cab2e113056dcdcf5dfe237fa469d7a2e709ea7a81235bd4c7e9602e5` |
| samples/synthetic.zip | `407505a7cf47ed6c477119b557e7ae89f8d6ef34e10f173c9dd1a693ab2830fb` |

## 复现、修复与回归

| 项目 | 修复前或风险 | 当前主机验收与证据 |
|---|---|---|
| P0 本机退出 | 原版无法到达取消、中止和暂停回工作台入口 | `GlassUiTest` 通过错设备返回修改、取消再建、暂停查历史和恢复原草稿。建单检查日期、时段、班次、人员。已有进度时选择原因并再次确认，只有原子写成功后才释放任务。完成、中止、取消和待复查分列。 |
| P0 快照兼容 | 不能给中止单补完成时间，写入中断不能释放或覆盖原单 | 测旧 0.2.0 活动、完成和中断记录，重建 Activity 后重读磁盘。校验 serial、内容和任务 ID。保存失败可重试，原草稿、照片及历史不覆盖。损坏 JSON 原件保留，阻止新建，完好历史可查。 |
| P0 前序照片 | 原版第 2 项交图后缺图或同名替换，终审被挡且没有恢复路径 | 测热运行和重启，终审及逐项查看均指明项号和图号。当前项可重拍，前项只读，可留待复查并关联新 ID。复检创建中断可从历史恢复，重新核验、采集、确认，旧照片与结论不带入。中止单不计成功、无完成报告、不参与同步。 |
| P0 双端 | 不能借本机中止绕过手机确认。末步新建待发记录只查当前项会漏掉前序坏图 | 手机草稿、待 ACK 和待终态均拒绝本机作废。末步入队前复核整单，损坏时无待发记录，恢复原始字节后才可入队。已发后若原件再损坏仍需核对原手机和备份，不能强行完成。 |
| P0 三端规则 | C0004 起有 86 个电气“不涉及”被模型误收，另 11 例中 Web 错 3、Python 错 4 | 按模板先校验类别和原因，再决定能否免读数。十进制且有限，枚举保留原值，拒绝额外字段和隐藏故障时间。冷机 958 kPa 正常拒绝，异常有说明及 03:12 通过。完整基准见下表。 |
| P0 回传 | 给积压演示单后配服务与凭证，改前触发一次隔离回环连接 | `ReportOriginTest` 改后连接数 0。Room v3 升 v4 保留记录，仅初次从授权服务领取的任务可绑定原服务、任务和报告。演示、文件导入、自建和未知旧单留在本机。另测合成现场映射、持久化、进程恢复、队列及 v1 兼容。详见[同步契约](REPORT_SYNC_CONTRACT.md)。 |
| P1 镜腿 | 30 码操作中位数 101，慢写输入 122 后只剩 1 | `TempleInputTest` 实际分发模拟按键，30 码中位数 59，错码全部拒绝。B4-CHILLER-1 从 85 滑 21 击到 39 滑 21 击。测 256 字符、删除、连续按键、慢写、跨页双击、休眠与重建。详见[逐码记录](GLASS3_SDK_NOTES.md#021-镜腿录入)。 |
| P1 相机 | 原版厂商失败只返回布尔结果，已改名后取消曾残留无归属照片 | 核对 SDK 2.2.2-E AAR，先探测媒体服务及 V2 拍照能力。测权限、能力、数字错误码、超时、尺寸和路径不符、坏图、重复和迟到回调。只认当前任务、步骤和请求。保留选拍放弃及必拍阻断。详见[SDK 核对](GLASS3_SDK_NOTES.md)。 |
| 额外问题 | 清空日期再选执行人抛出缺少 date。拒权回调在慢写中提前重绘。复核页看坏图无恢复入口 | `neighbor-before.xml` 中三项失败，`neighbor-after.xml` 同三项通过（含双端末步）。拒权和服务超时立即失效请求，等编辑落盘再提示。另测复核页直接复检、数值页录入指数、加号和空格，异常改正常清时间。 |
| Web 与 API | 生产预览切步时短暂继承上一步结果，旧版自定义首末照片步骤有互斥的结果输入。历史幂等回放、错绑和离线任务编号冲突也需防护 | 切步首帧问题改前连续 3 次复现，改后定向检查 6 次通过。旧草稿显式清除不适用的结果，保留照片和备注。另复现并阻断 10 种非法源表导入，保留旧机柜、单设备范围及 v1 省略排班的合法报告。新报告校验快照和归属，非法状态 HTTP 422 且不落库。同终端同摘要历史回放保持幂等，已占用编号拒绝重用。 |
| 交付完整性 | 原清单仅覆盖 APK，新增清单测试失败 | 每次构建生成独立私有目录。清单涵盖自身以外全部 16 项，含安装、导出、手册、构建信息和两种样例。主机在中文及空格路径解压验签，演练两份旧包升级、首装和拒绝路径。 |

## 同一组输入的结果

用附件 Node 脚本重新生成的 JSON 与原件和仓库 gzip 解压内容逐字节一致，SHA-256 为 `c678b3b909d3bb5d6e7175318cb083af6896e648ab3dbbb6bf9d2d497fc3136b`。12 个模板、30 台设备、135 个内部项，另有 120 种派单组合。使用演示台账定义和合成读数。Kotlin 和 Python 以其余项正常的完整报告检查校验原因，Web 另测完成命令及持久化。

| 输入 | Web 允许 / 拒绝 | Kotlin 允许 / 拒绝 | Python Report 允许 / 拒绝 | 差异 |
|---|---|---|---|---|
| 原版 1,184 例 | 547 / 637 | 547 / 637 | 633 / 551 | Python 86 |
| 0.2.1 原 1,184 例 | 547 / 637 | 547 / 637 | 547 / 637 | 0 |
| 0.2.1 独立 X01–X11 | 4 / 7 | 4 / 7 | 4 / 7 | 0 |

X01–X06 和 X10 拒绝。X07、X08、X09、X11 允许。分别验证 `1e2`、` +12.50 `、异常 958 和“自动”的原值。手机另以 `SubmissionParityTest` 走实际完成和 Room 重读。四号楼内部步骤均无必拍要求，机柜必拍、证据损坏和导出另测。未用这 1,184 例推断硬件行为。

## 本机证据与待验条件

- 构建机私有目录 `~/rocked-021-check/` 保留 `baseline.log`、`base.csv`、`glass-before.xml`、`extra-before.xml`、`neighbor-*.xml`、`phone/origin-*.xml`、`temple/`、`manifest-before.log` 和 `webapi/` 的复现结果。修复后见 `final-parity.log`、`final-diff.csv`（仅表头）、`final-jvm.log`、`delivery/junit/`、`delivery/host.log`、`delivery/package.log` 和 `delivery/verify*.log`。各测试执行数、环境与警告见[执行计划](../EXECUTION_PLAN.md)。
- 0.2.1 和两份 0.2.0 APK 均经独立摘要、apksigner v2 及包名核验，证书一致。合成包回读 11 步、chiller-03 异常 958 kPa、03:12 和 24×16 PNG，照片摘要和归属一致。此处只验证升级前置条件、模拟 ADB 路由及旧快照读取。Linux 主机没有 macOS 环境和已授权真机，未实测安装、原数据保留、系统按键、休眠、实拍、厂商进程写私有目录、USB 取回和清理。
- 企业版核对实际系统、OTA、API、ABI、SDK 授权。2.2.2-E 推荐 OTA 1.25.e005-20261016-150203 或以上。消费版需厂商确认原生安装、镜腿及媒体服务支持范围。手机 AK/SK、蓝牙/P2P、正式签名、真实台账和真实后端另列[现场验收](SMOKE_TEST.md)，本轮未接入。

---

## 历史记录 · Glass 3 0.2.0

2026-12-18，开发起点为 `9a82ba770547b1143316b95a181d9f2e5650e861` 加工作区已有的服务器、手机和协议修改。审查参照为 `b26fb0b`。起点已有部分有限数和异常读数检查，缺少报告中提及的部分手机恢复类，因此以实际代码、附件基准和新增回归测试为准。合并前后的安装包分别记录。最新回归计数见[执行计划](../EXECUTION_PLAN.md#合并远端后的验证)。本轮 APK、私有配置、日志与截图仅在本地留存。

**当前只完成主机验收。** 检查到的 USB ADB 接口为 0，未访问个人设备。实际型号、固件、API、ABI、镜腿和系统按键行为、相机服务、文件跨进程可读性、SDK 激活、蓝牙、P2P 和真机升级均未测。没有经核实的正式签名和企业参数。Debug 限授权演练，Release 未签名，不可安装。

## 本地交付与签名（合并后）

本次提交对应的私有单机包为 `android/.private/Glass3-Mac-0.2.0-merged-debug.zip`。包名 `com.inspection.demo.glass`，版本 0.2.0（2），最低 API 29。Linux 主机解压后校验 16 个文件，验证 APK、台账样例和合成报告，并以模拟 adb 复验只读预检、首装和同签名覆盖。安装方法见 [Mac 交接](FIELD_HANDOFF.md)。现场记录请使用下面这组摘要。

| 对象 | SHA-256 |
|---|---|
| ZIP | `6515093aec07417d9ba6458ee7bab75ab2e9cc3739d83ed898545b445dff8536` |
| 眼镜 Debug APK | `87dec1699e45290815e28bc10696194864c3842b719153bc95296a92c742a12f` |
| Android Debug 证书 | `54691e01b8330af8dc395e8dd1de0b193764161a8e31cd87c97bbf29aaa627f5` |

## 本地交付与签名（合并前）

本次包位于 `android/.private/Glass3-Mac-0.2.0-debug.zip`。解压目录同名，须整体保留。Linux 上在含中文和空格的目录解压后用 `shasum -a 256 -c SHA256SUMS` 核对 16 个文件，并验证 shell 权限及语法、无设备只读验包、证书锁定和合成报告。另以解压后的安装脚本、真实 APK 和模拟 adb 验证默认只预检、明确安装及同签名覆盖，见 zip-mock-install.log。详见 [Mac 安装、升级与取回](FIELD_HANDOFF.md)及[官方 SDK 核对](GLASS3_SDK_NOTES.md)。

| 对象 | 核对值 |
|---|---|
| ZIP SHA-256 | `3acb982b05575ca942e5476be89b519dfa7e2bb3826eb476b9b11e09439dc605` |
| 眼镜安装包 | `apk/glass-app-debug.apk`，`com.inspection.demo.glass`，0.2.0（2），API 29 起，target 34，无原生 ABI 限制 |
| 眼镜 APK SHA-256 | `909148284a26cab1df762600a442e3c1575ac1138a2fe39ad8c00ed76af0a7cb` |
| 证书 SHA-256 | `54691e01b8330af8dc395e8dd1de0b193764161a8e31cd87c97bbf29aaa627f5`，Android Debug，apksigner 验证 v2 通过 |
| 内置演示目录 SHA-256 | `9c04477cab2e113056dcdcf5dfe237fa469d7a2e709ea7a81235bd4c7e9602e5` |
| 合成报告 | `samples/synthetic.zip`，SHA-256 `e3bbfb64a07c5bd81131fb93e27f6f5eb706c9014d6270597cf34fec4fad13be`。11 步，chiller-03 报 958 kPa 异常、03:12。Pillow 读回合成 PNG 24×16，摘要和归属相符 |
| 台账配置 | `samples/site-example.json` 通过 `python3 android/build-catalog.py --mapping 文件名`。该样例仅说明映射格式，SAMPLE 编号没有装入当前包。参见 [私有构建](README.md) |
| 手机主机检查包 | `android/.private/debug-xion39vs/apk/phone-app-debug.apk`，`com.inspection.demo.phone`，0.2.0（2），API 24 起，同一 Debug 证书，SHA-256 `9c00bfa5e92c2e1b12b4caddc43a39e9810c6eeecbe76b11eef9d8cae163c182`。缺少企业参数，未装入单机 ZIP |

两端 Release 均已组装并执行无签名检查。脚本用一次性测试证书单独验证变体选择，未把它用于交付。正式签名需完整私有配置及独立核实的证书指纹。下一步在源码 android 目录执行 `./package-release.sh --glass-only --field-config inspection.properties --cert-sha256 "$CERT"`，不能以调试证书代替。第一次设备只读核验在解压目录执行 `./install-mac.sh --glass "$GLASS"`。

## 按审查号复现与验收

下表各项均已改代码。证据列只描述主机验证或源码核对。现场编号对应 [未执行的现场表](SMOKE_TEST.md)，使用同一 APK 摘要逐项填写。以下测试类在三个模块的 `src/test/java` 目录下。两端同名的 MainActivity 分属 glass 和 phone 包。

| 编号 | 优先级与复现动作 | 实施与本轮主机证据 | 现场待验 |
|---|---|---|---|
| 01 | P0 横屏、泵双字段和长标题 | 移除 Manifest 强制横屏。TempleScreen 每页最多三行，GlassDisplayTest 实测逻辑画布 480×640、160/320 dpi 时焦点纵向均为 356–422、422–488、488–554。长文另分页 | A3/A6 光学可读性 |
| 02 | P0 聚焦拍照却完成、长按及双通道 | TempleKeys 按代次绑定按下与抬起，左右只移动，确认只激活所选项。物理有序广播与滑动分开。GlassRecoveryTest 覆盖跨页抬键、重复与双通道，GlassUiTest 通过 Activity 发键 | A3 固件实际顺序、长按保留动作 |
| 03 | P0 无触屏输入、重启无法核对 | TempleEditor 支持符号、小数、退格、拼音首字母分组常用字及短语。GlassUiTest 验证资产错码、AHU 自定义、双字段泵、冷机 958、03:12、复核并查图。记录与照片只读，旧版缺失引导查原手机 | A2/A4/A7/B2 |
| 04 | P0 非有限、意外选项、阈值、类别 | StepValidator 与 TaskGuard 共享模板上下文。Building4ParityTest 真实生产校验零差异，另测 C0009/10、C0694/95、C0952/57、缺说明与证据，拆分旧断言 | B1/B2 |
| 05 | P0 隐藏确认值串步 | Job.candidate 对内部项显式完成记录确认，首末独立勾选。冷机 UI 拒绝未确认首末项，核对最终报告每条 confirmed | A2/A7 |
| 06 | P0 未开始、暂停、退后台时空控件反写 | 用绑定任务、步骤和持久版本保存模型，每次编辑串行落盘。GlassUiTest 编辑中重建、暂停后两次 Activity 重建并读盘、暂停失败、第二单空草稿通过 | A6/A9/B4 |
| 07 | P0 超时后改 Y 仍发 X | 待确认页只读，允许重发原副本。GlassUiTest 推进时钟 9 秒、重试、重建，GlassRecoveryTest 对比原值和请求号 | C2 |
| 08 | P0 同一步拒绝两次、旧回执晚到 | revision 保持步骤序号。新提交 UUID、原样重试和手机回显。以持久化 pending 判定，不由命令号单独挡回执。两次拒绝、迟到成功及无标识成功均有断言，旧请求仅对旧待发项匹配 | C3 两端配套升级 |
| 09 | P0 末步 ACK 与终态乱序或丢失 | 提前终态随快照保存。超时主动原样重发末步，旧版无明细时以 task.resume 重查。GlassRecoveryTest 验证未确认不能换单。GlassUiTest 模拟保持同一连接，推进时钟并解码重发报文，核对收到终态后停发。PhonePersistenceTest 验证 B 活动时仅取 A 原终态 | C3 在线丢包与断连 |
| 10 | P0 A、B 完成后重导 A | UUID 建单。PhoneTaskStore 在 Room 事务中核对活动、历史、队列并原子归档。PhonePersistenceTest 对比时间、内容、同步成功和历史重放，另测多实例 | C5 |
| 11 | P0 选拍后立即提交、延迟授权、无回调 | 请求与任务、步骤、token 绑定，30 秒超时且不自动重拍。GlassUiTest 验证拒绝、退后台、重拍、明确放弃、旧机柜必拍。GlassRecoveryTest 注入无响应和重复回调 | A5/B3/B4 成像、系统权限 |
| 12 | P0 暂时拒绝及清队列失败 | 原图、确认状态和待发引用共用原子快照。GlassRecoveryTest 验证临时拒绝保留、永久拒绝要求处理、确认重开不复发。手机事务失败由原流重试 | C4 |
| 13 | P0 先流后元数据、同名或跨任务冲突 | PhonePhotoInbox 按任务、步骤、大小、摘要和流标签关联，歧义隔离，临时文件随机命名，正式证据按任务、照片及内容摘要派生私有文件名。PhonePersistenceTest 覆盖同 ID 跨单、乱序、重复、坏图、失败重试，GuardRegressionTest 拒绝未来步骤 | C4 SDK 文件与流 |
| 14 | P1 心跳或连接替换操作提示 | 独立状态行和错误行，GlassDisplayTest 在滑动中反复发连接状态并对比错误，GlassUiTest 在本机任务中推进模拟时钟 60 秒，真实 SDK 心跳待验 | A3 真实心跳 |
| 15 | P1 同名自动连接、空扫描、永久拒绝 | RokidPhoneTransport 显示设备名及地址尾号，用户选择，区分控制与文件通道、超时与重连。DispatchRetryControllerTest 验证暂缓退避、永久拒绝和对应成功停止。厂商扫描分支仅编译与代码核对 | C1/C2 同名设备、拒权、无回调 |
| 16 | P1 文件异步失败、巨图与主线程读取 | PhotoRelay 有界 P2P→蓝牙文件→小流回退，流限 256 KiB。EvidenceArchive 限文件 10 MiB、1600 万像素、抽样解码。GlassRecoveryTest 注入回调超时、false、损坏和超限。只用私有路径 | B4/C4 真实跨进程路径和通道上限 |
| 17 | P1 损坏快照被视为空任务 | GlassTaskStore 校验摘要、顺序、索引、证据、报告，串行原子替换。两端仅迁移成功后清旧值，损坏记录阻断覆盖。GlassRecoveryTest 与 PhonePersistenceTest 验证旧偏好、Room、过期写入、空间失败 | B4/B5 旧安装升级 |
| 18 | P1 外部文件直接下发、错误类型被强转 | VIEW/SEND/选择器统一 2 MiB 有界 UTF-8 解码和预览。PhoneImportUiTest 验证 SEND 文本取消、重建、重投与确认。ProtocolCodec 严格 JSON 类型及身份，12 份 JSON 示例通过同一份 v1 Schema，完整样例会话在主机 Room 联测通过 | C1 Android 文件提供方 |
| 19 | P1 仅最近三条、关注项混记为异常 | 双端历史可选单。InspectionReportBuilder 分列状态并保留 flaggedStepCount。报告、上传和证据包分离。GlassUiTest 与 GlassDisplayTest 验证历史、取消、下载提供方、读回摘要与失败撤回，手机队列测试区分状态 | A8/C5/C6 SAF、Mac 取回 |
| 20 | P1 零时间发送中、无限响应 | InspectionSync、PhoneSyncStore 恢复旧租约，拒绝与成功不重置。ReportUploadHttpClientTest 测 3 MiB 错误响应，TaskDispatchFileParserTest 测 2 MiB 输入限制。InspectionHttpsLoopbackTest 及独立 API 联调覆盖禁重定向、重试、照片归档和幂等键 | C6 实际授权地址 |
| 21 | P1 默认带入密钥并覆盖公开目录 | 仅显式 fieldConfig/siteCatalog，禁打包服务器通用令牌，默认不带联调 CA。field.py 新建私有目录，脚本验证旧路径和错误配置被拒。已跟踪旧候选无变化 | 核实企业配置和正式证书 |
| 22 | P1 变体错验、签名不符、设备接反 | field-script-smoke.sh 以实际构建和模拟 adb 测单机、双机、无授权、传反、选错包或证书、降级、空间与 ABI。临时测试签名只验证脚本。诊断仅统计目标进程日志级别 | B5 真实安装和 Mac |
| 23 | P1 bash -n 只检查首个脚本、眼镜无测试 | host-smoke.sh 逐个解析，强制重跑六组单测并检查 XML 新鲜度、失败和跳过。负向注入脚本语法错误、无测试及旧 XML 均被阻断 | 真机矩阵仍独立 |

## 合并前的复跑与证据

已读取六组共 38 份 JUnit XML。每个变体共 123 项，其中 122 项通过、1 项按条件跳过，失败与错误均为 0。以下列出各变体单独计数。JVM 子集和 1,184 条数据驱动输入不重复计入变体总数。

| 模块 | Debug 通过 / 跳过 | Release 通过 / 跳过 | Lint 警告 Debug / Release |
|---|---:|---:|---:|
| protocol | 63 / 0 | 63 / 0 | 0 / 0 |
| glass-app | 25 / 0 | 25 / 0 | 7 / 7 |
| phone-app | 34 / 1 | 34 / 1 | 27 / 26 |

六组 lint 无错误。眼镜和手机每个变体的传递依赖分别有 3 条和 11 条 TrustAllX509TrustManager 警告。其余涉及属性兼容、字符串资源、偏好提交、KAPT 和自定义 lint 检查版本等。业务 HTTPS 仍限制系统信任与重定向。服务端测试有一条 Starlette 测试客户端弃用警告。未关闭这些检查。

- 基准 ZIP 在仓库外解压。Node 24.24.0 执行 `node "$KIT/verify-web.mjs" > "$TMP/recheck.json"`，再执行 `cmp "$KIT/Glass3_Building4_Cases.json" "$TMP/recheck.json"`。附件 SHA-256 为 `c678b3b909d3bb5d6e7175318cb083af6896e648ab3dbbb6bf9d2d497fc3136b`（指 JSON 文件）。135 个内部检查项、1,184 例，547 允许、637 拒绝，120 种组合独立创建、编码、解码和校验。另从 Web 的 toAndroidTaskDispatch 实际输出 120 个 JSON 信封，手机 TaskDispatchFileParser 与目录检查全部接受。拆出的测试资源是原文 gzip，逐字节比对一致。
- `python3 "$KIT/verify-examples.py"` 在起点报 revision 3 和 cmd-step-0002，修正为 2 和 complete-task-building4-0001-chiller-pressure-2 后 12 份通过。完整指令与独立样例见 [协议说明](../protocol/README.md)。
- Web 使用当前源码与锁文件的隔离副本，避免覆盖被既有容器挂载的 dist。执行 npm ci、npm run typecheck、npm run lint、npm test、npm run build、npm run test:e2e、DEMO_BUILD=1 npm run test:e2e。单元 46/46，开发与生产各 33/33。浏览器视口分别为 1366×768、1440×900、1920×1080，截图保存整页，长页面的图片高度会超过视口。每种模式 30 张图在 `artifacts/screenshots/glass3-20261218/{dev,prod}/`，含初始、缺照片、执行中、暂停恢复、完成报告。
- Android 在 android 目录执行 `./gradlew tasks --all`、`./jvm-client-test.sh`、`python3 catalog-smoke.py`、`./host-smoke.sh`。本次 Linux ARM64 环境使用本地 SDK 34、JDK 17、Gradle 8.6、缓存依赖及用户态 AAPT2，离线参数见执行计划。JVM 子集 85 项含一个条件跳过，台账 4/4。脚本包含 `python3 export-smoke.py -v` 的 5 项回归，模拟 USB 验图、损坏、错绑、缺图、路径和覆盖保护。
- 手机目标服务联测 InspectionServerLiveTest 默认跳过。另用全新随机回环端口、一次性证书和临时 PostgreSQL 验证 HTTPS，复跑见 [隔离测试](../server/tests/README.md)。API 31/31，生产客户端经 HTTPS 归档 123 单、1,703 步、9 份合成照片引用逐一核对字节，重发三套机柜证据未重复归档。隔离管理台基于改用临时地址与凭据的测试副本，实测三个视口、JSON 下载文件名和重载。未向现有服务发送任务。
- 本地证据位于 `android/.private/verification/`。以 host-final.log、六套 XML 和本轮候选 build.json 为准。最后一次复跑输出 debug-dhygy5_p，双端 APK 与打包轮次的摘要相同，单机 ZIP 内 APK 又逐字节比对一致。host-package.log 记录生成样例的构建，随后仅新增了保持连接丢失终态的测试。保留部分首轮失败日志，联调期间曾处理 Robolectric 位图模拟、界面录入、依赖补齐、HTTPS 测试编译和内容提供方模拟中的问题。最终包不包含任何私有日志、旧包、个人信息、签名私钥或联调令牌。

### 复验入口

- 验证共享规则可在仓库根执行 `cd android && ./gradlew :protocol:testDebugUnitTest --tests '*Building4ParityTest'`。本机离线环境参数和隔离 HTTPS 复跑见 [执行计划](../EXECUTION_PLAN.md)。
- 现场无 Android 手机时先走 A1–A9，配套设备与企业账号就绪后再走 C1–C6。检查相机私有路径、MediaStore 和 USB 是三个独立步骤。用授权设备预检后，确认安装才运行 `./install-mac.sh --glass "$GLASS" --install`。眼镜应用内核验“设备检查”，通过“历史报告”导出后按手册使用 `python3 docs/glass-export.py pull --glass "$GLASS" --name "$FILE"`。
- 本次工作文件清单见本机 `android/.private/verification/changed-files.txt`。Web 和 Android 日志、截图与隔离联测材料均不放入 Mac 安装包。

## 审查之外的修复与边界

- 发现一个坏文件会挡住其他完整记录。现在能恢复可核实的在途任务，保留坏文件，并阻止新单覆盖未知记录。手机任务在编辑表单时新增重连入口。资产码编辑器支持常用汉字，派单时拒绝镜腿无法输入的资产码。三条回归先失败后通过，见 recovery-before.log、recovery-after.log。
- 导出脚本曾把缩写 --c 当作清除指令。现在只有完整 --clean 才会在核验后清理眼镜的导出副本。见 export-before-fix.log、export-final.log。
- Web 改回正常后仍可能保留故障时间。切换下一单模板时旧记录步骤可能跟新模板串用。新增端到端回归，并同步导出值班工程师字段。
- 现有服务器管理台会生成不合规班次或时段，归档时可能接受同长度坏图。隔离环境先复现再修复，当前运行服务未更新。旧在途记录仍需核对，未静默改写。
- 迁移旧眼镜时可能只存在进度而没有已确认的完整内容或完成时间。界面标出缺失，不能据此导出完整最终报告，应查原手机归档。应用保留本机私有记录，导出明文仅用于受控取回。若现场禁止共享存储明文，请暂停导出。
- 真实认证、手机连接、权限弹窗、相机、系统休眠、文件服务、Release 导出及 macOS 安装均需现场执行。测试替身与服务器回环结果不能代表硬件通过。Lint 的第三方 SDK 信任管理器告警需厂商复核，业务 HTTPS 仍走系统证书校验并禁重定向。静态服务器令牌需另行管理和轮换。
