# 管理台与员工巡检

版本 0.2.1，构建号 7。管理台由 FastAPI 在服务根路径 `/` 提供。登录后可登记人员和终端、签发登录码、下发任务、审批退单、查看报告和原图。仓库根目录的 Vite 工作台仍是独立的浏览器演示，历史数据保存在各自的浏览器。

## 选择连接方式

| 方式 | 服务器识别的终端 | 员工怎么用 | 使用条件 |
| --- | --- | --- | --- |
| 眼镜直连，优先使用 | 眼镜上的 `g-` 编号 | 在眼镜输入一次性码，领取、填报和补传 | 眼镜能通过 HTTPS 访问服务器，无需手机 AK/SK |
| 手机热点提供网络 | 仍是 `g-` 编号 | 和直连相同 | 眼镜接入可用热点，手机无须安装巡检应用 |
| Android SDK 中转 | 员工手机上的 `p-` 编号 | 在员工手机登录，选择已授权眼镜，领取并转发 | 手机可联网，配套中转眼镜包、Rokid 企业应用授权、蓝牙或 P2P 链路 |
| USB 演练 | 眼镜上的 `g-` 编号 | 使用单独的本机回环调试包 | 已授权 USB、ADB 反向转发、受信任的调试站和服务证书 |

直连优先。SDK 中转的认证边界在手机。手机持有短期员工会话，眼镜通过受控配对链路接收任务。中转眼镜的本地分区标识只用于防止误读其他员工记录，不能证明硬件身份。需要对每副眼镜单独撤权的场合使用直连。更换员工前退出应用，在管理台核对终端及工号，重新签发登录码。

## 首次使用

1. 启动员工包，记下显示的终端编号。重新安装或清除应用数据可能生成新编号，未上传原件也会丢失。换班和升级均应保留应用数据。
2. 管理员打开管理台，在“员工与终端”登记工号、姓名、终端编号和名称。选择员工及终端并点击“签发登录码”。通过受控渠道当面交给指定员工。
3. 员工输入 8 位数字。登录码有效 5 分钟，最多 5 次错误尝试，只能使用一次。重新签发会替换该终端尚未使用的码。新登录成功后，旧会话即时失效。
4. 管理员在“任务与报告”选择模板、巡检对象、终端、员工、日期、时段和班次并下发。可先派单再登录。每个终端只允许一份排队或已领取任务。
5. 直连眼镜在前台每 30 秒同步，也可选择“领取与同步”。手机中转需在手机领取并核对目标后发送。应用先保存任务快照，再确认领取。SDK 中转的服务器“已领取”表示手机已收妥，眼镜是否确认以手机上的提示为准。
6. 填写铭牌、读数、异常说明和照片，完成终审。管理台上的进度来自已提交步骤。只有服务器完成报告和原图校验后才显示“已归档”。样例台账用于演练，现场使用前需要匹配真实设备和人员并验收相机。
7. 误领时由员工申请退单。管理员可以填写原因驳回，也可批准或直接退回。退单原件保留，需要重派时使用新任务号。查看“操作记录”核对最近 200 条操作。

## 权限和数据

| 操作 | 管理员 | 员工 |
| --- | --- | --- |
| 查看目录、登记或停用员工及终端、签发码、查看审计 | 允许 | 拒绝 |
| 下发、批准退回、驳回申请、浏览全部任务或报告 | 允许 | 拒绝 |
| 领取、确认、报告进度、申请退单、提交及归档 | 拒绝以管理员身份代交 | 限本人与当前终端的匹配任务 |
| 查看单份报告与原图 | 允许 | 服务端只允许本人、同终端记录 |
| 员工包本机建单、导入、改派和导出到共享下载目录 | 在管理台另行派单或下载 | 无入口 |

- 登录会话最长 8 小时。终端应用只在内存持有令牌。服务端仅保存员工会话令牌摘要及带密钥的登录码摘要。停用员工或终端会撤销对应的登录码和会话，重新启用后需重新签发。登录码绑定终端编号，不能替代硬件证明或移动设备管理。
- 直连眼镜在应用私有目录按服务地址、终端、员工分开保存快照、草稿、照片和回执。手机中转使用独立的 Room 数据库、证据目录和同步队列。中转眼镜按员工与任务独立保存，重启后需手机重发相同任务才能恢复。员工包与普通演练包应使用不同应用 ID。
- 已确认领取的记录可以在有效会话中离线执行。停用和撤销对服务端新请求立即生效。断网的设备无法实时获知撤权，重启或会话到期后需联网重新登录。交接时主动退出，勿把仍展示原任务的设备交给下一人。
- 直连眼镜按步骤落盘，已完成且缺少最终回执的记录即为待上传队列，在前台同步或本人再次登录后重试。手机通过 WorkManager 恢复队列。上传时先校验原图，再提交报告，逐图上传并申请最终确认。重复回放相同记录不会重复归档。原图缺失、同号内容冲突、审批中、已退回等情况需按提示核对。
- 本机旧记录和文件导入记录不会自动转为员工任务。数据库中旧任务的员工字段保留为空，不凭姓名关联。应用不自动清理已归档证据，部署前应确定留存、备份和受控清理制度。
- 最大 30 张原图每步，单图不超过 10 MiB，JSON 请求体上限 2 MiB。大量照片会占用本地和服务器磁盘，容量预算需按现场实际照片大小计算。

