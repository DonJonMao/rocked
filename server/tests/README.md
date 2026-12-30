# 独立 HTTPS 回环验收

在仓库根目录运行以下命令。此测试不接受参数，不能指定远程服务、数据库地址、凭据或已有容器。

```bash
python3 -B server/tests/isolated_roundtrip.py
```

先激活已安装 `server/requirements.txt` 的 Python 3.11 或 3.12 环境，并准备 JDK 17、支持 `req -addext` 的 OpenSSL、本地 Docker Unix socket、本机缓存的 `postgres:16-alpine` 镜像，以及 `android/jvm-client-test.sh` 所用的 `android/.client-test-cache` 编译依赖。回环脚本不会下载依赖。管理台浏览器测试和 Android 界面测试按下文单独运行。

- 脚本用临时目录编译仓库中的生产 Kotlin 代码。PostgreSQL 仅用本次创建的容器、内存数据盘和随机回环端口。先运行 `server/tests/test_api.py`、`server/tests/test_report_parity.py` 和 `server/tests/test_employee_access.py`，再启动使用同一个临时数据库和新端口的 FastAPI 服务。
- 管理员、设备令牌和 TLS 证书均为本次生成。JVM 在独立进程中只信任临时回环证书，保留 HTTPS 主机名检查。服务端连接不使用部署配置。退出时关闭临时服务，删除本次容器与临时文件。
- 先在一次性数据库上单独执行默认跳过的 `InspectionServerLiveTest`，核对双次上传同一模拟报告只归档一次。随后分别运行旧手机、员工手机中转和员工眼镜直连三条路径，每条依据种子目录遍历 120 个四号楼组合和 3 个机柜。Python 生成合成操作数据，Kotlin 客户端从临时 API 独立领取合成任务并校验模板、步骤、照片和完成记录，再将本地报告与领取端点、任务 ID 及原文摘要绑定，按 v1 上传。首次上传前，另检查无来源绑定、报告原文变化两种情况均在本机拒绝。逐项比对归档内容、1,703 步及 9 份合成照片引用对应的字节。每个机柜整包重传一次，归档事件应只记录一次。
- 本测试覆盖主机端协议及网络代码。未验证手机应用界面、Rokid 硬件链路、企业授权或实际服务器。

## 业务校验与升级

- 在仓库根目录运行 `python3 -B -m pytest -q server/tests/test_report_parity.py::test_all_catalog_inputs_use_complete_reports_and_fail_for_the_right_reason`，可单独检查 1,184 份合成完整报告及具体拒绝原因，无需数据库。此项读取 Android 的原始 gzip 资源。另 11 条边界共用 `tests/fixtures/Glass3_Edges.json`，经上面的隔离 API 实际提交、归档、回读。
- 设备重试已接收的旧版报告时，服务器先核对设备、任务 ID 与 v1 规范化内容摘要，完全一致才返回原回执。新提交始终按当前规则核验，已保存数据不会因升级被改写。旧报告 ID 和新下发 ID 冲突时返回 409，须核对两条记录的来源，不能冒用旧归档完成新单。
- 有派单时按下发快照核对。员工模式禁止独立文件导入，旧版兼容终端在没有对应派单时仍支持 v1 文件导入。首次导入源表时检查登记的模板 ID、版本、来源、类别、设备范围、名称、位置、资产码、时段和读数字段定义。离线报告仍兼容仅列本设备的快照、旧机柜不含设备列表、历史 v1 报告未带排班的情况。现场数据须与服务端台账一致。手机端是否允许发出报告另由本机来源授权控制。
- 新建或导入时，若附排班，日期须为实际日历日 `YYYY-MM-DD`，时段须为 `HH:mm` 并选白班或夜班。首尾确认须用 JSON 布尔值。独立 v1 模板也须有有效的人员、设备和步骤信息，检查字段编号不能重复，字段范围必须有效。旧机柜 `demo-cabinet` 和 `template-cabinet-inspection` 每个内部项至少需要一张照片，新增项也适用。拒绝时返回 422，修正后仍可按原任务编号上传。
- 原版曾把字符串或数字确认值转为布尔值，并把部分时间戳转为日期。严格解析失败后，仅当原设备、任务编号、幂等键和规范化报告摘要全部匹配时才返回旧回执。旧派单亦须与原请求完全匹配才返回原始派单。此分支不新建记录、不覆盖历史或补发消息，其他不合规请求均返回 422。
- 隔离测试还会从 `/api/openapi.json` 检查派单与报告的请求体仍分别引用 `DispatchRequest` 和 `ReportSnapshot`，并核实任务编号、确认标记、日期的声明。客户端按当前契约发送新请求，无需复刻旧版的类型转换。

## 隔离管理台和 Android 界面验收

准备独立测试库、空照片目录和一次性测试凭证。按 [员工模式说明](../../deploy/EMPLOYEE.md) 设置环境，在回环地址用测试证书启动 FastAPI。仅对一次性数据设置下列变量，服务端运行 `INSPECTION_MANAGED=1`。服务端证书需要包含 `127.0.0.1`，下列文件位于仓库外。证书和短期登录码不进入 APK。

```bash
export GLASS_TEST_ORIGIN=https://127.0.0.1:27439
export GLASS_TEST_DISPOSABLE=yes
export GLASS_TEST_CA="$TEST_DIR/ca.crt"
export NODE_EXTRA_CA_CERTS="$GLASS_TEST_CA"
export GLASS_TEST_ADMIN_FILE="$TEST_DIR/admin-token"
export GLASS_TEST_IMAGES="$TEST_DIR/screenshots"
export GLASS_TEST_UI_FILE="$TEST_DIR/ui.properties"
node server/tests/employee-console.mjs
python3 -B server/tests/managed_ui.py prepare
(
  cd android
  ./gradlew --continue -PmanagedUiTests=true -PfieldConfig="$TEST_DIR/test-direct.properties" \
    :glass-app:testDebugUnitTest --tests '*ManagedDirectUiTest' \
    :phone-app:testDebugUnitTest --tests '*ManagedPhoneUiTest'
)
python3 -B server/tests/managed_ui.py verify
(
  cd android
  ./gradlew -PmanagedUiTests=true -PfieldConfig="$TEST_DIR/test-companion.properties" \
    :glass-app:testDebugUnitTest --tests '*ManagedCompanionUiTest'
)
```

`test-direct.properties` 同时配置以下三项。手机按中转模式运行，眼镜按直连模式运行。中转眼镜的 `test-companion.properties` 只保留后两项。

```properties
inspection.directUrl=https://127.0.0.1:27439/api/inspection
inspection.employeeRelay=true
inspection.syncUrl=https://127.0.0.1:27439/api/inspection/reports
```

`prepare` 创建两名模拟员工和两台终端，生成 5 分钟内一次有效的模拟登录码。每次测试使用新的空文件路径，`verify` 核对服务端回执并删除该文件。超时后先清理自己的测试文件并重新准备。主机需要 JDK 17、Android SDK、Robolectric 依赖、Playwright 及对应 Chromium。

兼容性管理台测试另起一个空测试库，用 `INSPECTION_MANAGED=0`、单独的 `GLASS_TEST_DEVICE_FILE`、匹配的管理员文件及上述回环参数运行 `node server/tests/console-smoke.mjs`。脚本不再读取部署配置。浏览器用受信任测试 CA 获取本次叶证书公钥，仅限该指纹。测试会写入合成数据，结束后销毁临时库和凭证，不用于现场巡检。
