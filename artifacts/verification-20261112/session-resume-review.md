# 会话恢复与集成复核（2026-11-12）

## 恢复的任务范围

根据原会话 `01a19ada-15f0-76e1-bf7b-2f26980437be` 的用户消息，本次继续的是“四号楼电气/暖通巡检流程 → Rokid Glass3 企业版 Android 适配”，不是新增 Web P1 功能。已读取项目约定、规格、验收、计划、种子数据、Android 适配及现场交接资料。

当前种子数据实查为 12 套流程、30 个设备/区域、135 个内部检查项。原机柜流程继续保留。

## 本次工作区改动及复核

本次存在多个同时工作的会话，保留并复核了共享工作区的改动，没有覆盖其他会话的实现。

- 历史任务清单始终读取所选任务的模板快照。新增端到端回归实际完成两次任务，验证修改模板、刷新、切换历史任务和选择下一任务模板后的清单与只读照片。
- Web 下发 JSON、Android 协议和报告保留可选的 `schedule.engineer`；旧文件不含此字段仍兼容，非字符串值明确拒绝。它仅记录值班工程师姓名，不代表审核或签名。
- 上传调度使用 `APPEND_OR_REPLACE`，避免新报告在当前 Worker 即将完成时入队却丢失后续调度。实际 WorkManager 图测试覆盖串行后继和取消后恢复。
- 同步队列在恢复等待期、重试退避期继续保持唤醒；最终步骤、历史和报告入队在同一 Room 事务提交。旧报告迁移与新队列合并，保留已上传状态；相关 Room/SQLite 测试覆盖落盘失败回滚、重新打开、重复完成和混合队列迁移。
- 眼镜重启后的任务确认可重新取得终态通知；已归档任务按 taskId 查询，不用当前任务冒充旧任务。相关恢复测试保留在手机测试模块。
- 现场交接说明区分源码构建与候选包安装：企业授权、包名、客户端编号、报告地址与签名变化均需重新构建，修改交付目录配置不会更新旧 APK。

## 当前检查证据

- `npm run typecheck && npm run lint && npm run test && npm run build`：退出 0，47 项单元/组件测试通过。
- `./android/host-smoke.sh`：退出 0，见 [完整日志](integrated-android-root.log)。协议 Debug/Release 各 45 项、手机 Debug/Release 各 25 项测试均无失败或跳过；双端 lint、Debug/Release 构建、现场脚本离线演练和四项 APK 校验通过。
- 新增历史切换用例单独通过，见 [定向日志](web-history-targeted-final.log) 和 [页面截图](web-history-snapshot.png)。初次定向运行因测试选择器不匹配失败，修正为明确的组合框选择器后通过。
- `PW_REUSE_SERVER=1 npm run test:e2e -- --output artifacts/verification-20261112/root-integrated-e2e-results --reporter=list`：退出 0，33/33 通过，使用独立输出目录，见 [集成日志](root-integrated-e2e.log)。测试期间核对 5173 服务实际提供本次生产构建 `index-Bqmg9ybs.js`。覆盖 12 套原表流程及三种视口，包含新增历史切换回归。
- `git diff --check`：通过。

## 尚未完成的验收

严格设备预检 `./android/device-preflight.sh --require-device` 返回 1：当前连接 0 台设备。企业 AK/SK、正式 HTTPS 报告地址和企业签名未配置；Release 仍为 unsigned。

官方双端示例、真实手机与 Glass3 的蓝牙/P2P、实体按键、相机/照片传输、断线/重启恢复和正式报告接口仍需现场验收。Web 的真实摄像头/系统权限及原生打印窗口也未人工实测。本轮本机与离线测试不替代这些验收，因此完整目标仍未达成。
