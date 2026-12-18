# 独立 HTTPS 回环验收

在仓库根目录运行以下命令。此测试不接受参数，不能指定远程服务、数据库地址、凭据或已有容器。

```bash
python3 -B server/tests/isolated_roundtrip.py
```

先激活已安装 `server/requirements.txt` 的 Python 3.11 或 3.12 环境，并准备 JDK 17、支持 `req -addext` 的 OpenSSL、本地 Docker Unix socket、本机缓存的 `postgres:16-alpine` 镜像，以及 `android/jvm-client-test.sh` 所用的 `android/.client-test-cache` 编译依赖。回环脚本不会下载依赖。旧版 `console-smoke.mjs` 使用部署配置，本命令不会执行它。

- 脚本用临时目录编译仓库中的生产 Kotlin 代码。PostgreSQL 仅用本次创建的容器、内存数据盘和随机回环端口。先运行 `server/tests/test_api.py` 和 `server/tests/test_report_parity.py`，再启动使用同一个临时数据库和新端口的 FastAPI 服务。
- 管理员、设备令牌和 TLS 证书均为本次生成。JVM 在独立进程中只信任临时回环证书，保留 HTTPS 主机名检查。服务端连接不使用部署配置。退出时关闭临时服务，删除本次容器与临时文件。
- 依据种子目录遍历 120 个四号楼组合和 3 个机柜。Python 生成合成操作数据，手机生产客户端从临时 API 独立领取合成任务并校验模板、步骤、照片和完成记录，再将本地报告与领取端点、任务 ID 及原文摘要绑定，按 v1 上传。首次上传前，另检查无来源绑定、报告原文变化两种情况均在本机拒绝。逐项比对归档内容、1,703 步及 9 份合成照片引用对应的字节。每个机柜整包重传一次，归档事件应只记录一次。
- 本测试覆盖主机端协议及网络代码。未验证手机应用界面、Rokid 硬件链路、企业授权或实际服务器。

## 业务校验与升级

- 在仓库根目录运行 `python3 -B -m pytest -q server/tests/test_report_parity.py::test_all_catalog_inputs_use_complete_reports_and_fail_for_the_right_reason`，可单独检查 1,184 份合成完整报告及具体拒绝原因，无需数据库。此项读取 Android 的原始 gzip 资源。另 11 条边界共用 `tests/fixtures/Glass3_Edges.json`，经上面的隔离 API 实际提交、归档、回读。
- 设备重试已接收的旧版报告时，服务器先核对设备、任务 ID 与 v1 规范化内容摘要，完全一致才返回原回执。新提交始终按当前规则核验，已保存数据不会因升级被改写。旧报告 ID 和新下发 ID 冲突时返回 409，须核对两条记录的来源，不能冒用旧归档完成新单。
- 有派单时按下发快照核对。无对应派单时兼容独立 v1 文件导入。首次导入源表时检查登记的模板 ID、版本、来源、类别、设备范围、名称、位置、资产码、时段和读数字段定义。离线报告仍兼容仅列本设备的快照、旧机柜不含设备列表、历史 v1 报告未带排班的情况。现场数据须与服务端台账一致。手机端是否允许发出报告另由本机来源授权控制。
