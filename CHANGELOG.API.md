# API Changelog / API 更新日志

This file documents changes to the public BaruSikoZako API and is used directly for API release notes.
<br> 本文件记录公共 BaruSikoZako API 的改动，内容会直接用于 API 的发布说明。

Changes to the main mod and its built-in backends are documented in [CHANGELOG.md](CHANGELOG.md).
<br> 主模组及其内置后端的改动记录在 [CHANGELOG.md](CHANGELOG.md)。

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
<br> 本更新日志格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
并遵循[语义化版本](https://semver.org/lang/zh-CN/)。

Older API changelogs are archived by major and minor versions in the [Changelog Archives](changelogs/README.md).
<br> 旧版 API 更新日志按主版本号和次版本号归档，详见[更新日志归档](changelogs/README.md)。

Sections appear in this order when applicable: **Added / 新增**, **Changed / 变更**, **Deprecated / 弃用**, **Removed / 移除**, **Fixed / 修复**, **Security / 安全**.
<br> 各分类按以上顺序排列，空分类省略。

## [Unreleased / 未发布]

## [1.3.0] - 2026-11-29

### Added / 新增

- Added `BackupService.subscribeEvents` for backup commands, operations, and third-party API calls.
<br> 新增 `BackupService.subscribeEvents`，用于观察杂鱼备份指令、操作和第三方 API 调用。
- Command events include the executor, optional player UUID and command input, with configuration values redacted. Operation events include the operation kind and, when available, the task ID and result. API call events include the integration ID and method name.
<br> 命令事件包含执行者、可选玩家 UUID 和命令内容，配置值会被隐藏。操作事件包含操作类型以及可用时的任务 ID 和结果。API 调用事件包含集成 ID 和方法名。
- Observation callbacks run asynchronously with a bounded queue. Listener registration, unregistration and API calls made directly inside callbacks do not produce API call events. When authorization is enabled, global observation is available to maintenance integrations.
<br> 观察事件回调异步执行，使用有界队列。监听器注册、退订及回调内直接发起的 API 调用不会产生 API 调用事件。启用授权时，维护集成可订阅全局观察事件。
- Added lifecycle callbacks for restoring a world from a recovery point.
<br> 新增从恢复点恢复世界的生命周期回调。
- The `OFFLINE_RECOVERY` lifecycle context identifies the source world and recovery directory. A successful restore reports `RecoveryRestored`.
<br> `OFFLINE_RECOVERY` 生命周期上下文提供来源存档和恢复点目录，恢复成功后报告 `RecoveryRestored` 结果。
- `GameContext` exposes a read-only server view to integrations: `getOnlinePlayerCount()`, `isDedicatedServer()`, `isWorldLoaded()`, `sendMessageToAdmins(String)`, `sendMessageToPlayers(String)` and `subscribeServerEvents(ServerEventListener)`. Every method may be called from any thread, message delivery is forwarded to the game thread, and queries throw `IllegalStateException` once the server is stopping or the world is no longer loaded instead of returning stale or zero values.
<br> `GameContext` 向集成提供只读的服务器视图：`getOnlinePlayerCount()`、`isDedicatedServer()`、`isWorldLoaded()`、`sendMessageToAdmins(String)`、`sendMessageToPlayers(String)` 与 `subscribeServerEvents(ServerEventListener)`。所有方法都可以在任意线程调用，消息投递会转发到游戏线程；服务器正在关闭或世界已卸载时查询抛出 `IllegalStateException`，不会返回过期值或零。
- `BackupIntegration.onGameContext(GameContext)` delivers that view after `onBackupService`. It is a default method, so integrations compiled against 1.2.0 keep loading and running unchanged.
<br> `BackupIntegration.onGameContext(GameContext)` 在 `onBackupService` 之后交付该视图。它是默认方法，因此基于 1.2.0 编译的集成可以原样加载与运行。
- `ServerEventListener` receives `onServerStarted`, `onServerEmpty` and `onServerOccupied` on the integration thread. Edges are only reported when the player count crosses zero, the initial state is silent, nothing is replayed for listeners registered later, and the returned handle unsubscribes idempotently.
<br> `ServerEventListener` 在集成线程上接收 `onServerStarted`、`onServerEmpty` 与 `onServerOccupied`。只有人数跨越零时才报告边沿，初始状态静默，晚注册的监听器不会收到历史事件，返回的句柄可幂等解除订阅。

>**_This Changelog is AIGC and verified_**
><br>**_本次更新日志为AI生成内容，并且经过验证_**