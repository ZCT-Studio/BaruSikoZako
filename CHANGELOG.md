# Changelog / 更新日志

Please read [CHANGELOG.README.md](CHANGELOG.README.md)!
<br> 请先阅读 [CHANGELOG.README.md](CHANGELOG.README.md)！

## [Unreleased / 未发布]

## [1.3.1] - 2026-11-29

### Added / 新增

- Zstd can limit the number of retained full backups with `maxFullBackups`. The default of 0 disables automatic deletion. Removing a full backup also removes snapshots that depend on it.
<br> Zstd 可通过 `maxFullBackups` 限制保留的全量备份数量。默认值 0 表示关闭自动删除。删除全量备份时也会删除依赖它的快照。
- Use `/zakobak_zstd clean <count>` to request cleanup of the oldest full backups and their dependants. Use `clean y-<ID>` to confirm or `clean n-<ID>` to cancel the request.
<br> 使用 `/zakobak_zstd clean <数量>` 请求清理最旧的全量备份和依赖快照，再用 `clean y-<ID>` 确认或 `clean n-<ID>` 取消。
- Configure whether to keep the displaced world through `recovery.keepAfterRecovery` and `recovery.keepAfterRollback`. Recovery defaults to discarding it after success and rollback defaults to keeping it.
<br> 通过 `recovery.keepAfterRecovery` 和 `recovery.keepAfterRollback` 设置是否保留被替换的原世界。恢复点恢复成功后默认清理原世界，备份回滚成功后默认保留原世界。

### Changed / 变更

- Universal mod JARs share one bundled Zstd backend across loaders, reducing the download size by about 4.3 MiB.
<br> 全加载器本体 JAR 共用一份内嵌 Zstd 后端，下载体积减少约 4.3 MiB。
- Zstd bump to v1.4.0.
<br> Zstd 版本提升至 v1.4.0。

### Fixed / 修复

- Recovery notices now say the world was recovered and show the selected recovery point time in UTC. Command help lists the current rollback, recovery and Zstd cleanup syntax.
<br> 恢复提示现在显示世界已恢复，并列出所选恢复点的 UTC 时间。指令帮助同步更新了回滚、恢复和 Zstd 清理用法。

>**_This Changelog is AIGC and verified_**
><br>**_本次更新日志为AI生成内容，并且经过验证_**

## [1.3.0] - 2026-11-29

### Added / 新增

- Added world-scoped recovery points with startup restoration, cleanup, and cancellation commands.
<br> 新增按存档分组的恢复点，以及启动前恢复、清理和取消指令。
- Recovery points are stored under `barusikozako/recovery/<world>/`. Use `/barusikozako recovery <point>` to queue a restore, `recovery force <world>:<point>` to select another world's point, and `recovery clean <point>` or `recovery clean other <world>:<point>` to clean up points. Restoring a recovery point preserves the displaced world as another recovery point.
<br> 恢复点保存在 `barusikozako/recovery/<存档名>/`。使用 `/barusikozako recovery <恢复点>` 排队恢复，使用 `recovery force <存档名>:<恢复点>` 选择其他存档的恢复点，使用 `recovery clean <恢复点>` 或 `recovery clean other <存档名>:<恢复点>` 清理恢复点。恢复时，原世界会保存为新的恢复点。
- Added `/barusikozako cancel recovery` to cancel a queued recovery. A queued recovery point is protected from cleanup until its request is cancelled or completed.
<br> 新增 `/barusikozako cancel recovery`，用于取消排队中的恢复。恢复点排队期间受到清理保护，直到请求取消或完成。
- Added `/barusikozako cancel rollback` to cancel a queued rollback.
<br> 新增 `/barusikozako cancel rollback`，用于取消排队中的回滚。
- Added `zakobak_zstd` and `zakobackup_zstd` command aliases for Zstd configuration.
<br> 新增 `zakobak_zstd` 和 `zakobackup_zstd` 指令别名，用于配置 Zstd。
- Integrations now receive the server state view after the backup service: online player count, dedicated-server flag, world-loaded flag, message delivery to players or administrators, and subscribable server lifecycle events (started, empty, occupied). Values are consistent snapshots that can be read from any thread, and queries fail loudly once the world is unloading instead of reporting an empty server.
<br> 集成现在会在备份服务之后收到服务器状态视图：在线人数、是否独立服务器、世界是否加载、向玩家或管理员发送消息，以及可订阅的服务器生命周期事件（启动、无人、有人）。数值是一致快照，可在任意线程读取；世界卸载后查询会明确失败，而不是报告“空服”。
- Every change of the online player count is logged once (`Online players 1 -> 0`), and integration log lines now reach `latest.log` through SLF4J instead of only the console.
<br> 在线人数每次变化都会记录一行（`Online players 1 -> 0`）；集成日志改走 SLF4J 写入 `latest.log`，不再只出现在控制台。
- Scheduled integrations can therefore run on player-state boundaries without polling: `server.empty` fires only when the count drops to zero, `server.occupied` only when it rises from zero, and neither fires for the initial state or during shutdown.
<br> 因此定时类集成可以基于玩家状态边沿工作而无需轮询：`server.empty` 只在人数降为零时触发，`server.occupied` 只在人数从零上升时触发；初始状态与关闭过程都不产生事件。

### Fixed / 修复

- Fixed recovery-point cleanup on Windows when directories on the same volume were incorrectly identified as crossing a filesystem boundary. Interrupted cleanup can be retried with the same command.
<br> 修复 Windows 上清理恢复点时，同一卷内的目录被误判为跨文件系统的问题。中断后的清理可使用原命令重试。

>**_This Changelog is AIGC and verified_**
><br>**_本次更新日志为AI生成内容，并且经过验证_**