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
