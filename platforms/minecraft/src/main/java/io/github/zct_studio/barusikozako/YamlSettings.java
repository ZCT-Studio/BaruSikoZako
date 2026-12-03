// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import io.github.zct_studio.barusikozako.internal.CheckedYaml;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

final class YamlSettings {
    static final String SCHEMA = "schema";

    interface Migration { Map<String, String> read() throws IOException; }
    interface Validator { void validate(Map<String, String> values) throws IOException; }

    private YamlSettings() {}

    /** 单位说明头，适用于带时间与容量单位的配置文件 */
    static final String UNITS_HEADER = """
        # Time: ms, s, m, h, d, w, M/month (30 days), y (365 days)
        # 时间：ms、s、m、h、d、w、M/month（30 天）、y（365 天）
        # Size: B/Byte, KB, MB, GB, TB (decimal); KiB, MiB, GiB, TiB (binary)
        # 容量：B/Byte、KB、MB、GB、TB 为十进制，KiB、MiB、GiB、TiB 为二进制
        # Bare numbers use the unit named by each key
        # 纯数字使用配置项名称中的单位

        """;

    static Map<String, String> load(Path file, Map<String, String> defaults, boolean create, Migration migration)
            throws IOException {
        return load(file, defaults, create, migration, UNITS_HEADER);
    }

