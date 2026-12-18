# Glass 3 官方资料及适配边界

2026-12-18 查阅以下文档和官方样例。当前主机构建使用两个 2.2.2-E SDK。型号、系统类型、OTA、API、ABI、授权状态和 SDK 服务均待目标设备核实。请按[现场表](SMOKE_TEST.md)登记，不要在外发记录中包含序列号或设备地址。

| 官方依据 | 影响本次实现的条款与取舍 |
|---|---|
| [FAQ](https://x-docs.rokid.com/docs/faq/常见问题.html) | 工作或企业版与消费版使用不同 SDK。版本号含 e 只是线索。Glass 3 使用 480×640 竖屏，中间 480×400 放关键操作，顶部约 40 像素避开关键文字。移除强制横屏，用黑底、亮字和带文字的焦点。FAQ 建议公共目录发文件。为控制现场证据暴露，拍照及传输先使用应用私有文件，跨进程访问待验证。 |
| [设计规范](https://x-docs.rokid.com/docs/terminal-sdk/capabilities/设计规范.html) | 核心结果居中，主级 16/18、次级 14/16。TempleScreen 按逻辑画布缩放，文字与形态共同反馈。仅由用户显式启动单次拍照，可放弃。规范推荐语音入口，按本次纯镜腿验收范围保留非语音全流程。未接入或验证语音与条码识别。 |
| [按键与侧边触控](https://x-docs.rokid.com/docs/代码示例/50-system/01-按键与侧边触控.html) | 前滑 RIGHT、后滑 LEFT、单击 ENTER、返回 BACK。滑动只在按下时移动，确认和返回只在匹配的短按抬起时处理。物理键 CLICK、DOUBLE_CLICK 和长按单独监听，应用在前台时区分按下、抬起、跨页和双通道事件。固件保留行为待测。 |
| [版本变更日志](https://x-docs.rokid.com/docs/terminal-sdk/resources/版本变更日志.html) | 2026-10-16 的 com.rokid.security:glass3.open.sdk:2.2.2-E 和 com.rokid.security:phone.sdk:2.2.2-E 建议搭配 OTA 1.25.e005-20261016-150203 或以上。脚本只提示核对，不更新固件或修改授权。 |
| [Demo 运行指南](https://x-docs.rokid.com/docs/downloads/demo-guide.html) | JDK 17 和 Android SDK 34。眼镜单机入口不要求手机。手机 SDK 的 appId/secret 对应 AK/SK，需厂商提供并由受控构建显式注入。真机另验权限和激活。 |
| [P2P 排查](https://x-docs.rokid.com/docs/faq/P2P问题排查.html) | 先连接蓝牙，再协商 Wi-Fi P2P。小控制消息、文件发送回调和持久化业务回执分开处理。图片优先 P2P，失败后尝试蓝牙文件，最后仅允许不超过 256 KiB 的字节流。该上限是应用保护值，未测厂商实际吞吐与 Binder 限制。 |
| [官方拍照示例](https://github.com/RokidSupport/glass3_sdk_demo/blob/a5dd01eb02ba949ee4634bce6107fadeec713f4c/glassdemo/app/src/main/java/com/rokid/glass/camera/CameraMediaController.kt#L151-L208) | 使用 CameraMediaOptions.takePhoto 和 V2 单次回调，先绑定厂商服务，再在后台线程提交。每次只允许一个请求，30 秒超时，不自动重拍。请求与任务、步骤和照片绑定，文件实际尺寸、字节、解码和摘要通过后才写入引用。 |
| [官方双端场景](https://github.com/RokidSupport/glass3_sdk_demo/tree/a5dd01eb02ba949ee4634bce6107fadeec713f4c/scenario/dual-device-ai-inspection-report) | IdentificationActivity.kt 第 413–417、492 行将眼镜消息发往 SecurityPhone。GlassSdkUtils.kt 第 19、38 行使用 GlassSample 注册眼镜，MainPhoneActivity.kt 第 159 行手机注册两个目标。本项目保留手机路由 SecurityPhone，以双方一致的 InspectionGlass 作为默认眼镜业务编号。 |

## 现场如何判断可用性

1. 先在眼镜设置中查看系统类型，再用[交接手册](FIELD_HANDOFF.md)指定已授权设备预检。确认系统允许安装原生 APK 并能接收按键。若为消费版，现有企业 SDK 授权和相机能力均不可推定。仅当厂商允许且预检通过时，演练本机无必拍流程。
2. 本机巡检的建单、草稿和最终记录无需初始化派单。相机按需绑定独立使用。设备检查页显示的绑定状态仅反映当时的服务连接，未绑定不等于已拒绝授权。拍摄时实测写入权限、可读性和证据包归属。服务不可用时可放弃选拍，必拍仍须合格证据。
3. 双端先核实企业参数和配套版本，再测控制消息、文件服务读取私有路径、断线及小流回退。厂商进程无法读写时保留原件和待发状态。未经真机证明确需中转，未启用公共目录传原图。
4. 眼镜通过 MediaStore.Downloads 仅发布用户确认的单个任务明文副本。未验证 Mac 实际 USB 访问以及厂商系统限制。敏感现场未获明文导出许可时不使用此路径。

## 0.2.1 拍摄核对

2026-12-18 重新查看了 [Rokid FAQ](https://x-docs.rokid.com/docs/en/faq/常见问题.html)、[变更记录](https://x-docs.rokid.com/docs/en/terminal-sdk/resources/版本变更日志.html)、官方示例的 [MediaCaptureSettings](https://github.com/RokidSupport/glass3_sdk_demo/blob/a5dd01eb02ba949ee4634bce6107fadeec713f4c/glassdemo/app/src/main/java/com/rokid/glass/camera/MediaCaptureSettings.kt) 和 [CameraMediaCalls](https://github.com/RokidSupport/glass3_sdk_demo/blob/a5dd01eb02ba949ee4634bce6107fadeec713f4c/glassdemo/app/src/main/java/com/rokid/glass/camera/CameraMediaCalls.kt)。SDK 版本保持 2.2.2-E，建议企业 OTA 1.25.e005-20261016-150203 或以上。消费版按厂商指引另查开发权限、原生安装及镜腿输入能力。系统版本中出现 e 无法单独证明媒体服务、V2 能力或企业授权可用。

- 已用 JDK 17 的 `javap` 核对工程实际依赖。眼镜 `glass3.open.sdk-2.2.2-E.aar` 的 SHA-256 为 `2657e72bc8dd369ca7c9f65973ba99feed044dd9c2252db8d40399040910bc7e`。`CameraMediaOptions.takePhoto` 调用 `CameraZoomSession.requireCapability`，验证 `CAPABILITY_PHOTO` 位（4），再进入 `IMediaServer.takePhotoWithOptions`。应用在每次主动拍摄前检查媒体服务及 `MediaCapabilityProbe.read`，只有录制或共享的能力位不能启动拍照。
- 采用官方示例的 V2 默认请求尺寸 1280×720、1 倍、JPEG 质量 90、目标帧率 24、`reuseOpenedResolution=false`。预览尺寸列表仅适用于预览。实际 JPEG 的解码宽高必须匹配该请求的 `onPhoto` 回调，不能用请求尺寸冒充成片尺寸。回调若返回路径则须与本次路径一致。保留私有目录，落盘后重验哈希，未注册旧全局拍照监听。
- 相机权限、媒体服务、V2 能力、路径不匹配、文件不可读、校验失败、存储失败和超时分别提示。厂商返回的数字错误码可供现场登记，不展示或记录其原始原因字符串、路径或设备标识。30 秒无结果时停止等待，用户自行决定重拍或放弃。必拍条件仍由各步骤规则校验。
- `CameraDiagnosticsTest` 在 Robolectric API 34 使用媒体服务与能力读取替身，实际调用 SDK 参数构造及拍照分发。覆盖仅有共享与录制能力、服务为空、厂商错误、重复回调、拒绝授权、超时、路径错误、坏文件、回调尺寸错配、尺寸核验成功及错误码脱敏。另在 680088e 复现拍照文件改名后、主线程收件前取消会遗留无归属文件的问题。现在只撤销计时器，保留已入队的收件回调以清理本次未关联文件。`TempleInputTest` 另验回调成功但文件缺失的应用提示。**无真机**，厂商进程能否写入私有目录、真实图像质量、授权和 OTA 兼容性均待验证。

## 0.2.1 镜腿录入

在资产码输入页，从“确认输入”前滑可选大写分组，每组六个字母以内。后滑可直达短横，再后滑选择 0 到 9。选中字符后回到原组或原字符。保留完整大写和小写字母表、符号、常用汉字、退格、清空和全文查看。测试覆盖 256 字符、超长拒绝及回删后再录入。没有预置目标值。

`TempleInputTest` 从空输入框开始，按菜单中当前焦点到目标项的双向循环短路径，发送方向键和确认键到 `TempleKeys` 与 `TempleScreen`，直到确认输入。数字和短横均直取。旧版每个大写字母从 A 选起，新版从对应分组首字母选起。计数不含打开输入框、核对设备或提交。旧版与附件 `Glass3_Input_Estimate.py` 的 30 条计数逐一相符。下表是主机按键路径，未测实际滑动时长。

总操作数中位数从 101 次降至 59 次，范围从 86–159 次变为 51–95 次。每条均核对逐字输入、正确码通过以及错码被生产校验拒绝。

| 演示码 | 原滑动 | 原单击 | 原合计 | 新滑动 | 新单击 | 新合计 | 错码 |
|---|---:|---:|---:|---:|---:|---:|---|
| B4-DIESEL-WEST | 88 | 26 | 114 | 58 | 26 | 84 | 拒绝 |
| B4-PARALLEL-ROOM | 129 | 30 | 159 | 51 | 30 | 81 | 拒绝 |
| B4-OIL-DEPOT-1 | 103 | 24 | 127 | 53 | 24 | 77 | 拒绝 |
| B4-ROOM-101 | 80 | 17 | 97 | 34 | 17 | 51 | 拒绝 |
| B4-ROOM-102 | 82 | 17 | 99 | 36 | 17 | 53 | 拒绝 |
| B4-ROOM-103 | 84 | 17 | 101 | 38 | 17 | 55 | 拒绝 |
| B4-ROOM-104 | 86 | 17 | 103 | 40 | 17 | 57 | 拒绝 |
| B4-ROOM-201 | 80 | 17 | 97 | 36 | 17 | 53 | 拒绝 |
| B4-ROOM-202 | 82 | 17 | 99 | 38 | 17 | 55 | 拒绝 |
| B4-ROOM-203 | 84 | 17 | 101 | 40 | 17 | 57 | 拒绝 |
| B4-ROOM-204 | 86 | 17 | 103 | 42 | 17 | 59 | 拒绝 |
| B4-ROOM-301 | 80 | 17 | 97 | 38 | 17 | 55 | 拒绝 |
| B4-ROOM-302 | 82 | 17 | 99 | 40 | 17 | 57 | 拒绝 |
| B4-ROOM-303 | 84 | 17 | 101 | 42 | 17 | 59 | 拒绝 |
| B4-ROOM-304 | 86 | 17 | 103 | 44 | 17 | 61 | 拒绝 |
| B4-ROOM-401 | 80 | 17 | 97 | 40 | 17 | 57 | 拒绝 |
| B4-ROOM-402 | 82 | 17 | 99 | 42 | 17 | 59 | 拒绝 |
| B4-ROOM-403 | 84 | 17 | 101 | 44 | 17 | 61 | 拒绝 |
| B4-ROOM-404 | 86 | 17 | 103 | 46 | 17 | 63 | 拒绝 |
| B4-CHILLER-1 | 85 | 21 | 106 | 39 | 21 | 60 | 拒绝 |
| B4-CHILLER-2 | 85 | 21 | 106 | 41 | 21 | 62 | 拒绝 |
| B4-CHILLER-3 | 85 | 21 | 106 | 43 | 21 | 64 | 拒绝 |
| B4-TOWER-1 | 69 | 17 | 86 | 43 | 17 | 60 | 拒绝 |
| B4-TOWER-2 | 69 | 17 | 86 | 45 | 17 | 62 | 拒绝 |
| B4-TOWER-3 | 69 | 17 | 86 | 47 | 17 | 64 | 拒绝 |
| B4-PUMP-1 | 73 | 15 | 88 | 37 | 15 | 52 | 拒绝 |
| B4-PUMP-2 | 73 | 15 | 88 | 39 | 15 | 54 | 拒绝 |
| B4-PUMP-3 | 73 | 15 | 88 | 41 | 15 | 56 | 拒绝 |
| B4-AUXILIARY-SYSTEM | 115 | 36 | 151 | 59 | 36 | 95 | 拒绝 |
| B4-AHU-SYSTEM | 81 | 24 | 105 | 45 | 24 | 69 | 拒绝 |