## 私有 Android 构建

在 `android/` 下把下列内容写入已忽略的 `.private/employee.properties`，同一次构建选择一套参数。不要把真实地址、私有台账、SDK 授权、访问令牌或 APK 提交到 Git。示例主机需替换为证书覆盖且现场可达的服务。

### 眼镜直连

```properties
inspection.directUrl=https://inspection.example/api/inspection
android.glassApplicationId=com.example.inspection.employee
```

```bash
./gradlew -PfieldConfig=.private/employee.properties :glass-app:assembleDebug
```

### 员工手机与接收专用眼镜

```properties
inspection.employeeRelay=true
inspection.syncUrl=https://inspection.example/api/inspection/reports
android.phoneApplicationId=com.example.inspection.relay
android.glassApplicationId=com.example.inspection.companion
```

另由应用管理员在私有文件中配置厂商分配的 `rokid.appId`、`rokid.appSecret` 和两端匹配的 `rokid.clientId`。不要配置 `inspection.directUrl`，有该地址时眼镜优先使用直连入口。

```bash
./gradlew -PfieldConfig=.private/employee.properties :phone-app:assembleDebug :glass-app:assembleDebug
```

普通 Release 使用系统信任的 CA。只在调试环境使用内部 CA 时，把已核对的 CA 公共证书放到对应模块的 `src/commissioning/res/raw/inspection_ca.crt`。直连调试增加 `-PglassCommissioningCa=true`，手机调试增加 `-PcommissioningCa=true`。绝不复制 CA 私钥。单独核对企业正式签名、包名、固件、相机服务及证书信任。无私有参数的构建仍是演练包。

## 服务部署

FastAPI 使用 PostgreSQL 及持久化的照片目录。应用启动时在事务中运行 `server/schema.sql`，自动按顺序升级到第 3 版。要求唯一的管理员凭证和旧设备凭证，每个至少 32 字符。使用独立随机值并通过受控部署环境注入。生产部署明确指定 `INSPECTION_MANAGED=1`，关闭旧设备凭证。保留的 `DEVICE_ID` 不能再登记为员工终端。

| 环境变量 | 含义 |
| --- | --- |
| `DATABASE_URL` | PostgreSQL 连接地址，角色需具备建表及迁移权限 |
| `PHOTO_ROOT` | 可写持久化目录，默认 `/data/photos`，容器 UID 和 GID 均为 10001 |
| `ADMIN_TOKEN` | 仅管理员使用，管理页正常登录保存在本标签页会话中，使用后点“退出” |
| `DEVICE_TOKEN`、`DEVICE_ID` | 旧客户端兼容配置，受管部署保留独立随机值并关闭旧凭证 |
| `INSPECTION_MANAGED` | `1` 只接受员工会话，`0` 或未设置时兼容旧设备，适合隔离迁移测试 |

在仓库根目录构建镜像。容器监听内部 8000 端口，外层网关负责 HTTPS。不要公开数据库或明文 API。

```bash
docker build -f server/Dockerfile -t rocked-api:employee-7 .
```

已有巡检 Compose 环境升级前，检查是否存在未完成任务或传输中的报告。备份数据库、照片和当前镜像，先在隔离环境恢复并核验原图。对已有 `api` 服务可使用本仓库的覆盖文件，保留原 Compose 中的数据库、凭证、网关和卷配置。此文件仅用于覆盖现有服务。

```bash
export INSPECTION_API_IMAGE=rocked-api:employee-7
docker compose -f /path/to/current/compose.yaml -f deploy/managed-api.yaml \
  up -d --no-deps --no-build --pull never --wait api
```

核对 `GET /healthz`、员工与终端页面、历史报告及原图、匿名 401 和旧设备 401。后续维护应继续带上受管覆盖文件，防止重建成旧版。回退前核对增量记录，保留所有卷。直接恢复旧备份会覆盖备份后的数据，不可用于常规版本回退。

