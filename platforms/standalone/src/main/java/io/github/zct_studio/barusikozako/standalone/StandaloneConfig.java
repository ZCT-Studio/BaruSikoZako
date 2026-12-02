// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.standalone;

import io.github.zct_studio.barusikozako.backend.Consistency;
import io.github.zct_studio.barusikozako.backend.ConfigUnits;
import io.github.zct_studio.barusikozako.core.BackupEngine;
import io.github.zct_studio.barusikozako.zstd.ZstdProvider;
import java.io.IOException;
import io.github.zct_studio.barusikozako.internal.CheckedYaml;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 独立工作站配置。键名与游戏内 {@code config/barusikozako/server.yml} 及
 * {@code barusikozako_backendzstd.yml} 保持一致，使命令行操作与游戏内一致。
 */
public final class StandaloneConfig {
    public static final String DEFAULT_BACKEND = "barusikozako_backendzstd";

    @FunctionalInterface
    private interface Validator {
        void validate(Map<String, String> values) throws IOException;
    }

    private static final Map<String, String> SERVER_DEFAULTS = Map.ofEntries(
        Map.entry("schema", "1"),
        Map.entry("backend", DEFAULT_BACKEND),
        Map.entry("verify.contentBytes", "256GiB"),
        Map.entry("verify.archiveBytes", "320GiB"),
        Map.entry("verify.entries", "1000000"),
        Map.entry("query.manifestBytes", "128MiB"),
        Map.entry("backup.readBytesPerSecond", "0"),
        Map.entry("capture.consistency", "strict"),
        Map.entry("ignore.gitignore", "false"),
        Map.entry("ignore.pteroignore", "false"));

    private static final String SERVER_HEADER = """
        # BaruSikoZako 独立工作站配置（离线备份 / 回滚）
        # Time: ms, s, m, h, d, w, M/month (30 days), y (365 days)
        # Size: B/Byte, KB, MB, GB, TB (decimal); KiB, MiB, GiB, TiB (binary)

        """;

    private record ServerSettings(String backend, BackupEngine.Limits limits, long manifestBudget, long readRate,
                                  Consistency consistency, boolean gitignore, boolean pteroignore) {}

    private record MigrationOutput(String originalText, byte[] encoded) {}

    private final String backendKeyword;
    private final BackupEngine.Limits readLimits;
    private final long manifestBudget;
    private final long readBytesPerSecond;
    private final Consistency consistency;
    private final boolean parseGitignore;
    private final boolean parsePteroignore;
    private final Map<String, String> backendSettings;

    private StandaloneConfig(String backendKeyword, BackupEngine.Limits readLimits, long manifestBudget,
                             long readBytesPerSecond, Consistency consistency, boolean parseGitignore,
                             boolean parsePteroignore, Map<String, String> backendSettings) {
        this.backendKeyword = backendKeyword;
        this.readLimits = readLimits;
        this.manifestBudget = manifestBudget;
        this.readBytesPerSecond = readBytesPerSecond;
        this.consistency = consistency;
        this.parseGitignore = parseGitignore;
        this.parsePteroignore = parsePteroignore;
        this.backendSettings = backendSettings;
    }

    public String backendKeyword() { return backendKeyword; }
    public BackupEngine.Limits readLimits() { return readLimits; }
    public long manifestBudget() { return manifestBudget; }
    public long readBytesPerSecond() { return readBytesPerSecond; }
    public Consistency consistency() { return consistency; }
    public boolean parseGitignore() { return parseGitignore; }
    public boolean parsePteroignore() { return parsePteroignore; }
    public Map<String, String> backendSettings() { return backendSettings; }