    static synchronized Map<String, String> load(Path file, Map<String, String> defaults, boolean create, Migration migration,
                                    String header) throws IOException {
        try {
            return CheckedYaml.parse(readText(file));
        } catch (NoSuchFileException absent) {
            var settings = new LinkedHashMap<>(defaults);
            var migrated = migration.read();
            settings.putAll(migrated);
            if (!create) return settings;
            var content = encode(settings, header);
            try {
                Files.createDirectories(file.getParent());
                if (migrated.isEmpty()) Files.write(file, content, StandardOpenOption.CREATE_NEW);
                else CheckedYaml.createMigrated(file, content);
                return settings;
            } catch (FileAlreadyExistsException concurrent) {
                return CheckedYaml.parse(readText(file));
            } catch (IOException failure) {
                if (migrated.isEmpty() || !Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw failure;
                System.getLogger("BaruSikoZako").log(System.Logger.Level.WARNING,
                    "Could not create " + file + "; using validated legacy settings in memory", failure);
                return settings;
            }
        }
    }

    /** 仅在配置通过业务校验后，将旧版引号格式的同 schema 文件迁移为原生 YAML 标量格式 */
    static synchronized void rewriteLegacyQuoted(Path file, Map<String, String> defaults,
                                                 Map<String, String> validated, String header) throws IOException {
        if (!validated.getOrDefault(SCHEMA, "").equals(defaults.getOrDefault(SCHEMA, ""))) return;
        if (Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        var text = readText(file);
        if (!CheckedYaml.legacyQuoted(text)) return;
        var merged = new LinkedHashMap<>(defaults);
        merged.putAll(validated);
        migrate(file, text, validated, merged, header);
    }

    static void migrate(Path file, String text, Map<String, String> original,
                        Map<String, String> values, String header) throws IOException {
        if (!CheckedYaml.parse(text).equals(original)) throw new IOException("Configuration changed during migration: " + file);
        CheckedYaml.persistMigration(file, encode(values, header), text);
    }

    static void change(Path file, Map<String, String> defaults, String key, String value,
                        Validator validator) throws IOException {
        change(file, defaults, key, value, validator, UNITS_HEADER, java.util.function.Function.identity());
    }

    static void change(Path file, Map<String, String> defaults, String key, String value,
                        Validator validator, java.util.function.Function<Map<String, String>, Map<String, String>> migrator)
            throws IOException {
        change(file, defaults, key, value, validator, UNITS_HEADER, migrator);
    }

    static synchronized void change(Path file, Map<String, String> defaults, String key, String value,
                                    Validator validator, String header) throws IOException {
        change(file, defaults, key, value, validator, header, java.util.function.Function.identity());
    }

    static synchronized void change(Path file, Map<String, String> defaults, String key, String value,
                                    Validator validator, String header,
                                    java.util.function.Function<Map<String, String>, Map<String, String>> migrator)
            throws IOException {
        if (SCHEMA.equals(key)) throw new IOException("The configuration schema is read-only");
        if (!defaults.containsKey(key)) throw new IOException("Unknown configuration key " + key);
        var settings = new LinkedHashMap<>(defaults);
        var original = readText(file);
        try {
            settings.putAll(migrator.apply(CheckedYaml.parse(original)));
            settings.put(key, value);
            validator.validate(settings);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid configuration in " + file.getFileName() + ": " + invalid.getMessage(), invalid);
        }
        CheckedYaml.replace(file, encode(settings, header), original);
    }

    static synchronized void writeAtomically(Path file, Map<String, String> settings, String header) throws IOException {
        CheckedYaml.replace(file, encode(settings, header), null);
    }

    private static byte[] encode(Map<String, String> settings, String header) throws IOException {
        return CheckedYaml.encode(settings, header, DESCRIPTIONS);
    }

    private static final Map<String, String> DESCRIPTIONS = Map.ofEntries(
            Map.entry("schema", "Configuration schema version\n配置格式版本"),
            Map.entry("backend", "Backup backend keyword\n备份后端标识"),
            Map.entry("schedule.intervalSeconds", "Scheduled backup interval in seconds, 0 disables scheduling\n定时备份间隔，0 表示关闭"),
            Map.entry("capture.enabled", "Enable online capture when supported\n在平台支持时启用在线捕获"),
            Map.entry("capture.preparationMillis", "Capture preparation timeout in milliseconds\n捕获准备超时"),
            Map.entry("capture.mainThreadBudgetMillis", "Main-thread preparation limit in milliseconds, 0 disables the limit\n主线程准备时间上限，0 表示不限制"),
            Map.entry("capture.fileRetries", "Additional retries when a file changes\n文件变化时的额外重试次数"),
            Map.entry("capture.fileRetryDelayMillis", "Linear file retry delay in milliseconds\n文件重试的线性延迟"),
            Map.entry("capture.retries", "Whole-capture retry count\n整次捕获重试次数"),
            Map.entry("capture.consistency", "Capture consistency: strict or relaxed\n捕获一致性，可选 strict 或 relaxed"),
            Map.entry("authorization.enabled", "Enable allowlist checks for integrations; when off, every discovered integration is activated with full rights\n是否启用集成授权名单；关闭时所有被发现的集成都会获得全部权限"),
            Map.entry("authorization.integrations", "Allowed integration IDs, comma separated (only used when enabled)\n允许的集成标识，逗号分隔（仅在启用时生效）"),
            Map.entry("authorization.maintenanceIntegrations", "Integration IDs additionally allowed to restore and delete\n额外允许恢复与删除的集成标识"),
            Map.entry("authorization.lifecycleIntegrations", "Lifecycle integration IDs\n生命周期集成标识"),
            Map.entry("capture.fileClone", "File clone strategy, auto or off\n文件克隆策略，可选 auto 或 off"),
            Map.entry("backup.readBytesPerSecond", "Read rate in bytes per second, 0 disables the limit\n每秒读取速率上限，0 表示不限制"),
            Map.entry("ignore.gitignore", "Parse .gitignore files as local rules, like local.gitignore\n解析各目录的 .gitignore，与 local.gitignore 一样作为局部规则"),
            Map.entry("ignore.pteroignore", "Parse the game root .pteroignore, paths are relative to the game root\n解析游戏根目录的 .pteroignore，规则路径相对于游戏根目录"),
            Map.entry("verify.contentBytes", "Maximum content bytes for verification\n完整校验的内容大小上限"),
            Map.entry("verify.archiveBytes", "Maximum archive bytes for verification\n完整校验的归档大小上限"),
            Map.entry("verify.entries", "Maximum entries for verification\n完整校验的条目数量上限"),
            Map.entry("query.manifestBytes", "Maximum manifest bytes for queries\n查询时清单大小上限"),
            Map.entry("rollback", "Rollback auto-restart settings\n回滚自动重启配置"),
            Map.entry("rollback.singleplayer", "Singleplayer world reopen settings after rollback\n单人游戏回滚后自动重进存档配置"),
            Map.entry("rollback.singleplayer.autoRestart", "Automatically exit and reopen the world after queueing a rollback in singleplayer\n单人游戏提交回滚后自动退出并重新进入存档"),
            Map.entry("rollback.singleplayer.delaySeconds", "Countdown delay before reopening the singleplayer world (default 10s)\n单人游戏自动重进存档前的倒计时延迟（默认 10s）"),
            Map.entry("rollback.singleplayer.kickOtherPlayers", "Immediately disconnect other LAN players when rollback restart countdown starts and block re-joining\n开始倒计时时立即踢出其他局域网玩家并在倒计时期间阻止重新加入"),
            Map.entry("rollback.server", "Dedicated server restart settings after rollback\n独立服务端回滚后自动重启配置"),
            Map.entry("rollback.server.restartMode", "Server restart strategy: disabled, script, relaunch, external, or halt\n服务端重启策略：disabled、script、relaunch、external 或 halt"),
            Map.entry("rollback.server.restartScript", "Restart script path used when restartMode is script\nrestartMode 为 script 时执行的重启脚本路径"),
            Map.entry("rollback.server.relaunchFallback", "Fallback strategy when relaunch is unavailable: disabled, script, external, or halt (cannot be relaunch)\nrelaunch 不可用时的回退策略：disabled、script、external 或 halt（不可回退到自身）"),
            Map.entry("rollback.server.delaySeconds", "Countdown delay before restarting/stopping the server (default 30s)\n服务端自动重启/关闭前的倒计时延迟（默认 30s）"),
            Map.entry("rollback.server.kickOtherPlayers", "Immediately kick other players when countdown starts and block re-joining during countdown\n开始倒计时时立即踢出其他玩家并在倒计时期间阻止重新进入"),
            Map.entry("level", "Zstd compression level, 1 to 9\nZstd 压缩等级，1 至 9"),
            Map.entry("compressionThreads", "Compression threads, 1 to 4\n压缩线程数量，1 至 4"),
            Map.entry("writeMode", "Backup mode: full, incremental, differential, fixed-chunks, cdc, or <traditional>_<dedup> (e.g. full_fixed-chunks)\n备份模式：full、incremental、differential、fixed-chunks、cdc，或组合形式 <传统>_<去重>（如 full_fixed-chunks）"),
            Map.entry("gcIntervalSeconds", "Garbage collection interval in seconds (default 6h), 0 disables it\n垃圾回收间隔（默认 6h），0 表示关闭"),
            Map.entry("retention", "Backup age retention settings\n备份时间保留策略"),
            Map.entry("retention.maxAgeSeconds", "Automatically delete backups older than this duration, 0 disables it\n备份最长保留时间（超过此时长自动删除），0 为关闭"),
            Map.entry("retention.strictAgeDeletion", "When false, a dependency chain is deleted only after all its dependants expire; when true, deleting an expired baseline also removes its dependants\n严格时间删除：关闭时需等待整条依赖链全部过期才删除；开启时基线过期即连带依赖一起删除"),
            Map.entry("traditional", "Traditional backup module settings\n传统备份块配置"),
            Map.entry("traditional.full", "Full backup settings\n全量备份配置"),
            Map.entry("traditional.full.maxFullBackups", "Maximum full backups to retain per source, 0 disables automatic deletion\n每个备份来源可保留的全量最大数量，0 为不限制"),
            Map.entry("traditional.incremental", "Incremental backup settings\n增量备份配置"),
            Map.entry("traditional.incremental.maxFullBackups", "Maximum full backups to retain per source, 0 disables automatic deletion\n每个备份来源可保留的全量最大数量，0 为不限制"),
            Map.entry("traditional.incremental.maxIncrementals", "Maximum incrementals per full backup, 0 disables this trigger\n每个全量最多增量数量，0 为不限制"),
            Map.entry("traditional.incremental.fullThresholdPercent", "Force full when cumulative incrementals reach this percent of baseline size, 0 disables\n总增量达到基线大小的百分之多少强制全量，0 为关闭"),
            Map.entry("traditional.incremental.fullIntervalSeconds", "Force full when baseline age exceeds this duration, 0 disables\n基线时间距现在多久强制全量，0 为关闭"),
            Map.entry("traditional.differential", "Differential backup settings\n差异备份配置"),
            Map.entry("traditional.differential.maxFullBackups", "Maximum full backups to retain per source, 0 disables automatic deletion\n每个备份来源可保留的全量最大数量，0 为不限制"),
            Map.entry("traditional.differential.maxDifferentials", "Maximum differentials per full backup, 0 disables this trigger\n每个全量最多差异数量，0 为不限制"),
            Map.entry("traditional.differential.fullThresholdPercent", "Force full when differential reaches this percent of baseline size, 0 disables\n差异达到基线大小的百分之多少强制全量，0 为关闭"),
            Map.entry("traditional.differential.fullIntervalSeconds", "Force full when baseline age exceeds this duration, 0 disables\n基线时间距现在多久强制全量，0 为关闭"),
            Map.entry("traditional.differential.baseline", "Optional fixed full baseline UUID for differential backups; empty selects latest full automatically\n差异备份可选固定全量基线 UUID；留空则自动选择最新全量"),
            Map.entry("dedup", "Deduplicated snapshot module settings\n去重快照块配置"),
            Map.entry("dedup.isolatePools", "Store fixed-chunks and cdc blocks in separate subdirectories instead of sharing one pool\n将 fixed-chunks 与 cdc 的数据块池分目录隔离存放，关闭时共用同一数据块池"),
            Map.entry("dedup.verifyExistingOnWrite", "Decompress and re-verify existing blocks on dedup hit during backup (slower; full checks are always done by verify)\n写入命中已有去重块时是否重新解压校验（开启会明显降低速度；完整校验可随时用 verify 执行）"),
            Map.entry("dedup.fixed-chunks", "Fixed-size chunk deduplication settings\n固定分块配置"),
            Map.entry("dedup.fixed-chunks.maxFullBackups", "Maximum full backups to retain per source, 0 disables automatic deletion\n每个备份来源可保留的全量最大数量，0 为不限制"),
            Map.entry("dedup.fixed-chunks.chunkSize", "Fixed chunk size (default 256KB)\n数据块大小（默认 256KB）"),
            Map.entry("dedup.fixed-chunks.deduplication", "Enable duplicate chunk detection and sharing\n重复数据块检测"),
            Map.entry("dedup.fixed-chunks.hashAlgorithm", "Chunk hash algorithm: SHA-256, SHA-512, SHA3-256\n数据块哈希算法：SHA-256、SHA-512、SHA3-256"),
            Map.entry("dedup.fixed-chunks.independentManifest", "Write a self-contained manifest per snapshot\n每个快照独立清单"),
            Map.entry("dedup.fixed-chunks.cleanUnreferenced", "Clean unreferenced chunks during GC\n未引用数据块清理"),
            Map.entry("dedup.fixed-chunks.blockRetentionSeconds", "Retention starts when GC first finds a block unreferenced; 0 allows immediate deletion. Shared pools use the longer duration.\n保留期从 GC 首次发现块无引用开始，0 允许立即清理。共享池采用两种模式中较长的保留期。"),
            Map.entry("dedup.fixed-chunks.storageLimitBytes", "Maximum logical bytes of committed snapshot files and both shared block stores, 0 disables. Temporary files and removed snapshots awaiting cleanup are excluded.\n已提交快照文件及两个共享块存储目录的逻辑字节数上限，0 为不限制。临时文件和待清理的已删除快照不计入。"),
            Map.entry("dedup.fixed-chunks.fullIntervalSeconds", "Force full when baseline age exceeds this duration, 0 disables\n基线时间距现在多久强制全量，0 为关闭"),
            Map.entry("dedup.cdc", "Content-defined chunking (FastCDC) settings\n可变分块（CDC）配置"),
            Map.entry("dedup.cdc.maxFullBackups", "Maximum full backups to retain per source, 0 disables automatic deletion\n每个备份来源可保留的全量最大数量，0 为不限制"),
            Map.entry("dedup.cdc.minChunkSize", "Minimum CDC chunk size (default 64KB)\n最小数据块大小（默认 64KB）"),
            Map.entry("dedup.cdc.avgChunkSize", "Average CDC chunk size (default 256KB)\n平均数据块大小（默认 256KB）"),
            Map.entry("dedup.cdc.maxChunkSize", "Maximum CDC chunk size (default 1MB)\n最大数据块大小（默认 1MB）"),
            Map.entry("dedup.cdc.deduplication", "Enable duplicate chunk detection and sharing\n重复数据块检测"),
            Map.entry("dedup.cdc.hashAlgorithm", "Chunk hash algorithm: SHA-256, SHA-512, SHA3-256\n数据块哈希算法：SHA-256、SHA-512、SHA3-256"),
            Map.entry("dedup.cdc.independentManifest", "Write a self-contained manifest per snapshot\n每个快照独立清单"),
            Map.entry("dedup.cdc.cleanUnreferenced", "Clean unreferenced chunks during GC\n未引用数据块清理"),
            Map.entry("dedup.cdc.blockRetentionSeconds", "Retention starts when GC first finds a block unreferenced; 0 allows immediate deletion. Shared pools use the longer duration.\n保留期从 GC 首次发现块无引用开始，0 允许立即清理。共享池采用两种模式中较长的保留期。"),
            Map.entry("dedup.cdc.storageLimitBytes", "Maximum logical bytes of committed snapshot files and both shared block stores, 0 disables. Temporary files and removed snapshots awaiting cleanup are excluded.\n已提交快照文件及两个共享块存储目录的逻辑字节数上限，0 为不限制。临时文件和待清理的已删除快照不计入。"),
            Map.entry("dedup.cdc.fullIntervalSeconds", "Force full when baseline age exceeds this duration, 0 disables\n基线时间距现在多久强制全量，0 为关闭"),
            Map.entry("recovery.keepAfterRecovery", "Keep the displaced world after restoring a recovery point\n从恢复点恢复后保留原世界"),
            Map.entry("recovery.keepAfterRollback", "Keep the displaced world after rolling back a backup\n从备份回滚后保留原世界")
    );

    static String readText(Path file) throws IOException {
        return CheckedYaml.readText(file);
    }
}
