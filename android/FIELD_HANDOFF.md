# Glass 3 现场交接

适用于 0.2.1（版本代码 6）。本清单不代表真机已验收。默认 Debug 使用本地调试证书，仅供受控演练。无正式签名禁止正式发布。使用配套 APK 与脚本，保留先前安装和本机保存的数据。

取回时核对执行人、日期、时段和班次。复检报告还需有原单号及补拍清单，清单中每一步都要有有效照片。旧复检单若缺少清单，请保存原件人工核对，勿直接清理。

旧版复检有照片但没有补拍清单时，可在空目录执行以下命令。脚本路径按解压目录调整。

```bash
python3 docs/glass-export.py pull --glass "$GLASS" --name "$NAME" --legacy-review
python3 docs/glass-export.py verify "$NAME" --legacy-review
```

其中 `NAME` 是眼镜显示的完整 ZIP 文件名。脚本保留原 ZIP，取回时在解压目录标注待人工核对。此模式不证明原单缺图已补齐，不能与 `--clean` 同用。无照片、已有清单但内容不符、照片损坏时仍会失败。普通派单和新版复检使用默认校验。

## 本机任务与升级

首次安装和从 0.2.0（2）或 0.2.1（3、4、5）同签名升级均先执行只读预检。升级后原完成报告应保持只读，原暂停单应恢复先前草稿。若数据损坏，停止新建并保护原件。避免重装或覆盖备份。

- 选择设备、日期、时段、班次和执行人后核对信息，长字段可选“查看完整信息”。选错时返回修改。镜腿录入时前滑可选大写分组，后滑可直达短横和数字。等待“本机已保存”再退出。
- 返回键打开退出页。空单可取消，已录入的本机单可“中止并保留记录”，须选原因并二次确认。中止不会生成最终报告。临时离开选暂停，可返回工作台查看其他历史。手机派单不能在眼镜单方中止。
- 照片未提交时选照片后重拍替换。前序照片缺失或损坏时，按步骤号和照片序号检查。选择“保留原单并复检”，确认后旧单列为待复查，新编号从资产核验开始。若建复检单时中断，从历史的待复查记录继续。不得沿用已提交读数、确认或照片。

## 安装前

