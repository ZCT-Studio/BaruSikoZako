# Changelog / 更新日志

Please read [CHANGELOG.README.md](CHANGELOG.README.md)!
<br> 请先阅读 [CHANGELOG.README.md](CHANGELOG.README.md)！

## [Unreleased / 未发布]

### Added / 新增

- Added Forge support for Minecraft 26.4.
<br> 新增 Minecraft 26.4 的 Forge 支持。

## [1.5.1] - 2026-12-04

### Changed / 变更

- Strict online backups verify eligible physically copied files while reading them for backup, and supported Zstd modes reuse the verified whole-file SHA-256.
<br> 严格在线备份会在读取符合条件的物理复制文件时同步校验，受支持的 Zstd 模式会复用已校验的整文件 SHA-256。
  - [GitHub#31]

### Fixed / 修复

- Fixed backup progress totals and reported logical bytes to count only files included after applying ignore rules.
<br> 修复备份进度总量和逻辑字节的统计，只计入应用排除规则后实际备份的文件。
  - [GitHub#34]

### Security / 安全

- Online backup now rejects a staged file whose bytes differ from the data read during copying, including in relaxed mode.
<br> 在线备份会拒绝内容与复制时读取的数据不一致的暂存文件，宽松模式下也会执行这项校验。

[GitHub#31]: https://github.com/ZCT-Studio/BaruSikoZako/issues/31
[GitHub#34]: https://github.com/ZCT-Studio/BaruSikoZako/issues/34

## [1.5.0] - 2026-12-03

### Added / 新增

- Added configurable automatic restart after rollback for both singleplayer (auto-reopen world enabled by default with 10s countdown and optional immediate kick/login block) and dedicated servers (`disabled` by default, supporting `script`, `relaunch` with preflight fallback, `external`, and `halt`, 30s default countdown, and optional immediate kick/login block), with percentage-ranged countdown BossBar colors in `progress.yml`, 10s red failure BossBar, and `/barusikozako rollback <selector> now` with two-step `y-<token>` / `n-<token>` confirmation.
<br> 新增回滚后自动重启配置策略：单人游戏默认开启自动退出并重新进入存档（默认 10 秒倒计时、可选立即踢出其他玩家并阻止重连）；独立服务端默认 `disabled`，支持 `script`、`relaunch`（倒计时前预检并支持回退策略，禁止回退到自身）、`external` 与 `halt`（默认 30 秒倒计时、可选立即踢出并阻止重连）；在 `progress.yml` 新增按剩余百分比区间配色的倒计时 BossBar 与 10 秒红色满条失败提示，并支持 `/barusikozako rollback <选择器> now` 跳过倒计时（需 `y-<确认码>` / `n-<确认码>` 二次确认）。
  - [GitHub#21]
  - [GitHub#22]
- Added a native singleplayer backup screen for creating, browsing, verifying, deleting and restoring backups, and for cancelling queued rollbacks. Open it from the archive-box icon on the right edge of a world entry or from the pause menu. On Minecraft 26.2+, the pause-menu archive-box icon is on the far right of the middle row. Earlier versions put the button above Save and Quit. The game resumes only during online capture, and the pause-menu entry explains when the service is unavailable.
<br> 新增单人游戏原生备份界面，支持创建、浏览、校验、删除和恢复备份，以及取消待执行回滚。可通过存档条目右侧的档案盒图标离线管理，也可从暂停菜单进入。Minecraft 26.2 起，暂停菜单的档案盒图标在中间一排最右侧，旧版本的按钮在「保存并退出」上方。游戏只在在线捕获期间继续运行，备份服务不可用时暂停菜单入口会给出提示。
  - [GitHub#23]
- Added a rebindable shortcut for opening the backup manager in singleplayer, bound to semicolon by default and listed in its own BaruSikoZako category.
<br> 新增单人游戏备份管理快捷键，默认绑定分号，可在按键设置的 BaruSikoZako 分类中修改。

### Changed / 变更

- Changed `dedup.verifyExistingOnWrite` in `barusikozako_backendzstd.yml` to default to `true`, so existing deduplicated blocks are re-verified on write hits by default.
<br> 将 `barusikozako_backendzstd.yml` 中的 `dedup.verifyExistingOnWrite` 默认值改为 `true`，默认在写入命中已有去重块时重新校验数据块完整性。

### Fixed / 修复

- Fixed rollback restart handling when a countdown already exists or singleplayer reopening fails, and kept cancellation of queued recoveries available from the backup screen.
<br> 修复已有倒计时或单人存档重进失败时的回滚界面卡死，并支持在备份界面取消已排队的恢复点回滚。
- Fixed Windows relaunch with spaces in the argument file path and removed temporary arguments after startup. On Linux and macOS, restart script preflight now requires execute permission.
<br> 修复 Windows 重启参数文件路径含空格时的启动问题，启动后清理临时参数文件。Linux 和 macOS 的重启脚本预检现在会检查执行权限。
- Cleaned abandoned offline backup staging directories while holding the staging lock.
<br> 离线备份会在持有暂存锁时清理崩溃遗留的暂存目录。
- Isolated the standalone workstation staging directory per world with a cross-process lock so concurrent backups of different worlds under the same game root no longer delete each other's staging files, and concurrent backups of the same world fail clearly.
<br> 为独立工作站的暂存目录按存档隔离并增加跨进程锁，修复同一游戏根目录下并发备份不同存档时后启动任务误删前一个任务暂存文件的问题，并对同一存档的并发备份给出明确占用提示。
  - [GitHub#19]

[GitHub#19]: https://github.com/ZCT-Studio/BaruSikoZako/issues/19
[GitHub#21]: https://github.com/ZCT-Studio/BaruSikoZako/issues/21
[GitHub#22]: https://github.com/ZCT-Studio/BaruSikoZako/issues/22
[GitHub#23]: https://github.com/ZCT-Studio/BaruSikoZako/issues/23