## 管理网络受限时

在已经核实 SSH 主机指纹的 Mac 上，可用 `deploy/console_tunnel.py` 打开管理台。需要 Python 3、系统 OpenSSH、服务端容器访问权限、覆盖 `127.0.0.1` 的网关证书及已核实的 CA 公共证书。此入口只适用于授权管理员的受控电脑。

```bash
python3 deploy/console_tunnel.py operator@server.example --port 22 --ca /private/path/ca.crt
```

SSH 密码由 OpenSSH 在终端读取。启动器通过 SSH 在内存中取得管理令牌，为浏览器生成临时的本机凭证。仅绑定回环地址，转发至网关时验证 HTTPS 证书。关闭窗口或按 Control+C 结束访问，最长 8 小时。该管理通道不会使外部 Wi-Fi 自动可达。若需 USB 演练，另外准备以 `https://127.0.0.1:28443/api/inspection` 为地址的专用眼镜包，对指定已授权设备使用 `adb -s SERIAL reverse tcp:28443 tcp:28443`。演练结束后只移除本次建立的转发。

## USB 员工版连接与重连

先在私有配置中将 `inspection.directUrl` 设为 `https://127.0.0.1:28443/api/inspection`，将 `android.glassApplicationId` 设为单独包名，例如 `com.example.inspection.employee.usb`。按上文准备调试 CA 公共证书，用本版本的工具生成眼镜专用包。下列命令从仓库根目录执行。

```bash
(
  cd android
  ./gradlew -PfieldConfig=.private/usb.properties -PglassCommissioningCa=true :glass-app:assembleDebug
  ./sync-candidate.sh --glass-only --glass-package com.example.inspection.employee.usb
)
```

核对来源、证书指纹与交付清单，将上一步输出的私有目录记为 `USB_BUNDLE`。保持管理通道开启，连接唯一一副已授权 USB 的眼镜。首次安装或升级时显式追加 `--install`。仅重连时可省略，脚本会要求已装 APK 与交付件完全一致。

```bash
python3 -B deploy/connect_usb.py --bundle "$USB_BUNDLE" --ca "$GATEWAY_CA" \
  --package com.example.inspection.employee.usb --cert-sha256 "$CERT" --install
```

脚本在访问设备前验证本机 HTTPS 健康状态。端口已被占用时停止，不覆盖原转发。安装前复用随包校验，核对角色、版本、签名和摘要，已安装相同 APK 时不重装。脚本启动员工应用，按回车结束本次连接。退出时只移除仍指向原目标的本次转发。拔线后可重新运行。USB 调试包与 Wi-Fi 包的草稿不互通，先完成原包同步再切换。以上步骤会接入实际指定的服务器，演练时使用隔离环境。

不接触设备的主机检查可运行 `python3 -B -m unittest deploy.test_connect_usb` 与 `(cd android && ./field-script-smoke.sh)`。后者需要已编译的 APK。

## API 索引

所有业务接口在 `/api/inspection` 下。除登录码兑换外使用 Bearer 鉴权，登录码、令牌不放在 URL 中。管理 API 用管理员凭证，员工 API 用员工会话。

| 用途 | 路径和方法 |
| --- | --- |
| 注册和撤权 | `GET /access`，`POST /access/{employees或terminals}`，`POST /access/{类别}/{id}/state` |
| 登录 | 管理员 `POST /pairings` 提供 `employeeId` 与 `deviceId`。员工 `POST /sessions` 提供 `deviceId` 与字符串 `code`，`GET /sessions/me` 核对当前身份，`POST /sessions/logout` 退出 |
| 派单和跟踪 | 管理员 `GET /catalog`、`POST /tasks`、`GET /tasks`、`GET /audit`。员工 `GET /tasks/next`、`POST /tasks/{id}/ack`、`POST /tasks/{id}/progress`，进度提供 `completedSteps` 和 `lastStepId` |
| 退单 | 员工 `POST /tasks/{id}/return-request`，管理员 `POST /tasks/{id}/reject-return` 或 `POST /tasks/{id}/return`，请求均包含 `reason`。双方可按权限查询 `GET /tasks/{id}/status` |
| 归档 | 员工 `POST /reports`，`Idempotency-Key` 等于任务号。逐张 `PUT /reports/{id}/photos/{photoId}`，再 `POST /reports/{id}/finalize`，只有 `state=complete` 且无缺图才可显示成功 |

接口和客户端验证参见 [隔离回环与界面测试](../server/tests/README.md)。
