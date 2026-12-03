# Changelog / 更新日志

Please read [CHANGELOG.README.md](CHANGELOG.README.md)!
<br> 请先阅读 [CHANGELOG.README.md](CHANGELOG.README.md)！

## [Unreleased / 未发布]

### Added / 新增

- Added configurable automatic restart after rollback for both singleplayer (auto-reopen world enabled by default with 10s countdown and optional immediate kick/login block) and dedicated servers (`disabled` by default, supporting `script`, `relaunch` with preflight fallback, `external`, and `halt`, 30s default countdown, and optional immediate kick/login block), with percentage-ranged countdown BossBar colors in `progress.yml`, 10s red failure BossBar, and `/barusikozako rollback <selector> now` with two-step `y-<token>` / `n-<token>` confirmation.
<br> 新增回滚后自动重启配置策略：单人游戏默认开启自动退出并重新进入存档（默认 10 秒倒计时、可选立即踢出其他玩家并阻止重连）；独立服务端默认 `disabled`，支持 `script`、`relaunch`（倒计时前预检并支持回退策略，禁止回退到自身）、`external` 与 `halt`（默认 30 秒倒计时、可选立即踢出并阻止重连）；在 `progress.yml` 新增按剩余百分比区间配色的倒计时 BossBar 与 10 秒红色满条失败提示，并支持 `/barusikozako rollback <选择器> now` 跳过倒计时（需 `y-<确认码>` / `n-<确认码>` 二次确认）。
- Added a native singleplayer backup screen for creating, browsing, verifying, deleting and restoring backups, and for cancelling queued rollbacks. Open it from the archive-box icon on the right edge of a world entry or from the pause menu. On Minecraft 26.2+, the pause-menu archive-box icon is on the far right of the middle row. Earlier versions put the button above Save and Quit. The game resumes only during online capture, and the pause-menu entry explains when the service is unavailable.
<br> 新增单人游戏原生备份界面，支持创建、浏览、校验、删除和恢复备份，以及取消待执行回滚。可通过存档条目右侧的档案盒图标离线管理，也可从暂停菜单进入。Minecraft 26.2 起，暂停菜单的档案盒图标在中间一排最右侧，旧版本的按钮在「保存并退出」上方。游戏只在在线捕获期间继续运行，备份服务不可用时暂停菜单入口会给出提示。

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

## [1.4.0] - 2026-12-02

### Added / 新增

- Added FastCDC content-defined chunking (`cdc`) and combined traditional + deduplicated backup modes (`full_fixed-chunks`, `incremental_fixed-chunks`, `differential_fixed-chunks`, `full_cdc`, `incremental_cdc`, `differential_cdc`), with per-mode snapshot layout labels.
<br> 新增 FastCDC 可变分块去重模式（`cdc`）以及全部 6 种传统与去重组合备份模式（`full_fixed-chunks`、`incremental_fixed-chunks`、`differential_fixed-chunks`、`full_cdc`、`incremental_cdc`、`differential_cdc`），并按实际模式记录与展示快照类型。
- Added configurable deduplication options: chunk sizes (`256KB` fixed, `64KB/256KB/1MB` CDC by default), hash algorithms (`SHA-256`, `SHA-512`, `SHA3-256`), duplicate detection toggle, independent manifests, unreferenced block cleanup, block retention duration, repository storage limit, optional pool isolation (`dedup.isolatePools`), and optional write-time verification of existing blocks (`dedup.verifyExistingOnWrite`).
<br> 新增去重快照可配项：分块大小（默认固定 `256KB`、CDC `64KB/256KB/1MB`）、哈希算法（`SHA-256`、`SHA-512`、`SHA3-256`）、重复块检测开关、独立清单开关、未引用块清理开关、数据块保留时间、存储空间上限、可选分块池隔离（`dedup.isolatePools`）及写入命中校验开关（`dedup.verifyExistingOnWrite`）。
- Added automatic backup age retention (`retention.maxAgeSeconds`, disabled by default) with optional strict mode (`retention.strictAgeDeletion`, disabled by default; when off, a dependency chain is only removed after all its dependants expire).
<br> 新增备份时间保留策略（`retention.maxAgeSeconds`，默认关闭）及可选严格模式（`retention.strictAgeDeletion`，默认关闭，关闭时需等待整条依赖链全部过期才整体删除）。
- Applied automatic full-backup count retention per source and kept each source's newest full backup family during age cleanup. Deduplicated block retention starts when GC first observes an unreferenced block. Isolated pools use their own retention, and shared pools use the longer duration.
<br> 自动按数量保留全量备份时按备份来源分别计算，按时间清理时保留每个来源最新的全量备份家族。去重块的保留期从 GC 首次发现块无引用时起算，独立池各用各的保留期，共享池采用其中较长的保留期。
- Deleting a baseline snapshot with dependants via `/barusikozako delete` now requires two-step confirmation (`delete y-<ID>` / `delete n-<ID>`) and reports how many dependent backups will be removed.
<br> 使用 `/barusikozako delete` 删除存在依赖备份的基线快照时，现在需要二次确认（`delete y-<ID>` / `delete n-<ID>`）并提示将连带删除的依赖数量。
- Added `/zakobak_zstd gc` to manually trigger garbage collection of expired snapshots and unreferenced dedup blocks, and automatically sweep unreferenced dedup blocks when all snapshots are deleted.
<br> 新增 `/zakobak_zstd gc` 手动触发垃圾回收（清理过期快照与未引用去重块），并在全部快照被删除时同步清理未引用去重数据块。
- Manual Zstd GC reports when marking exceeds its budget and block cleanup is skipped. Dedup storage limits include commit records and snapshot statistics. Standalone validates migrated configuration before replacing the original.
<br> 手动 Zstd GC 会报告标记预算耗尽导致的块清理跳过。去重存储限额计入提交记录与快照统计。Standalone 在替换原文件前验证迁移后的配置。

