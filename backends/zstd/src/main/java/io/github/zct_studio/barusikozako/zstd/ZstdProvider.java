// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.zstd;

import io.github.zct_studio.barusikozako.backend.BackendProvider;
import io.github.zct_studio.barusikozako.backend.ConfigUnits;
import io.github.zct_studio.barusikozako.backend.ManagedRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class ZstdProvider implements BackendProvider {
    public static final String CURRENT_SCHEMA = "2";
    private static final Set<String> LEGACY_KEYS = Set.of(
        "schema", "level", "compressionThreads", "writeMode", "baseline",
        "gcIntervalSeconds", "maxIncrementals", "fullThresholdPercent",
        "fullIntervalSeconds", "maxFullBackups"
    );

    @Override public String keyword() { return "barusikozako_backendzstd"; }

    @Override public Map<String, String> defaults() {
        var map = new LinkedHashMap<String, String>();
        map.put("schema", CURRENT_SCHEMA);
        map.put("writeMode", "incremental");
        map.put("level", "3");
        map.put("compressionThreads", "1");
        map.put("gcIntervalSeconds", "6h");

        // 保留时间策略
        map.put("retention.maxAgeSeconds", "0");
        map.put("retention.strictAgeDeletion", "false");

        // 传统备份块
        map.put("traditional.full.maxFullBackups", "0");

        map.put("traditional.incremental.maxFullBackups", "0");
        map.put("traditional.incremental.maxIncrementals", "8");
        map.put("traditional.incremental.fullThresholdPercent", "0");
        map.put("traditional.incremental.fullIntervalSeconds", "0");

        map.put("traditional.differential.maxFullBackups", "0");
        map.put("traditional.differential.maxDifferentials", "8");
        map.put("traditional.differential.fullThresholdPercent", "80");
        map.put("traditional.differential.fullIntervalSeconds", "0");
        map.put("traditional.differential.baseline", "");

        // 去重快照块
        map.put("dedup.isolatePools", "false");
        map.put("dedup.verifyExistingOnWrite", "false");
        map.put("dedup.fixed-chunks.maxFullBackups", "0");
        map.put("dedup.fixed-chunks.chunkSize", "256KB");
        map.put("dedup.fixed-chunks.deduplication", "true");
        map.put("dedup.fixed-chunks.hashAlgorithm", "SHA-256");
        map.put("dedup.fixed-chunks.independentManifest", "true");
        map.put("dedup.fixed-chunks.cleanUnreferenced", "true");
        map.put("dedup.fixed-chunks.blockRetentionSeconds", "0");
        map.put("dedup.fixed-chunks.storageLimitBytes", "0");
        map.put("dedup.fixed-chunks.fullIntervalSeconds", "0");

        map.put("dedup.cdc.maxFullBackups", "0");
        map.put("dedup.cdc.minChunkSize", "64KB");
        map.put("dedup.cdc.avgChunkSize", "256KB");
        map.put("dedup.cdc.maxChunkSize", "1MB");
        map.put("dedup.cdc.deduplication", "true");
        map.put("dedup.cdc.hashAlgorithm", "SHA-256");
        map.put("dedup.cdc.independentManifest", "true");
        map.put("dedup.cdc.cleanUnreferenced", "true");
        map.put("dedup.cdc.blockRetentionSeconds", "0");
        map.put("dedup.cdc.storageLimitBytes", "0");
        map.put("dedup.cdc.fullIntervalSeconds", "0");
        return java.util.Collections.unmodifiableMap(map);
    }

    @Override public List<Command> commands() {
        return List.of(
            new Command("full", "FULL", false),
            new Command("incremental", "INCREMENTAL", false),
            new Command("differential", "DIFFERENTIAL", false, true),
            new Command("fixed-chunks", "FIXED_CHUNKS", false),
            new Command("cdc", "CDC", false),
            new Command("full_fixed-chunks", "FULL_FIXED_CHUNKS", false),
            new Command("incremental_fixed-chunks", "INCREMENTAL_FIXED_CHUNKS", false),
            new Command("differential_fixed-chunks", "DIFFERENTIAL_FIXED_CHUNKS", false, true),
            new Command("full_cdc", "FULL_CDC", false),
            new Command("incremental_cdc", "INCREMENTAL_CDC", false),
            new Command("differential_cdc", "DIFFERENTIAL_CDC", false, true),
            new Command("rebuild", "REBUILD", true)
        );
    }

    @Override public Map<String, String> migrate(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) return defaults();
        String schema = raw.getOrDefault("schema", CURRENT_SCHEMA);
        if (!"1".equals(schema)) return raw;
        for (var key : raw.keySet()) {
            if (!LEGACY_KEYS.contains(key)) throw new IllegalArgumentException("Unknown Zstd schema 1 setting: " + key);
        }
        var migrated = new LinkedHashMap<>(defaults());
        if (raw.containsKey("level")) migrated.put("level", raw.get("level"));
        if (raw.containsKey("compressionThreads")) migrated.put("compressionThreads", raw.get("compressionThreads"));
        if (raw.containsKey("gcIntervalSeconds")) migrated.put("gcIntervalSeconds", raw.get("gcIntervalSeconds"));
        if (raw.containsKey("writeMode")) {
            String wm = raw.get("writeMode");
            migrated.put("writeMode", "fixed-chunks-preview".equals(wm) ? "fixed-chunks" : wm);
        }
        if (raw.containsKey("maxFullBackups")) {
            String maxFull = raw.get("maxFullBackups");
            migrated.put("traditional.full.maxFullBackups", maxFull);
            migrated.put("traditional.incremental.maxFullBackups", maxFull);
            migrated.put("traditional.differential.maxFullBackups", maxFull);
            migrated.put("dedup.fixed-chunks.maxFullBackups", maxFull);
            migrated.put("dedup.cdc.maxFullBackups", maxFull);
        }
        if (raw.containsKey("maxIncrementals"))
            migrated.put("traditional.incremental.maxIncrementals", raw.get("maxIncrementals"));
        if (raw.containsKey("fullThresholdPercent"))
            migrated.put("traditional.incremental.fullThresholdPercent", raw.get("fullThresholdPercent"));
        if (raw.containsKey("fullIntervalSeconds")) {
            String interval = raw.get("fullIntervalSeconds");
            migrated.put("traditional.incremental.fullIntervalSeconds", interval);
            migrated.put("traditional.differential.fullIntervalSeconds", interval);
            migrated.put("dedup.fixed-chunks.fullIntervalSeconds", interval);
            migrated.put("dedup.cdc.fullIntervalSeconds", interval);
        }
        if (raw.containsKey("baseline"))
            migrated.put("traditional.differential.baseline", raw.get("baseline"));
        migrated.put("schema", CURRENT_SCHEMA);
        return java.util.Collections.unmodifiableMap(migrated);
    }

    @Override public Settings configure(Map<String, String> input) {
        var values = migrate(input);
        var defaultKeys = defaults();
        for (var key : values.keySet()) {
            if (!defaultKeys.containsKey(key)) throw new IllegalArgumentException("Unknown Zstd setting: " + key);
        }
        if (!values.getOrDefault("schema", CURRENT_SCHEMA).equals(CURRENT_SCHEMA))
            throw new IllegalArgumentException("Unsupported Zstd configuration schema");

        var compression = new ZstdRepository.Compression(
            Integer.parseInt(values.getOrDefault("level", "3")),
            Integer.parseInt(values.getOrDefault("compressionThreads", "1")));
        var mode = ZstdMode.ModeSpec.parseConfig(values.getOrDefault("writeMode", "incremental"));
        long gc = ConfigUnits.seconds(values.getOrDefault("gcIntervalSeconds", "6h"));
        if (gc < 0) throw new IllegalArgumentException("gcIntervalSeconds must be nonnegative");
        long maxAgeSeconds = nonnegativeSeconds(values, "retention.maxAgeSeconds", "0");
        boolean strictAgeDeletion = bool(values, "retention.strictAgeDeletion", false);

        var full = new ZstdMode.FullPolicy(
            nonnegativeInt(values, "traditional.full.maxFullBackups", 0));

        var incremental = new ZstdMode.IncrementalPolicy(
            nonnegativeInt(values, "traditional.incremental.maxFullBackups", 0),
            nonnegativeInt(values, "traditional.incremental.maxIncrementals", 8),
            percent(values, "traditional.incremental.fullThresholdPercent", 0),
            nonnegativeSeconds(values, "traditional.incremental.fullIntervalSeconds", "0"));

        var baselineText = values.getOrDefault("traditional.differential.baseline", "").strip();
        UUID baseline = null;
        if (!baselineText.isEmpty()) {
            baseline = UUID.fromString(baselineText);
            if (!baseline.toString().equals(baselineText))
                throw new IllegalArgumentException("Zstd differential baseline must be a canonical UUID");
        }
        var differential = new ZstdMode.DifferentialPolicy(
            nonnegativeInt(values, "traditional.differential.maxFullBackups", 0),
            nonnegativeInt(values, "traditional.differential.maxDifferentials", 8),
            percent(values, "traditional.differential.fullThresholdPercent", 80),
            nonnegativeSeconds(values, "traditional.differential.fullIntervalSeconds", "0"),
            baseline);

        boolean isolatePools = bool(values, "dedup.isolatePools", false);
        boolean verifyExistingOnWrite = bool(values, "dedup.verifyExistingOnWrite", false);
        int fixedChunkBytes = boundedChunkBytes(values, "dedup.fixed-chunks.chunkSize", "256KB");
        var fixedChunks = new ZstdMode.DedupPolicy(
            ZstdMode.DedupKind.FIXED_CHUNKS,
            nonnegativeInt(values, "dedup.fixed-chunks.maxFullBackups", 0),
            fixedChunkBytes, fixedChunkBytes, fixedChunkBytes, fixedChunkBytes,
            bool(values, "dedup.fixed-chunks.deduplication", true),
            ZstdMode.HashAlgorithm.parse(values.getOrDefault("dedup.fixed-chunks.hashAlgorithm", "SHA-256")),
            bool(values, "dedup.fixed-chunks.independentManifest", true),
            bool(values, "dedup.fixed-chunks.cleanUnreferenced", true),
            nonnegativeSeconds(values, "dedup.fixed-chunks.blockRetentionSeconds", "0"),
            nonnegativeBytes(values, "dedup.fixed-chunks.storageLimitBytes", "0"),
            nonnegativeSeconds(values, "dedup.fixed-chunks.fullIntervalSeconds", "0"),
            isolatePools, verifyExistingOnWrite);

        int cdcMin = boundedChunkBytes(values, "dedup.cdc.minChunkSize", "64KB");
        int cdcAvg = boundedChunkBytes(values, "dedup.cdc.avgChunkSize", "256KB");
        int cdcMax = boundedChunkBytes(values, "dedup.cdc.maxChunkSize", "1MB");
        var cdc = new ZstdMode.DedupPolicy(
            ZstdMode.DedupKind.CDC,
            nonnegativeInt(values, "dedup.cdc.maxFullBackups", 0),
            cdcAvg, cdcMin, cdcAvg, cdcMax,
            bool(values, "dedup.cdc.deduplication", true),
            ZstdMode.HashAlgorithm.parse(values.getOrDefault("dedup.cdc.hashAlgorithm", "SHA-256")),
            bool(values, "dedup.cdc.independentManifest", true),
            bool(values, "dedup.cdc.cleanUnreferenced", true),
            nonnegativeSeconds(values, "dedup.cdc.blockRetentionSeconds", "0"),
            nonnegativeBytes(values, "dedup.cdc.storageLimitBytes", "0"),
            nonnegativeSeconds(values, "dedup.cdc.fullIntervalSeconds", "0"),
            isolatePools, verifyExistingOnWrite);

        var policies = new ZstdMode.PolicySet(full, incremental, differential, fixedChunks, cdc);
        final UUID configuredBaseline = baseline;
        return new Settings() {
            @Override public int maxFullBackups() { return policies.maxFullBackups(mode); }

            @Override public int maxFullBackups(String operation) {
                if ("CONFIGURED".equals(operation)) return policies.maxFullBackups(mode);
                return policies.maxFullBackups(ZstdMode.ModeSpec.parseOperation(operation));
            }

            @Override public Optional<UUID> configuredBaseline() {
                return Optional.ofNullable(configuredBaseline);
            }

            @Override public long maintenanceIntervalSeconds() { return gc; }

            @Override public long maxBackupAgeSeconds() { return maxAgeSeconds; }

            @Override public boolean strictAgeDeletion() { return strictAgeDeletion; }

            @Override public boolean supports(String operation) {
                if ("CONFIGURED".equals(operation) || "REBUILD".equals(operation)) return true;
                try {
                    ZstdMode.ModeSpec.parseOperation(operation);
                    return true;
                } catch (IllegalArgumentException unknown) {
                    return false;
                }
            }

            @Override public ManagedRepository open(java.nio.file.Path path, DirectoryPersistence persistence,
                                                     String operation, UUID requestedBaseline) throws java.io.IOException {
                var selected = "CONFIGURED".equals(operation) ? mode : ZstdMode.ModeSpec.parseOperation(operation);
                UUID effectiveBaseline = requestedBaseline != null ? requestedBaseline
                    : (selected.isDifferential() ? configuredBaseline : null);
                return ZstdRepository.open(path, persistence::force, compression, selected, effectiveBaseline, policies);
            }
        };
    }

    private static int nonnegativeInt(Map<String, String> values, String key, int fallback) {
        int value = Integer.parseInt(values.getOrDefault(key, Integer.toString(fallback)).strip());
        if (value < 0) throw new IllegalArgumentException(key + " must be nonnegative");
        return value;
    }

    private static int percent(Map<String, String> values, String key, int fallback) {
        int value = Integer.parseInt(values.getOrDefault(key, Integer.toString(fallback)).strip());
        if (value < 0 || value > 100) throw new IllegalArgumentException(key + " must be between 0 and 100");
        return value;
    }

    private static long nonnegativeSeconds(Map<String, String> values, String key, String fallback) {
        long value = ConfigUnits.seconds(values.getOrDefault(key, fallback));
        if (value < 0) throw new IllegalArgumentException(key + " must be nonnegative");
        return value;
    }

    private static long nonnegativeBytes(Map<String, String> values, String key, String fallback) {
        long value = ConfigUnits.bytes(values.getOrDefault(key, fallback));
        if (value < 0) throw new IllegalArgumentException(key + " must be nonnegative");
        return value;
    }

    private static int boundedChunkBytes(Map<String, String> values, String key, String fallback) {
        long bytes = ConfigUnits.bytes(values.getOrDefault(key, fallback));
        if (bytes < ZstdMode.MIN_CHUNK_BYTES || bytes > ZstdMode.MAX_CHUNK_BYTES)
            throw new IllegalArgumentException(key + " must be between 4KiB and 64MiB");
        return (int) bytes;
    }

    private static boolean bool(Map<String, String> values, String key, boolean fallback) {
        String value = values.getOrDefault(key, Boolean.toString(fallback)).strip();
        if ("true".equals(value)) return true;
        if ("false".equals(value)) return false;
        throw new IllegalArgumentException(key + " must be true or false");
    }
}