    public static synchronized StandaloneConfig load(Path configDir) throws IOException {
        if (!Files.isDirectory(configDir)) Files.createDirectories(configDir);
        var serverFile = configDir.resolve("server.yml");
        var server = loadYaml(serverFile, SERVER_DEFAULTS, SERVER_HEADER);
        var parsed = parseServer(server);
        var backend = parsed.backend();

        var provider = new ZstdProvider();
        var backendDefaults = provider.defaults();
        var backendFile = configDir.resolve(backend + ".yml");
        var rawBackend = loadYaml(backendFile, backendDefaults, backendHeader(backend));
        var migrated = migrateBackend(provider, rawBackend);
        var backendValues = new LinkedHashMap<>(backendDefaults);
        backendValues.putAll(migrated);
        // 校验后端配置（复用 ZstdProvider 的校验语义）
        validateBackend(provider, backendValues);
        var serverData = migrationOutput(serverFile, server, server, SERVER_DEFAULTS, SERVER_HEADER,
            false, StandaloneConfig::parseServer);
        var backendData = migrationOutput(backendFile, rawBackend, backendValues, backendDefaults,
            backendHeader(backend), !migrated.equals(rawBackend), values -> validateBackend(provider, values));
        // Both outputs are validated first. Each file is replaced independently and can be retried on the next load.
        if (serverData != null) CheckedYaml.persistMigration(serverFile, serverData.encoded(), serverData.originalText());
        if (backendData != null) CheckedYaml.persistMigration(backendFile, backendData.encoded(), backendData.originalText());

        return new StandaloneConfig(backend, parsed.limits(), parsed.manifestBudget(), parsed.readRate(),
            parsed.consistency(), parsed.gitignore(), parsed.pteroignore(), Map.copyOf(backendValues));
    }

    private static String backendHeader(String backend) {
        return "# BaruSikoZako backend configuration: " + backend + "\n"
            + "# Time: ms, s, m, h, d, w, M/month (30 days), y (365 days)\n\n";
    }

    /** 返回生效中的 server.yml 扁平键值。 */
    public static synchronized Map<String, String> serverValues(Path configDir) throws IOException {
        var values = new LinkedHashMap<>(SERVER_DEFAULTS);
        values.putAll(loadYaml(configDir.resolve("server.yml"), SERVER_DEFAULTS, SERVER_HEADER));
        return values;
    }

    /** 返回生效中的后端 yml 扁平键值。 */
    public static synchronized Map<String, String> backendValues(Path configDir) throws IOException {
        var server = serverValues(configDir);
        var backend = backendKeyword(server);
        var provider = new ZstdProvider();
        var defaults = provider.defaults();
        var values = new LinkedHashMap<>(defaults);
        values.putAll(migrateBackend(provider, loadYaml(configDir.resolve(backend + ".yml"), defaults, backendHeader(backend))));
        return values;
    }

    public static synchronized void setServerValue(Path configDir, String key, String value) throws IOException {
        var defaults = SERVER_DEFAULTS;
        if (!defaults.containsKey(key)) throw new IOException("Unknown server configuration key: " + key);
        if ("schema".equals(key)) throw new IOException("The schema key is read-only");
        var file = configDir.resolve("server.yml");
        var original = loadText(file, defaults, SERVER_HEADER);
        var values = new LinkedHashMap<>(defaults);
        values.putAll(flatten(original));
        values.put(key, value);
        CheckedYaml.replace(file, validatedOutput(values, SERVER_HEADER, StandaloneConfig::parseServer), original);
    }

    public static synchronized void setBackendValue(Path configDir, String key, String value) throws IOException {
        var backend = backendKeyword(serverValues(configDir));
        var defaults = new ZstdProvider().defaults();
        if (!defaults.containsKey(key)) throw new IOException("Unknown backend configuration key: " + key);
        if ("schema".equals(key)) throw new IOException("The schema key is read-only");
        var file = configDir.resolve(backend + ".yml");
        var original = loadText(file, defaults, backendHeader(backend));
        var provider = new ZstdProvider();
        var values = new LinkedHashMap<>(defaults);
        values.putAll(migrateBackend(provider, flatten(original)));
        values.put(key, value);
        CheckedYaml.replace(file, validatedOutput(values, backendHeader(backend),
            parsed -> validateBackend(provider, parsed)), original);
    }

    private static String backendKeyword(Map<String, String> server) throws IOException {
        String keyword = server.getOrDefault("backend", DEFAULT_BACKEND);
        if (!keyword.matches("[a-z][a-z0-9_-]{1,63}")) throw new IOException("Invalid backend keyword: " + keyword);
        return keyword;
    }

