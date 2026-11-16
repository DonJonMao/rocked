# 2026-11-12 Android 恢复与交付复核

本轮从历史会话恢复了用户的明确方向：继续 Rokid Glass3 企业版 Android 双端开发。已读取项目规格、验收清单、执行记录及 seed，并以当前源码和实际命令结果复核，未沿用旧测试数字。

## 本轮修复与验证范围

- 报告上传进程中断后，`sending` 恢复为尚未到期的 `failed` 时，Worker 不再提前成功退出；只要还有 pending、failed、sending 条目，就保留后续重试。
- WorkManager 在旧任务即将结束时收到新报告，会安排串行后继任务；取消旧链也不会使新报告的调度被取消。测试实际执行 WorkManager 调度图，不依赖设备或网络。
- 眼镜已保存最终步骤 ACK，但丢失 `task.complete` 时，眼镜应用重启发出的 `task.ack` 可触发手机重发已持久化的完成通知，无需再提交最后一步。
- 手机已切换下一任务时，历史任务仅接受与原记录完全相同的完成重放；按请求 taskId 查询历史，不覆盖新任务，不重置已成功上传的报告。测试使用磁盘 Room 数据库，实际关闭并重新打开。
- 并行会话完善了最终任务、历史和报告入队的同一 Room 事务，以及队列读改写事务和旧数据迁移；本轮统一回归包含这些修改。报告入队失败会回滚最终步骤；成功后重启仍有报告。
- 同一工作区的 Web 历史模板快照修复、值班工程师字段跨 Web/Android 保留，也纳入最终检查。

## 实际执行

| 检查 | 结果 | 证据 |
|---|---|---|
| `npm run typecheck`、`npm run lint`、`npm run test`、`npm run build` | 通过，47/47 单元及组件测试 | 2026-11-12 本轮命令输出；早期日志位于 `verification-20261112/` |
| 独立输出目录的构建版 Playwright | 最终 33/33 通过；包含新增历史快照及工程师导出断言 | `verification-20261112/final-e2e.log`；此前稳定复测 32/32 见 `web-audit-e2e.log` |
| `android/host-smoke.sh` | 退出 0，HOST SMOKE PASSED | `android-recovery-host-smoke-20261112.log` |
| 协议 Debug / Release 单元测试 | 各 45/45，0 失败、0 跳过 | `android/protocol/build/test-results/test{Debug,Release}UnitTest/` |
| 手机 Debug / Release 单元测试 | 各 25/25，0 失败、0 跳过 | `android/phone-app/build/test-results/test{Debug,Release}UnitTest/` |
| 双端 lint、Debug / Release 构建、离线现场脚本 | 通过 | 同一 host-smoke 日志 |
| 候选包四项 SHA-256 | 全部 OK | `rokid-rc-20261106/SHA256SUMS` 及 host-smoke 日志 |
| `android/device-preflight.sh --require-device` | 退出 1，当前 0 台设备，3 项配置提醒 | 未达到真实设备门禁，不能标为现场通过 |
| `git diff --check` | 通过 | 本轮实际命令输出 |

两套截图均覆盖 1366×768、1440×900、1920×1080 和初始、缺项、执行、暂停恢复、报告五种状态。已目视检查布局，并按 PNG 实际尺寸修正两个 manifest 共 18 项过期尺寸；全页图片高度不等于 viewport 高度。

## 中途失败及处理

- 标准 `npm run test:e2e` 首次因 5173 被既有 Vite preview 占用而未执行测试；保留原服务，改用 `PW_REUSE_SERVER=1`。
- 首次复用服务时，另一个会话同时重建及写默认 `test-results/`，出现页面等待超时和 trace 文件 ENOENT；该次 29 通过、3 失败，不记为通过。之后使用独立输出目录，在稳定的构建产物上全量复测通过。
- 完成恢复定向测试首次遇到接口修改期间的 `NoSuchMethodError`；冻结修改后用 `--rerun-tasks` 强制重编，helper 4 项及历史恢复 3 项全部通过，日志 `android-completion-recovery-20261112.log`。后续全量 host-smoke 再次通过。
- GitHub SSH 22 端口连接关闭；只读 HTTPS 查询确认远端 `main` 仍为 `9a82ba770547b1143316b95a181d9f2e5650e861`。本轮未声称新修改已经推送。

## 尚未完成的现场范围

真实 Android 手机、Glass3、企业 AK/SK、正式签名和 HTTPS 报告地址仍未到位。候选 Release 仍为 unsigned，未安装或操作真实设备，未验证真实蓝牙/P2P、按键、相机、断线时序或正式后端上传。Web 真实摄像头权限与原生打印窗口也仍待人工补测。

本轮最初记录的“下一任务抢先下发被拒后需重新连接”缺口，已在后续的任务接收重试修复中补齐，见下节。自动化证明控制器在旧任务恢复后无需新的连接事件即可重发新任务；双设备实际消息时序仍待现场复验。

现场资料与执行顺序见 [FIELD_HANDOFF.md](../android/FIELD_HANDOFF.md) 和 [SMOKE_TEST.md](../android/SMOKE_TEST.md)。本轮本机检查不能替代这些现场验收，完整 Android 目标继续保留未完成状态。

## 后续推进：新任务接收重试

- 手机普通下发、文件导入、初始化/连接恢复统一使用 `DispatchRetryController`，每 8 秒重发同一持久化任务，直到收到匹配当前任务、固定 commandId、v1、严格布尔 true 的任务 ACK。负确认保留重试，旧任务确认不会取消新任务的计时器。
- 重复 SDK ready 不建立第二条重试链；任务切换、任务完成和 Activity 销毁使旧回调失效。消息仍使用既有 `task.dispatch` / `task.ack`，没有扩展协议。
- 眼镜 `receiveTask` 在真正保存新任务后才取消旧步骤 ACK 超时并切换内存状态；拒绝、重复、写入失败均保留旧状态，避免新任务重发妨碍旧步骤确认。
- 新增 6 项控制器测试，覆盖旧任务导致首次拒绝、旧最终 ACK 恢复后自动接续、丢 ACK、重复 ready、严格消息校验、任务切换、发送失败、销毁及迟到回调。定向测试 6/6，日志 `android-dispatch-retry-20261112.log`。
- 最终 `android/host-smoke.sh` 退出 0；协议 Debug/Release 各 **45/45**，手机 Debug/Release 各 **31/31**，零失败、零跳过；双端 lint、Debug/Release 构建、现场脚本和四项 APK SHA-256 全通过。日志 `android-dispatch-handoff-host-smoke-20261112.log`。本次未改 Web，沿用上一节已验证的 Web 47/47 和 33/33 结果。
- [SMOKE_TEST.md §4.2](../android/SMOKE_TEST.md) 已加入真实设备接收/衔接验收；当前仍没有设备、企业授权、正式签名或 HTTPS 地址，未宣称现场通过。
