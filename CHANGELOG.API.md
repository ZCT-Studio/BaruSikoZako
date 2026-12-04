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

## [1.5.0] - 2026-12-03

### Added / 新增

- Added `BackupService.pendingRollback()` (`PendingRollback`), `BackupService.requestRollbackRestart()` / `requestRollbackRestart(boolean immediate)` (`RestartResult`), and `BackupEvent.Kind` values `ROLLBACK_RESTART_REQUESTED`, `ROLLBACK_RESTART_CANCELLED`, and `ROLLBACK_RESTART_FAILED`.
<br> 在 `BackupService` 中新增 `pendingRollback()`（`PendingRollback`）与 `requestRollbackRestart()` / `requestRollbackRestart(boolean immediate)`（`RestartResult`）接口，并在 `BackupEvent.Kind` 中新增 `ROLLBACK_RESTART_REQUESTED`、`ROLLBACK_RESTART_CANCELLED` 与 `ROLLBACK_RESTART_FAILED` 审计事件。
  - [GitHub#21]

### Security / 安全

- Blocked modifying rollback restart strategy and script path configuration keys through `BackupService.updateConfiguration`.
<br> 禁止通过 `BackupService.updateConfiguration` 修改回滚重启策略及重启脚本路径配置项。

[GitHub#21]: https://github.com/ZCT-Studio/BaruSikoZako/issues/21