1. 按 [Rokid FAQ](https://x-docs.rokid.com/docs/faq/常见问题.html) 查看系统类型与版本。版本含 e 只是工作或企业系统的线索。消费系统使用不同 SDK，须先确认厂商允许安装原生应用、接收镜腿事件及调用相机。不可据编译结果推断设备授权。
2. 眼镜和手机使用 [2.2.2-E](https://x-docs.rokid.com/docs/terminal-sdk/resources/版本变更日志.html)。建议 OTA 1.25.e005-20261016-150203 或更高。无需刷机或 root，脚本不会改系统安全设置。单机无需 Android 手机或手机 AK/SK，拍摄另需厂商服务与权限。
3. 准备已授权的 Glass 3 数据调试线、Mac、Python 3.8 或更高版本、JDK 17、Android SDK Platform Tools 和 Build Tools 34。仅本地使用已有授权的 USB 连接。收到私有包后先核对可信渠道给出的 APK SHA-256、证书 SHA-256 和脚本来源。
4. 在候选根目录运行以下命令。前两条环境路径适用于 Android Studio 默认 SDK 和已注册的 JDK 17，按实际路径调整。仅在 Mac 上查看序列号，不复制到现场记录。

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/34.0.0:$PATH"
shasum -a 256 -c SHA256SUMS
adb devices
GLASS=替换为眼镜序列号
./install-mac.sh --glass "$GLASS"
```

`install-mac.sh` 自动选择本包的构建类型。无参数时只检查眼镜 APK，指定设备时仅预检。也可传 `--cert-sha256 "$CERT"` 与独立记录比对。若解压软件丢失 Unix 可执行位，在可信包根目录先执行 `chmod u+x install-mac.sh docs/*.sh`。

预检核对包名、入口、版本、Debug 属性、目录和 APK 摘要、证书、Android API 和 ABI。眼镜应具有 Rokid 或 RG-glasses 标识和 480×640 画布，手机检查电话硬件特征。眼镜最低 API 29，手机最低 API 24。预检还要求可用空间至少为 APK 大小的两倍加 64 MiB，作为安装解压和后续写入余量。无法识别角色或读取已安装包证书时停止，先人工确认线缆、系统能力、设备和授权。预检不证明 SDK 服务和授权已可用。

## 首装、升级与启动

安装前先导出并核验已有报告，未完成任务先保存草稿。首次安装和同签名升级都显式执行以下命令。优先从眼镜应用列表启动。若系统允许，也可使用第二条启动默认包名的眼镜端。

```bash
./install-mac.sh --glass "$GLASS" --install
adb -s "$GLASS" shell am start -n com.inspection.demo.glass/.MainActivity
```

脚本只执行 `adb install -r`，安装后重新核对实际 APK。自定义包名启动组件使用 `实际包名/com.inspection.demo.glass.MainActivity`。旧包签名不同或版本更高时保留原包，不能直接从 Debug 覆盖到不同证书的 Release。若出现回归，暂停继续写入，保留原数据和已核验导出件，使用原证书、兼容数据库并提高版本号的修复包回退功能。禁止卸载、强制降级、清除数据或删除数据库。导出包用于查阅与留证，不能直接恢复活动草稿。

## 选择单个任务导出

安装 ZIP 与报告 ZIP 是两个不同的文件。请在新的受保护目录运行取回命令，避免混入安装包的校验目录。脚本按报告内保存的模板核对步骤顺序、设备归属、资产码、确认、检查状态、读数、汇总、复检编号和照片引用，复查图像格式、大小、摘要和 PNG 数据块校验值。在 Mac 取回时还使用系统 sips 读取成片宽高，与眼镜端记录比对。校验失败时保留眼镜副本，先核对原始数据。模板和摘要都来自报告包，不能独立证明来源或拍摄场景。还需与可信台账、原单和实际图像核对。

从眼镜“历史报告”选择一单并明确导出。只取回眼镜显示的完整文件名。下例的 12 位小写十六进制值应逐字替换。系统用户可访问位置的临时副本可能包含敏感照片和人员，请在可信设备与受保护目录操作。现场政策不允许产生明文副本时不要导出。

```bash
EXPORT="$PWD/docs/glass-export.py"
FILE=Glass3-0123456789ab.zip
# 在 Mac 的受保护本地目录创建一份新的取回目录
umask 077
DEST="$(mktemp -d "$HOME/Glass3-XXXXXXXX")" && cd "$DEST" &&
  python3 "$EXPORT" pull --glass "$GLASS" --name "$FILE" &&
  python3 "$EXPORT" verify "$FILE"
pwd
```

`--clean` 在核验后仅清理这一份眼镜导出副本，省略则保留。脚本使用硬链接防止覆盖，请使用本地 APFS 目录，避免 exFAT、云盘或只读介质。取回时会展开到同名子目录。独立的 verify 执行离线报告和照片校验，不调用 sips，也不完整解码所有图像。请按 pwd 所示路径打开照片，另核对任务、步骤、照片和原始读数。后续安装或诊断命令仍在原候选根目录执行。缺图、损坏、权限受限或空间不足时保留私有记录，解决原因后再导出并核验。安装及导出均无需 `run-as`。

## 双设备与诊断

同时指定实际 Android 手机序列号进入双端模式。需要包含两个已验签 APK 的私有交付包，且手机包构建时使用了厂商凭据。凭据存在标志仅表示构建配置，需在应用内继续核实授权。两台设备先全部通过预检，再按设备安装。某一台安装失败时记录结果，已完成的设备不会被自动卸载。

```bash
PHONE=替换为手机序列号
./install-mac.sh --glass "$GLASS" --phone "$PHONE"
./install-mac.sh --glass "$GLASS" --phone "$PHONE" --install
docs/field-diagnostics.sh --variant debug --glass "$GLASS" --phone "$PHONE"
```

诊断时按实际包显式选择 `debug` 或 `release`。单机省略 `--phone`。诊断只对安装摘要相符的应用采集，记录版本、API、APK 和证书摘要。若能定位唯一目标进程，仅统计最近最多 100 条该进程日志的级别，不存原文、序列号、网络配置、照片或台账。无法采集时该项为空。输出私有目录路径以脚本末行为准。需要同时安装与留档可用 `docs/field-commission.sh --variant debug --glass "$GLASS" --phone "$PHONE" --install`，省略 `--install` 仍只预检。

按 [现场验证](SMOKE_TEST.md) 逐项记录，使用已授权的测试物和演示台账，避免把演练结果写入正式业务。
