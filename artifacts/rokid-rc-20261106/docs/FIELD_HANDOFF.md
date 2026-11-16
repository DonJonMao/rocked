# Rokid Glass3 企业版现场交接清单

这份清单用于把巡检应用装到真实手机和 Rokid Glass3 企业版，并完成第一轮现场验收。候选包、源码和真实设备必须使用同一套 APK 校验清单。

## 现场需要提供

- Rokid Glass3 企业版，记录眼镜固件版本。
- 一部 Android 手机，记录手机型号和 Android 版本。
- Glass3 数据调试线；普通充电线不能保证电脑识别眼镜。
- Rokid 企业 `appId` 和 `appSecret`。
- 企业登记的 Rokid 客户端编号（没有特殊登记时使用 `InspectionGlass`）。
- 企业登记的手机包名、眼镜包名和正式签名要求。
- 企业 Release 签名文件、别名和密码（只在现场电脑配置，不回传到项目）。
- 正式巡检报告 HTTPS 地址，以及接口需要的 token（如果本阶段已提供）。

## 开发人员：在源码工程生成适用的安装包

以下命令在 `inspection-demo/android/` 执行，要求有源码、JDK 17 和 Android SDK。

1. 保留现有 `local.properties` 的 SDK 路径，参考 `local.properties.example` 填写企业授权、双方包名、客户端编号及可用的报告地址。正式发布还需填写企业签名配置；不要把真实凭证复制进交付包。
2. 运行 `./device-preflight.sh`，再运行 `./gradlew test :phone-app:lint :glass-app:lint assembleDebug :phone-app:assembleRelease :glass-app:assembleRelease`。
3. 使用 `./sync-candidate.sh` 更新联调候选包；需要正式签名交付包时使用 `./package-release.sh`，由脚本检查签名并打包。
4. 交接时说明本次包是否已包含有效企业授权、是否配置报告上传、使用哪组包名和客户端编号，并提供 APK 校验清单；不在交接记录中填写密钥值。

**授权、客户端编号、报告地址和访问令牌是在生成安装包时写入的。修改 `local.properties` 后必须重新构建、打包并安装；仅修改交付目录中的文件不能改变现有 APK。包名和签名变更也需要重新构建。**

预检显示“配置已填写”只能说明电脑上的文件存在对应内容，不能证明旧 APK 已包含该配置，也不能证明 Rokid 已接受授权。后者必须在真机初始化时确认。

## 现场人员：安装已经准备好的交付包

候选包或正式交付包只有 `apk/`、`docs/` 等交付内容，没有源码和 `gradlew`，不在其中执行构建命令。若拿到的是尚未写入企业授权的旧包，请先由开发人员按上一节重新生成。

1. 在交付包根目录执行 `shasum -a 256 -c SHA256SUMS`（Linux 可用 `sha256sum -c SHA256SUMS`），确认文件未损坏。
2. 准备 Android SDK 工具。在交付包根目录的 `local.properties` 中配置现场电脑的 `sdk.dir`，或通过 `--adb /实际路径/adb` 指定工具；工具路径配置不修改 APK。无需为了安装而把企业密钥或签名密码复制到现场交付目录。
3. 用 `adb devices -l` 记录手机和 Glass3 的真实序列号；若 adb 不在 PATH，使用 SDK 下 `platform-tools/adb` 的完整路径。
4. 首轮联调执行 `docs/field-commission.sh --variant debug --phone PHONE_SERIAL --glass GLASS_SERIAL`。正式签名包使用 `--variant release`，会增加签名校验。两者都会检查设备、安装并保存诊断资料，不主动清除应用数据。
5. 如需单独排查，运行 `docs/device-preflight.sh`、`docs/field-install.sh` 或 `docs/field-diagnostics.sh`。交付模式下关于电脑本地企业配置的提醒，不代表 APK 内实际配置；以构建交接记录和真机初始化结果核实。
6. 安装成功后逐项执行下面的现场验收。安装脚本结束不代表蓝牙、拍照和巡检功能已通过验收。

## 现场必须完成

- 手机和眼镜初始化、蓝牙连接和 P2P 连接。
- 下发一个四号楼任务，眼镜确认设备后开始巡检。
- 填写读数、选择正常/异常/停机/待机/不涉及，并验证缺项会被拦截。
- 拍照并确认照片在手机端校验保存。
- 暂停、退出、重启后恢复当前步骤和草稿。
- 断开连接后恢复，确认未完成步骤、照片和草稿继续处理且不会重复生成记录。
- 验证实体单击、双击和镜腿左右滑动；滑动不能跳过校验。
- 完成任务后导出本地报告；如果已提供正式 HTTPS 地址，再验证上传、失败重试和幂等。

## 交接时要保存

- Glass3 固件版本、手机型号和 Android 版本。
- 使用的 APK 文件名、SHA-256、包名、签名证书指纹和 SDK 版本。
- 任务 ID、步骤 ID、照片 ID，以及失败发生的时间和现场提示。
- `artifacts/field-diagnostics-时间戳/` 下的诊断报告。
- [SMOKE_TEST.md](SMOKE_TEST.md) 每一项的通过、失败或未执行结果。

当前候选包仍不是正式发布包：没有企业签名、真实设备和企业凭证时，只能完成本机检查和离线演练。
