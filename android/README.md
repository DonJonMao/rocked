# Glass 3 巡检 Android 工程

0.2.1（versionCode 7）包含共享协议 `:protocol`、眼镜 `:glass-app` 和 Android 手机 `:phone-app`。默认演练包首次启动可直接选择本机巡检，已有未完成任务时先恢复原来源。手机派单需要两端配套升级。眼镜的本机保存、手机的步骤确认和服务器的最终接收分开记录。

员工巡检采用专用构建。参见 [管理端、直连与中转配置](../deploy/EMPLOYEE.md) 和 [同步合约](REPORT_SYNC_CONTRACT.md)。现场员工包需与演练包区分包名。禁止把管理令牌、个人登录码或服务器密码放入构建参数。

| 场景 | 入口 | 需要 |
| --- | --- | --- |
| 眼镜直连 | 眼镜“员工登录” | `inspection.directUrl`、可达且证书受信的 HTTPS 服务、管理员签发的一次性登录码 |
| 员工手机中转 | 手机“员工登录”与眼镜“接收员工任务” | `inspection.employeeRelay=true`、`inspection.syncUrl`、厂商授权及受控配对设备 |
| 本机演练 | 眼镜“本机巡检” | APK、设备可安装原生应用、镜腿可用。默认内置演示目录 |
| 拍照留证 | 步骤中的拍照动作 | 相机权限、适配的厂商系统服务、可用存储，现场单独核验 |
| Android 派单 | 眼镜“接收手机任务”与手机端 | 兼容的 Glass 3 系统、Android 手机和厂商 AK/SK，蓝牙与 P2P 分开检查 |
| Web 任务 | Web 导出 Android task.dispatch，手机导入并预览 | 同上。可先在手机保存待发送任务 |
| 报告 | 眼镜“历史报告”或手机“历史记录与导出” | 本地预览无需网络。USB 取回需设备授权及数据线 |

**默认路径不会安装、卸载、清除数据、刷新公开候选目录或访问真实服务。** 请单独核对 [现场交接](FIELD_HANDOFF.md)、[验收清单](SMOKE_TEST.md) 和 [修复记录](GLASS3_ACCEPTANCE.md)及[官方资料核对](GLASS3_SDK_NOTES.md)。主机测试结果与真机验收分开记录。

## 完整单机 ZIP

在 `android/` 运行 `python3 package-mac-debug.py --cert-sha256 "$CERT"`。证书指纹取自先前可信安装记录。全新调试环境可省略该参数，此时用本机调试密钥核验，不能据此认定可升级已有安装。脚本重跑冷机界面用例、验签、核对演示目录、生成台账样例并校验合成报告。输出位于本机 `.private/`，末行给出完整 ZIP 路径，重复构建保留旧包。默认文件名和解压目录都包含构建编号，例如 `Glass3-Mac-0.2.1-build6-debug.zip`，请勿解压到已有目录。不要向公众分发。时间、任务编号和拍摄标识每次生成，归档摘要按当次记录。

在构建机运行 `./verify-mac-zip.sh "$ZIP" "$ZIP_SHA256" "$OLD_APK" "$CERT"` 可独立复验封包。四个参数依次为新 ZIP、其预期 SHA-256、已核对过摘要的 0.2.0（2）或 0.2.1（3）眼镜 APK 和可信证书 SHA-256。脚本在含中文和空格的临时目录解压，核验全部载荷、导出样例和脚本，使用模拟 ADB 演练只读、首装、升级、异签、降级和篡改。请另在 Mac 按持有人授权核验硬件。

用已有的受控传输通道复制 ZIP 到 Mac，按[首轮验收单](MAC_FIRST_RUN.md)核对独立摘要、解压和只读预检。以下命令也可仅生成基础候选目录。

## 一副眼镜和 Mac

