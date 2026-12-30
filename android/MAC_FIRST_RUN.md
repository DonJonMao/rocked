# Glass 3 0.2.1 · Mac 首轮验收（未执行）

此清单用于本机演练包。员工版请使用随包的 `docs/SMOKE_TEST.md` 员工验收表。本包名含 `build7`，仅供授权演练。包名 `com.inspection.demo.glass`，版本代码 7，Android 10 / API 29 起。离线单机无需手机和账号。日期＿＿　测试人＿＿　型号、系统类型、OTA、API、ABI＿＿　APK 摘要＿＿

**先核对系统和安装包。** 通过已授权的文件通道取得私有 ZIP，用 `shasum -a 256 文件名.zip` 比对独立交付的摘要。解压到新目录，进入含本说明的目录。准备 Python 3.8+、JDK 17 和 Android SDK Platform Tools、Build Tools 34。消费版需先确认厂商支持原生应用和镜腿操作。企业 SDK 2.2.2-E 建议 OTA 1.25.e005-20261016-150203 起。字母 e 仅为线索。先导出并核验已有报告，保存草稿。签名不符或版本更高时停止，禁止卸载、清数据、降级或刷机。

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/34.0.0:$PATH"
shasum -a 256 -c SHA256SUMS
adb devices
GLASS='替换为已授权的眼镜序列号'
CERT='替换为独立收到的证书SHA256'
./install-mac.sh --glass "$GLASS" --cert-sha256 "$CERT"
```

**以上只读。** 每步成功、型号和旧安装均已核实后，由持有人明确决定是否安装。仅在决定安装时运行下面这条命令，然后从应用列表启动。

```bash
./install-mac.sh --glass "$GLASS" --cert-sha256 "$CERT" --install
```

| 用镜腿验收，前后滑动、单击选择、双击返回 | 实得 |
|---|---|
| 选错设备先返回修改。建单后在退出页取消空单。有进度时选中止、选原因、确认，重启后原单仅在历史中可查。 | 未测 |
| 断网选冷机 1，现场资产码从空开始。先试错码，再逐字输入演示码 B4-CHILLER-1。确认输入处前滑为大写分组，后滑为短横和数字。逐项填入合规演练值并完成一单。 | 未测 |
| 再开一单，录入后暂停、回工作台查历史、休眠再继续。原值和步骤应保留，休眠前按下的确认键在唤醒时松开不应交单。冷凝压力 958 kPa 报正常应拒绝，异常加说明和 03:12 应成功。 | 未测 |
| 拍摄获准的测试物，核对成片与步骤。相机不可用时登记提示与数字码，选拍可放弃，不能算拍照通过。前项坏图不得提交，选保留原单并复检，新单重新核验和采集。 | 未测 |
| 逐项复核后确认提交，重启查历史并导出该单。按下方取回，在 Mac 核对报告、958、时间、照片引用及实际图片。 | 未测 |

```bash
EXPORT="$PWD/docs/glass-export.py"
FILE='替换为眼镜显示的完整ZIP文件名'
umask 077
DEST="$(mktemp -d "$HOME/Glass3-XXXXXXXX")" && cd "$DEST" &&
  python3 "$EXPORT" pull --glass "$GLASS" --name "$FILE" &&
  python3 "$EXPORT" verify "$FILE"
```

取回默认保留眼镜临时明文副本。清理、升级、诊断见[交接手册](docs/FIELD_HANDOFF.md)。[相机与输入](docs/GLASS3_SDK_NOTES.md)和[完整现场表](docs/SMOKE_TEST.md)另附。手机、蓝牙/P2P、正式服务、正式签名与 macOS 实机均未验收。合成报告和演示台账位于 `samples/`，不能作为现场证据。
