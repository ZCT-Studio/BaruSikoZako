// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import io.github.zct_studio.barusikozako.backend.Consistency;
import io.github.zct_studio.barusikozako.backend.ConfigUnits;
import io.github.zct_studio.barusikozako.core.BackupEngine;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

record ServerConfig(BackupEngine.Limits readLimits, long manifestBudget,
                    long backupIntervalSeconds, boolean captureEnabled, long preparationMillis, int mainThreadBudgetMillis,
                    int fileRetries, int fileRetryDelayMillis, int captureRetries, Consistency consistency,
                    boolean fileCloneAuto, long backupReadBytesPerSecond, String backendKeyword,
                    boolean parseGitignore, boolean parsePteroignore, boolean keepAfterRecovery, boolean keepAfterRollback,
                    RollbackRestart rollbackRestart) {
    /** 服务端回滚重启策略 */
    enum RestartMode {
        DISABLED, SCRIPT, RELAUNCH, EXTERNAL, HALT;

        static RestartMode parse(String value, boolean allowRelaunch, String key) {
            if (value == null) throw new IllegalArgumentException("missing " + key);
            return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "disabled" -> DISABLED;
                case "script" -> SCRIPT;
                case "relaunch" -> {
                    if (!allowRelaunch) throw new IllegalArgumentException(key + " cannot fall back to relaunch");
                    yield RELAUNCH;
                }
                case "external" -> EXTERNAL;
                case "halt" -> HALT;
                default -> throw new IllegalArgumentException("invalid " + key + ": " + value);
            };
        }
    }

    record RollbackRestart(
            boolean singleplayerAutoRestart,
            long singleplayerDelaySeconds,
            boolean singleplayerKickOtherPlayers,
            RestartMode serverRestartMode,
            String serverRestartScript,
            RestartMode serverRelaunchFallback,
            long serverDelaySeconds,
            boolean serverKickOtherPlayers) {}

    /** 不得通过公共 API 或通用配置更新接口修改的键（脚本路径与重启策略） */
    static final Set<String> API_PROTECTED_KEYS = Set.of(
        "rollback.singleplayer.autoRestart",
        "rollback.server.restartMode",
        "rollback.server.restartScript",
        "rollback.server.relaunchFallback"
    );

    private static final String DEFAULTS = """
        # BaruSikoZako 服务端配置
        schema=1
        backend=barusikozako_backendzstd
        verify.contentBytes=256GiB
        verify.archiveBytes=320GiB
        verify.entries=1000000
        query.manifestBytes=128MiB
        # 0 disables periodic backup requests.
        schedule.intervalSeconds=0
        # 进行实验，直到活动世界接受完成为止
        capture.enabled=true
        capture.preparationMillis=10s
        # 0 disables rejection based on synchronous save preparation time.
        capture.mainThreadBudgetMillis=0
        # 读取初始文件后进行额外尝试。 0 禁用重试
        capture.fileRetries=8
        # 线性重试延迟。如果为 50，则等待时间为 50 毫秒、100 毫秒，依此类推
        capture.fileRetryDelayMillis=50ms
        # 单文件重试仍失败时整次重新捕获的额外次数。 0 禁用
        capture.retries=1
        # 捕获一致性等级：strict 严格检查，relaxed 允许文件之间存在时间点差异
        capture.consistency=strict
        capture.fileClone=auto
        # 0 disables pacing of reads from the stable view.
        backup.readBytesPerSecond=0
        # 解析各目录的 .gitignore，与 local.gitignore 一样作为局部规则
        ignore.gitignore=false
        # 解析游戏根目录的 .pteroignore，规则路径相对于游戏根目录
        ignore.pteroignore=false
        recovery.keepAfterRecovery=false
        recovery.keepAfterRollback=true
        # 单人游戏回滚自动重新进入存档
        rollback.singleplayer.autoRestart=true
        rollback.singleplayer.delaySeconds=10s
        rollback.singleplayer.kickOtherPlayers=false
        # 独立服务端回滚自动重启策略：disabled / script / relaunch / external / halt
        rollback.server.restartMode=disabled
        rollback.server.restartScript=
        rollback.server.relaunchFallback=disabled
        rollback.server.delaySeconds=30s
        rollback.server.kickOtherPlayers=false
        """;
    private static final Set<String> FIELDS = Set.of("schema", "verify.contentBytes", "verify.archiveBytes",
        "verify.entries", "query.manifestBytes", "schedule.intervalSeconds",
        "capture.enabled", "capture.preparationMillis", "capture.pauseMillis", "capture.readOnlyMods", "capture.fileClone",
        "capture.mainThreadBudgetMillis", "capture.fileRetries", "capture.fileRetryDelayMillis",
        "capture.retries", "capture.consistency",
        "backup.readBytesPerSecond", "backend", "ignore.gitignore", "ignore.pteroignore",
        "recovery.keepAfterRecovery", "recovery.keepAfterRollback",
        "rollback.singleplayer.autoRestart", "rollback.singleplayer.delaySeconds",
        "rollback.singleplayer.kickOtherPlayers",
        "rollback.server.restartMode", "rollback.server.restartScript", "rollback.server.relaunchFallback",
        "rollback.server.delaySeconds", "rollback.server.kickOtherPlayers");

    private static int bounded(Properties settings, String key, int fallback, int min, int max) {
        int value = Integer.parseInt(settings.getProperty(key, Integer.toString(fallback)));
        if (value < min || value > max)
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        return value;
    }

    static ServerConfig load(boolean createFile) throws IOException {
        var file = LoaderBridge.configDirectory().resolve("barusikozako").resolve("server.yml");
        var defaults = defaults();
        var raw = YamlSettings.load(file, defaults, createFile, Map::of);
        var values = new LinkedHashMap<>(raw);
        // 授权已迁移到 api.yml；旧键在此剥离，避免未知键校验失败，并尽量自动迁移一次。
        boolean hasLegacyAuthorization = values.keySet().removeIf(key -> key.startsWith("api."));
        var config = parse(values);
        if (createFile && hasLegacyAuthorization) ApiConfig.loadForIntegrations();
        if (createFile) YamlSettings.rewriteLegacyQuoted(file, defaults, raw, YamlSettings.UNITS_HEADER);
        return config;
    }

    static Map<String, String> stripLegacyAuthorization(Map<String, String> values) {
        if (values.keySet().stream().noneMatch(key -> key.startsWith("api."))) return values;
        try {
            if (!java.nio.file.Files.isRegularFile(ApiConfig.file(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                ApiConfig.load(true);
        } catch (IOException failure) {
            throw new IllegalArgumentException("cannot migrate legacy api.* settings to api.yml: " + failure.getMessage(), failure);
        }
        if (!java.nio.file.Files.isRegularFile(ApiConfig.file(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("cannot remove legacy api.* settings before api.yml is persisted");
        var stripped = new LinkedHashMap<>(values);
        stripped.keySet().removeIf(key -> key.startsWith("api."));
        return stripped;
    }

    static Map<String, String> defaults() {
        var defaults = new LinkedHashMap<String, String>();
        DEFAULTS.lines().filter(line -> line.contains("=") && !line.startsWith("#")).forEach(line -> {
            int separator = line.indexOf('=');
            defaults.put(line.substring(0, separator), line.substring(separator + 1));
        });
        return defaults;
    }

    static ServerConfig parse(Map<String, String> values) throws IOException {
        var settings = new Properties();
        settings.putAll(defaults());
        settings.putAll(values);
        try {
            for (String field : settings.stringPropertyNames()) {
                if (!FIELDS.contains(field)) throw new IllegalArgumentException("unknown configuration key " + field);
            }
            if (!"1".equals(settings.getProperty("schema"))) throw new IllegalArgumentException("unsupported schema");
            var read = new BackupEngine.Limits(positiveBytes(settings, "verify.contentBytes"),
                positiveBytes(settings, "verify.archiveBytes"), positive(settings, "verify.entries"));
            long interval = ConfigUnits.seconds(settings.getProperty("schedule.intervalSeconds", "0"));
            if (interval < 0) throw new IllegalArgumentException("backup interval must be zero or positive");
            String enabled = settings.getProperty("capture.enabled", "true");
            if (!enabled.equals("true") && !enabled.equals("false")) throw new IllegalArgumentException("invalid capture.enabled");
            String fileClone = settings.getProperty("capture.fileClone", "auto");
            if (!fileClone.equals("auto") && !fileClone.equals("off")) throw new IllegalArgumentException("invalid capture.fileClone");
            String gitignore = settings.getProperty("ignore.gitignore", "false");
            if (!gitignore.equals("true") && !gitignore.equals("false")) throw new IllegalArgumentException("invalid ignore.gitignore");
            String pteroignore = settings.getProperty("ignore.pteroignore", "false");
            if (!pteroignore.equals("true") && !pteroignore.equals("false")) throw new IllegalArgumentException("invalid ignore.pteroignore");
            long preparation = ConfigUnits.milliseconds(settings.getProperty("capture.preparationMillis", "10000"));
            if (preparation < 100 || preparation > 60_000)
                throw new IllegalArgumentException("invalid capture timing budget");
            if (settings.containsKey("capture.pauseMillis"))
                System.getLogger("BaruSikoZako").log(System.Logger.Level.WARNING,
                    "Legacy capture.pauseMillis is ignored by online capture; remove it from server.yml");
            if (settings.containsKey("capture.readOnlyMods"))
                System.getLogger("BaruSikoZako").log(System.Logger.Level.WARNING,
                    "Legacy capture.readOnlyMods is ignored by online capture; remove it from server.yml");
            long readRate = ConfigUnits.bytes(settings.getProperty("backup.readBytesPerSecond", "0"));
            if (readRate < 0) throw new IllegalArgumentException("invalid read rate");
            var backend = settings.getProperty("backend");
            if (!backend.matches("[a-z][a-z0-9_-]{1,63}"))
                throw new IllegalArgumentException("invalid backend keyword");
            int mainThreadBudget = boundedMillis(settings, "capture.mainThreadBudgetMillis", 0, 60_000);
            int retries = bounded(settings, "capture.fileRetries", 8, 0, 20);
            int retryDelay = boundedMillis(settings, "capture.fileRetryDelayMillis", 50, 1000);
            int captureRetries = bounded(settings, "capture.retries", 1, 0, 5);
            var consistency = Consistency.parse(settings.getProperty("capture.consistency", "strict"));
            long spDelay = boundedSeconds(settings, "rollback.singleplayer.delaySeconds", 10, 0, 3600);
            long srvDelay = boundedSeconds(settings, "rollback.server.delaySeconds", 30, 0, 3600);
            var restartMode = RestartMode.parse(settings.getProperty("rollback.server.restartMode", "disabled"),
                true, "rollback.server.restartMode");
            var relaunchFallback = RestartMode.parse(settings.getProperty("rollback.server.relaunchFallback", "disabled"),
                false, "rollback.server.relaunchFallback");
            var scriptPath = settings.getProperty("rollback.server.restartScript", "").trim();
            if (scriptPath.length() > 1024 || scriptPath.indexOf('\n') >= 0 || scriptPath.indexOf('\r') >= 0)
                throw new IllegalArgumentException("invalid rollback.server.restartScript");
            var rollbackRestart = new RollbackRestart(
                flag(settings, "rollback.singleplayer.autoRestart"),
                spDelay,
                flag(settings, "rollback.singleplayer.kickOtherPlayers"),
                restartMode,
                scriptPath,
                relaunchFallback,
                srvDelay,
                flag(settings, "rollback.server.kickOtherPlayers"));
            return new ServerConfig(read, positiveBytes(settings, "query.manifestBytes"),
                interval, Boolean.parseBoolean(enabled), preparation, mainThreadBudget, retries, retryDelay,
                captureRetries, consistency, fileClone.equals("auto"), readRate, backend,
                Boolean.parseBoolean(gitignore), Boolean.parseBoolean(pteroignore),
                flag(settings, "recovery.keepAfterRecovery"), flag(settings, "recovery.keepAfterRollback"),
                rollbackRestart);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid backup configuration", invalid);
        }
    }

    private static long boundedSeconds(Properties settings, String key, long fallback, long min, long max) {
        long value = ConfigUnits.seconds(settings.getProperty(key, Long.toString(fallback)));
        if (value < min || value > max)
            throw new IllegalArgumentException(key + " must be between " + min + "s and " + max + "s");
        return value;
    }

    private static boolean flag(Properties settings, String key) {
        return switch (settings.getProperty(key)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false");
        };
    }

    private static long positive(Properties settings, String key) {
        long value = Long.parseLong(settings.getProperty(key));
        if (value < 1) throw new IllegalArgumentException("nonpositive configuration value for " + key);
        return value;
    }

    private static long positiveBytes(Properties settings, String key) {
        long value = ConfigUnits.bytes(settings.getProperty(key));
        if (value < 1) throw new IllegalArgumentException("nonpositive configuration value for " + key);
        return value;
    }

    private static int boundedMillis(Properties settings, String key, int fallback, int max) {
        long value = ConfigUnits.milliseconds(settings.getProperty(key, Integer.toString(fallback)));
        if (value < 0 || value > max) throw new IllegalArgumentException(key + " must be between 0 and " + max);
        return (int) value;
    }
}