已拿到私有候选目录可从 [现场交接](FIELD_HANDOFF.md) 开始。自行构建需 JDK 17、Python 3.8 或以上、Android SDK 34、Build Tools 34.0.0 和 Platform Tools。Gradle Wrapper 为 8.6，AGP 为 8.4.2，Kotlin 为 2.0.21。以下命令在仓库 `android/` 下运行。

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/34.0.0:$PATH"
./gradlew :glass-app:assembleDebug
./sync-candidate.sh --glass-only
```

最后一行输出全新的 `.private/debug-*/` 路径。仅复制这一份目录给已获准的本地测试机，包含已验签的 APK、签名与哈希清单、Mac 脚本和现场说明。在候选根目录执行以下命令。由本人在 Mac 屏幕查看授权的 USB 设备序列号，不要把序列号贴入报告。

```bash
adb devices
GLASS=替换为眼镜序列号
./install-mac.sh --glass "$GLASS"
./install-mac.sh --glass "$GLASS" --install
```

只有最后一条执行安装。源码目录也可直接运行 `./field-install.sh --glass "$GLASS"`，执行安装时同样要追加 `--install`。单机模式不要求手机 AK/SK 或后端。调试签名仅用于受控演练。保留生成它的调试密钥以便同签名升级。

## 目录和私有配置

两端都通过共享模块消费 [Web 目录](../seed/building4-catalog.json)。演示台账覆盖 12 套模板、30 个对象和 135 个内部检查项。首末确认另计。03:00 录入实际日历日，另选白班或夜班。严禁将示例资产码、人员或选填的值班工程师作为正式设备记录、审批或签名。

```bash
umask 077
mkdir -p .private
python3 build-catalog.py --sample .private/site-example.json
python3 build-catalog.py --mapping .private/site-example.json
./gradlew -PsiteCatalog="$PWD/.private/site-example.json" :glass-app:assembleDebug
./sync-candidate.sh --glass-only --site-catalog .private/site-example.json
```

生成的样例始终标为演示。真实台账另存为私有文件，保留设备 ID、名称与模板关联，逐项核对后替换编号、位置、人员，再设置 `demo=false`。脚本检查缺项、重复编号和错绑，实物对应关系须人工核实。使用同一份映射构建、打包和源码预检。安装新目录不改已下发快照。现场 APK 可被提取台账内容，只能由获准人员在私有位置保存。

`local.properties` 仅用于 SDK 定位。默认构建不从中注入账号、地址、签名或联调 CA。私有构建把 [示例](local.properties.example) 的可选设置填入被忽略的 `inspection.properties`，权限设为 600。显式传 `-PfieldConfig=inspection.properties` 才加载。勿把密钥写入命令行、版本库、截图或分发说明。自定义包名时，源码打包和预检需独立提供 `--glass-package` 和 `--phone-package` 的登记值。交付目录默认核对打包时固定的值。

## 手机协同与服务器

```bash
./gradlew -PfieldConfig=inspection.properties :glass-app:assembleDebug :phone-app:assembleDebug
./sync-candidate.sh
./field-install.sh --glass "$GLASS" --phone "$PHONE"
```

先给 `PHONE` 赋值为本人核实过的 Android 手机序列号。缺少 AK/SK 时双端现场路径会被阻断。依据 [官方运行指南](https://x-docs.rokid.com/docs/downloads/demo-guide.html)，凭据由厂商提供。客户端编号默认使用 `InspectionGlass`，仅按登记值调整。先在眼镜选择接收手机任务，再在手机“授权并初始化 SDK”“扫描并选择眼镜”，核对设备后预览任务并确认发送。蓝牙控制与 P2P 文件能力分别观察。眼镜编辑手机任务时可用“重连手机”恢复连接，待确认页仅可重发原记录。通用外部派单的资产码须能用镜腿手输，最多 256 个字符，支持字母、数字、编辑器符号和 GB2312 一级汉字。私有台账映射按 build-catalog.py 的 64 位编号规则校验。无目标时可保存待发送，恢复后点“查看或重发当前任务”。配套升级前不要混用缺少请求标识的回执。

普通模式支持 Web 任务导入、四号楼建单和旧机柜必拍演练。JSON 文件上限 2 MiB，主动选择、打开、分享均先预览。历史查询可按任务用系统文件选择器另存 JSON 或证据包。

配置 `inspection.syncUrl` 须使用不含账号、查询串或片段的 HTTPS 报告地址。接入已授权服务时在手机“输入或清除本次会话凭证”填入设备短期令牌。只驻留进程内，8 小时后、进程退出或留空确认时清除。旧 `inspection.syncToken` 不会编入 APK。联调 CA 仅限有受控配置和已生成证书的 Debug 构建，需额外传 `-PcommissioningCa=true`。以本节的新参数和 [报告合约](REPORT_SYNC_CONTRACT.md) 为准。修改企业配置或报告地址后，须重新构建并验签。

### 服务器模式

请先参考[隔离 HTTPS 联测](../server/tests/README.md)核对手机请求和服务端回执。配置 `inspection.syncUrl` 后，手机改为服务器任务领取与设备桥接界面；只有从原授权服务领取且来源绑定匹配的报告和照片可经 HTTPS 自动上传。演示单、文件导入及来源不明的旧积压单只保存在本地。服务器单全部归档后才确认同步成功。服务器生成的 CA 仅用于 Debug 联调包，Release 使用系统可信证书。

新增 `./jvm-client-test.sh` 可在 JDK 17 上测试协议、报告/照片上传、重试和任务 HTTP 客户端，无需 Android SDK 或设备。APK 构建、Android Lint 和真机验收仍需单独执行。

## 签名与主机回归

```bash
./host-smoke.sh
# 依赖、测试 Android 系统镜像与 Gradle 缓存齐备后可离线执行
./host-smoke.sh --offline
./release-check.sh --allow-unsigned
```

主机脚本逐个执行 `bash -n`，按模块和 Debug/Release 强制重跑单测、检查新生成的 JUnit XML、执行 lint 和组装。脚本还用模拟 adb 演练安装与拒绝路径，复核两份 APK 内的目录摘要，只把签名有效的 Debug 产物放入新的私有目录。开发机可用环境变量 `ROBOLECTRIC_JARS` 指向预先准备好的 Robolectric 依赖目录。缺少测试、仅有过期 XML 或整个套件被跳过均会失败。独立的 `./jvm-client-test.sh` 只执行纯 JVM 子集。主机验证不会执行依赖显式启用的在线测试。

正式版在私有配置中填写完整的四项 `android.signing.*`。从可信独立记录取得签名证书 SHA-256 赋给 `CERT`，严禁把从待验 APK 自身提取的指纹作为身份依据。

```bash
./package-release.sh --glass-only --field-config inspection.properties --cert-sha256 "$CERT"
./release-check.sh --glass-only --require-signed --cert-sha256 "$CERT"
```

双端正式包省略 `--glass-only`，需要手机凭据。未签名构建只能运行 `--allow-unsigned` 做主机检查。源码脚本默认 Debug，正式安装显式指定 `--variant release --cert-sha256 "$CERT"`。打包时未显式指定 `--out` 将生成唯一目录，指定时仅可给 `.private/` 下未使用过的目录名。

2026 年 11 月的测试记录与候选哈希仅用于历史溯源，可查 `git show 9a82ba7:android/README.md`。本次安装使用所选私有包内的 `build.json` 与 `SHA256SUMS`，与交付说明中的独立摘要交叉核对。

## 防止连续构建沿用上一次的配置

在 `android/` 运行 `python3 -B profile-smoke.py --offline`。脚本使用四套合成参数连续构建 Debug 包，逐项检查 APK 中的配置、是否误带调试 CA，以及两端 Activity 是否在运行时读取配置。需要本地依赖缓存和 JDK 17 的 `javap`。最后一次生成普通演练包。请先把要保留的私有 APK 放到单独的受控目录。

同一工作树切换私有包、演示包和可选界面测试时，构建字段由 Java 在运行时初始化。此工程关闭 Kotlin 增量编译，以避免旧私有配置或移除的测试类残留。仍可使用 Gradle 的任务级缓存。