### Changed / 变更

- Modularized `barusikozako_backendzstd.yml` into `schema: 2` (`traditional` and `dedup` blocks) with automatic migration from `schema: 1`, defaulted `writeMode` to `incremental` and `gcIntervalSeconds` to `6h`, and enabled automatic latest-full baseline selection and rollover for differential backups.
<br> 将 `barusikozako_backendzstd.yml` 升级为模块化 `schema: 2`（`traditional` 与 `dedup` 两大配置块）并自动迁移 `schema: 1` 旧配置；默认 `writeMode` 为 `incremental`、`gcIntervalSeconds` 为 `6h`，差异备份默认自动选择最新全量基线并支持按数量/比例/时间阈值自动轮转。
- Deduplicated snapshots now record and display their newly written archive size (`archiveBytes`), and skip redundant decompression checks on existing dedup block hits by default (`dedup.verifyExistingOnWrite: false`) for faster backups; periodic `verify` is recommended to detect underlying storage corruption.
<br> 去重快照现在会记录并展示本次新增占用体积（`archiveBytes`），且写入命中已有去重块时默认跳过重复解压校验（`dedup.verifyExistingOnWrite: false`）以大幅提升备份速度；建议定期执行 `verify` 以排查底层存储损坏。
- Unified YAML configuration files (`server.yml`, `api.yml`, and backend configs) to native YAML scalar types with automatic migration from legacy quoted files (JavaAgent/Standalone rewrites preserve standard headers only), raised the config size limit to 64 KiB, updated `progress.yml` (`schema: 4`) keys to `camelCase` (legacy `schema: 3` files remain readable with their existing settings), and set `verify.nonInitiated.audience` to `operators` by default.
<br> 统一 `server.yml`、`api.yml` 与后端配置文件为原生 YAML 标量类型并自动迁移旧版引号格式（JavaAgent/Standalone 迁移重写仅保留标准头部注释），配置大小上限放宽至 64 KiB，将 `progress.yml`（`schema: 4`）键名统一为 `camelCase`（旧版 `schema: 3` 仍可读取并保留原有设置），并将 `verify.nonInitiated.audience` 默认值调整为 `operators`。

### Fixed / 修复

- Failed or cancelled deduplicated backups now attempt safe rollback even if closing snapshot metadata fails. If reference marking exceeds its rollback budget, blocks are retained for GC.
<br> 去重备份失败或取消时，即使关闭快照元数据失败也会尝试安全回滚。即时回滚的引用标记预算耗尽时，数据块保留至后续 GC。
- Agent, Standalone and game configuration migrations now validate YAML consistently. If atomic replacement fails and the original is intact, the validated settings remain active. Unreadable integration authorization settings deny external integrations.
<br> Agent、Standalone 与游戏内配置迁移统一校验 YAML。原子替换失败且原文件完整时，已校验的配置继续生效。集成授权配置无法读取时，拒绝外部集成。

>**_This Changelog is AIGC and verified_**
><br>**_本次更新日志为AI生成内容，并且经过验证_**
