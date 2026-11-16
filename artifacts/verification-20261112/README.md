# 2026-11-12 中断恢复验证

本轮先读取原规格、验收、seed 和执行日志，再在原工程继续修复。原任务包、已保存数据和原有预览进程均保留。

## Web

修复：已完成任务的左侧步骤列表读取该任务的模板快照。完成 4 号楼任务后刷新、编辑模板或选择下一任务模板，不再把旧任务步骤显示成默认机柜流程或新版标题。12 套流程均补查刷新后历史步骤及只读详情。

| 实际命令 | 结果 | 日志 |
|---|---|---|
| `npm run typecheck` | 通过；增加历史切换用例后再次通过 | `final-typecheck.log` |
| `npm run lint` | 通过；增加历史切换用例后再次通过 | `final-lint.log` |
| `npm run test` | 5 个文件、47/47 通过 | `final-unit.log` |
| `npm run build` | 通过 | `final-build.log` |
| `PW_REUSE_SERVER=1 DEMO_BUILD=1 PLAYWRIGHT_HTML_OUTPUT_DIR=artifacts/verification-20261112/e2e-report npm run test:e2e -- --output=artifacts/verification-20261112/e2e-results` | 构建版 32/32 通过，含 12 套流程的新增历史步骤断言 | `final-e2e.log` |
| `PW_REUSE_SERVER=1 DEMO_BUILD=1 PLAYWRIGHT_HTML_OUTPUT_DIR=artifacts/verification-20261112/history-fixed-report npm run test:e2e -- tests/e2e/inspection.spec.ts --grep '已完成任务的步骤清单' --output=artifacts/verification-20261112/history-fixed-results` | 新增历史切换回归 1/1 通过 | `history-fixed-e2e.log` |
| `git diff --check` | 通过 | 终端实际执行 |

随后合入值班工程师字段桥接并重新构建，最终集成执行 `npm run test:e2e -- --output artifacts/verification-20261112/root-integrated-e2e-results --reporter=list`，**33/33 全量通过**（`root-integrated-e2e.log`）。字段桥接后的单元/组件仍为 **47/47**（`web-engineer-unit.log`），typecheck 通过（`web-engineer-typecheck.log`）。浏览器测试复用原 `127.0.0.1:5173` 的 Vite preview 进程，服务的是本轮重新生成的 `dist/`，测试浏览器上下文独立，不操作演示用户存储。

### 失败与修复记录

- 新增组件回归在改代码前明确失败（找不到原任务的步骤按钮），修复后组件 11/11、全量 47/47 通过。
- 首次 E2E 存在并行运行，日志被交叉写入，trace 目录出现 `ENOENT`；该轮不作为通过证据。保留原始 `web-e2e.log`，最终使用独立输出/报告目录及单次运行锁，32/32 通过。
- 新历史切换测试首次用 `getByLabel('切换查看任务')`，页面选择器仅有 title 可访问名称，导致等待超时；改用 `getByRole('combobox', ...)` 后 1/1 通过。原失败证据在 `history-e2e.log` 和 `history-results/`。

### 图像与人工边界

`../screenshots/` 与 `../screenshots/building4/` 保存 1366×768、1440×900、1920×1080 的各五类状态，共 30 张。目视核查另记 `visual-review.md`。

真实摄像头、系统权限、原生打印窗口、Glass3 实机和企业服务仍需现场验收；本轮不把模拟媒体、离线脚本或主机构建当作真机通过。

## Android

`android/host-smoke.sh` 最终通过，日志为 [android-host-smoke-2026-11-12-final.log](../android-host-smoke-2026-11-12-final.log)；另一路集成复核也通过，见 `integrated-android-root.log`。读取实际 JUnit XML：协议 Debug/Release 各 **45/45**，手机端各 **25/25**，无失败、错误或跳过。双端 lint、Debug/Release 构建、离线现场脚本和候选包四项 SHA-256 均通过。

本轮修复完成任务与报告队列分开写入的崩溃窗口、并发队列更新、旧队列迁移、历史任务终态重放、后台报告重试及被拒绝下发的错误成功提示；同时保留现场交接澄清和工程师字段桥接。新增 6 项 Robolectric 测试实际运行 Room/SQLite，验证重开恢复、故障回滚、成功状态不重置、旧快照补队列、混合旧/新数据迁移、旧任务重放不改新活动任务。独立代码复核提出的两处数据归属问题已修复。

候选包仍在 `../rokid-rc-20261106/`，目录名沿用原交付路径，内容为本轮构建；以其 `SHA256SUMS` 为准。Release 尚未企业签名。预检 0 个软件失败、4 个外部条件提醒：企业 AK/SK、正式 HTTPS 地址、企业签名、真实手机与 Glass3。现场仍需按 `android/FIELD_HANDOFF.md` 执行，不得用本机结果替代现场验收。
