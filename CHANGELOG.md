# Changelog / 更新日志

This file documents **player-facing** changes and is used directly for GitHub Releases and MOD platform release notes.
<br> 本文件记录**面向玩家**的改动，内容会直接用于 GitHub Release 与模组平台的更新说明。

Internal-only changes (such as refactoring, build configuration, and documentation maintenance) are not listed.
<br> 纯内部的调整（重构、构建配置、文档整理等）不在此列出。

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
<br> 本更新日志格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
并遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

Older changelogs are archived by major and minor versions in the [Changelog Archives](changelogs/README.md).
<br> 旧版本更新日志按主版本号和次版本号归档，详见[更新日志归档](changelogs/README.md)。

Changes to the public API are tracked separately in [CHANGELOG.API.md](CHANGELOG.API.md).
<br> 公共 API 的改动单独记录在 [CHANGELOG.API.md](CHANGELOG.API.md)。

Sections appear in this order when applicable: **Added / 新增**, **Changed / 变更**, **Deprecated / 弃用**, **Removed / 移除**, **Fixed / 修复**, **Security / 安全**. Performance improvements are listed under **Changed / 变更**.
<br> 各分类按以上顺序排列，空分类省略；性能优化归入 **Changed / 变更**。

## [Unreleased / 未发布]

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