    private static Map<String, String> migrateBackend(ZstdProvider provider, Map<String, String> values) throws IOException {
        try {
            return provider.migrate(values);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid Zstd configuration: " + invalid.getMessage(), invalid);
        }
    }

    private static void validateBackend(ZstdProvider provider, Map<String, String> values) throws IOException {
        try {
            provider.configure(Map.copyOf(values));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid Zstd configuration: " + invalid.getMessage(), invalid);
        }
    }

    private static ServerSettings parseServer(Map<String, String> raw) throws IOException {
        var server = new LinkedHashMap<>(SERVER_DEFAULTS);
        server.putAll(raw);
        if (!"1".equals(server.getOrDefault("schema", "1"))) throw new IOException("Unsupported Standalone server schema");
        var backend = backendKeyword(server);
        try {
            var limits = new BackupEngine.Limits(bytes(server, "verify.contentBytes"),
                bytes(server, "verify.archiveBytes"), positive(server, "verify.entries"));
            long manifest = bytes(server, "query.manifestBytes");
            long rate = ConfigUnits.bytes(server.getOrDefault("backup.readBytesPerSecond", "0"));
            if (rate < 0) throw new IllegalArgumentException("invalid read rate");
            return new ServerSettings(backend, limits, manifest, rate,
                Consistency.parse(server.getOrDefault("capture.consistency", "strict")),
                bool(server, "ignore.gitignore"), bool(server, "ignore.pteroignore"));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid Standalone server configuration: " + invalid.getMessage(), invalid);
        }
    }

    private static byte[] validatedOutput(Map<String, String> values, String header, Validator validator) throws IOException {
        validator.validate(values);
        return CheckedYaml.encode(values, header, Map.of());
    }

    private static long bytes(Map<String, String> values, String key) {
        long value = ConfigUnits.bytes(values.getOrDefault(key, "0"));
        if (value < 1) throw new IllegalArgumentException("nonpositive value for " + key);
        return value;
    }

    private static long positive(Map<String, String> values, String key) {
        long value = Long.parseLong(values.getOrDefault(key, "0"));
        if (value < 1) throw new IllegalArgumentException("nonpositive value for " + key);
        return value;
    }

    private static boolean bool(Map<String, String> values, String key) {
        String value = values.getOrDefault(key, "false");
        if (!value.equals("true") && !value.equals("false"))
            throw new IllegalArgumentException("invalid boolean for " + key);
        return Boolean.parseBoolean(value);
    }

    /** 读取并扁平化 YAML 映射，缺失时创建默认文件。 */
    private static Map<String, String> loadYaml(Path file, Map<String, String> defaults, String header)
            throws IOException {
        return flatten(loadText(file, defaults, header));
    }

    private static String loadText(Path file, Map<String, String> defaults, String header) throws IOException {
        try {
            return CheckedYaml.readText(file);
        } catch (NoSuchFileException absent) {
            try {
                Files.write(file, CheckedYaml.encode(defaults, header, Map.of()),
                    StandardOpenOption.CREATE_NEW);
            } catch (FileAlreadyExistsException concurrent) {
                // Use the configuration that won creation.
            }
            return CheckedYaml.readText(file);
        }
    }

    private static MigrationOutput migrationOutput(Path file, Map<String, String> original,
                                                   Map<String, String> migrated, Map<String, String> defaults,
                                                   String header, boolean schemaChanged, Validator validator) throws IOException {
        var text = CheckedYaml.readText(file);
        if (!schemaChanged && !CheckedYaml.legacyQuoted(text)) return null;
        if (!flatten(text).equals(original)) throw new IOException("Configuration changed during migration: " + file);
        var merged = new LinkedHashMap<>(defaults);
        merged.putAll(migrated);
        return new MigrationOutput(text, validatedOutput(merged, header, validator));
    }

    private static Map<String, String> flatten(String text) throws IOException {
        // An empty Standalone file historically selects defaults.
        if (text.lines().allMatch(line -> line.isBlank() || line.stripLeading().startsWith("#")))
            return new LinkedHashMap<>();
        return CheckedYaml.parse(text);
    }
}
