// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.zstd;

import io.github.zct_studio.barusikozako.backend.Snapshot;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** 模块化备份方式与策略定义 */
public final class ZstdMode {
    public static final int MIN_CHUNK_BYTES = 4 * 1024;
    public static final int MAX_CHUNK_BYTES = 64 * 1024 * 1024;

    private ZstdMode() {}

    public enum TraditionalKind { NONE, FULL, INCREMENTAL, DIFFERENTIAL }

    public enum DedupKind { NONE, FIXED_CHUNKS, CDC }

    public enum HashAlgorithm {
        SHA_256("SHA-256", "sha256", 32),
        SHA_512("SHA-512", "sha512", 64),
        SHA3_256("SHA3-256", "sha3-256", 32);

        private final String displayName;
        private final String storageDir;
        private final int digestBytes;

        HashAlgorithm(String displayName, String storageDir, int digestBytes) {
            this.displayName = displayName;
            this.storageDir = storageDir;
            this.digestBytes = digestBytes;
        }

        public String displayName() { return displayName; }
        public String storageDir() { return storageDir; }
        public int digestBytes() { return digestBytes; }
        public int hexLength() { return digestBytes * 2; }

        public MessageDigest newDigest() {
            try {
                return MessageDigest.getInstance(displayName);
            } catch (NoSuchAlgorithmException e) {
                throw new AssertionError("Missing standard JCA algorithm: " + displayName, e);
            }
        }

        public static HashAlgorithm parse(String value) {
            if (value == null) throw new IllegalArgumentException("Missing hash algorithm");
            return switch (value.strip().toUpperCase(Locale.ROOT)) {
                case "SHA-256", "SHA256" -> SHA_256;
                case "SHA-512", "SHA512" -> SHA_512;
                case "SHA3-256", "SHA3_256" -> SHA3_256;
                default -> throw new IllegalArgumentException("Unsupported hash algorithm: " + value);
            };
        }
    }

    /** 传统与去重的组合描述 */
    public record ModeSpec(TraditionalKind traditional, DedupKind dedup) {
        public static final ModeSpec FULL = new ModeSpec(TraditionalKind.FULL, DedupKind.NONE);
        public static final ModeSpec INCREMENTAL = new ModeSpec(TraditionalKind.INCREMENTAL, DedupKind.NONE);
        public static final ModeSpec DIFFERENTIAL = new ModeSpec(TraditionalKind.DIFFERENTIAL, DedupKind.NONE);
        public static final ModeSpec FIXED_CHUNKS = new ModeSpec(TraditionalKind.NONE, DedupKind.FIXED_CHUNKS);
        public static final ModeSpec CDC = new ModeSpec(TraditionalKind.NONE, DedupKind.CDC);
        public static final ModeSpec FULL_FIXED_CHUNKS = new ModeSpec(TraditionalKind.FULL, DedupKind.FIXED_CHUNKS);
        public static final ModeSpec INCREMENTAL_FIXED_CHUNKS = new ModeSpec(TraditionalKind.INCREMENTAL, DedupKind.FIXED_CHUNKS);
        public static final ModeSpec DIFFERENTIAL_FIXED_CHUNKS = new ModeSpec(TraditionalKind.DIFFERENTIAL, DedupKind.FIXED_CHUNKS);
        public static final ModeSpec FULL_CDC = new ModeSpec(TraditionalKind.FULL, DedupKind.CDC);
        public static final ModeSpec INCREMENTAL_CDC = new ModeSpec(TraditionalKind.INCREMENTAL, DedupKind.CDC);
        public static final ModeSpec DIFFERENTIAL_CDC = new ModeSpec(TraditionalKind.DIFFERENTIAL, DedupKind.CDC);

        public ModeSpec {
            Objects.requireNonNull(traditional);
            Objects.requireNonNull(dedup);
            if (traditional == TraditionalKind.NONE && dedup == DedupKind.NONE)
                throw new IllegalArgumentException("Backup mode must specify traditional or dedup kind");
        }

        public boolean isDedup() { return dedup != DedupKind.NONE; }
        public boolean isDelta() { return traditional == TraditionalKind.INCREMENTAL || traditional == TraditionalKind.DIFFERENTIAL; }
        public boolean isIncremental() { return traditional == TraditionalKind.INCREMENTAL; }
        public boolean isDifferential() { return traditional == TraditionalKind.DIFFERENTIAL; }

        /** 触发强制全量轮转后的目标布局 */
        public Snapshot.Layout rolledOverLayout() {
            return switch (dedup) {
                case NONE -> Snapshot.Layout.FULL;
                case FIXED_CHUNKS -> traditional == TraditionalKind.NONE ? Snapshot.Layout.FIXED_CHUNKS : Snapshot.Layout.FULL_FIXED_CHUNKS;
                case CDC -> traditional == TraditionalKind.NONE ? Snapshot.Layout.CDC : Snapshot.Layout.FULL_CDC;
            };
        }

        public Snapshot.Layout layout() {
            return switch (traditional) {
                case NONE -> dedup == DedupKind.FIXED_CHUNKS ? Snapshot.Layout.FIXED_CHUNKS : Snapshot.Layout.CDC;
                case FULL -> switch (dedup) {
                    case NONE -> Snapshot.Layout.FULL;
                    case FIXED_CHUNKS -> Snapshot.Layout.FULL_FIXED_CHUNKS;
                    case CDC -> Snapshot.Layout.FULL_CDC;
                };
                case INCREMENTAL -> switch (dedup) {
                    case NONE -> Snapshot.Layout.INCREMENTAL;
                    case FIXED_CHUNKS -> Snapshot.Layout.INCREMENTAL_FIXED_CHUNKS;
                    case CDC -> Snapshot.Layout.INCREMENTAL_CDC;
                };
                case DIFFERENTIAL -> switch (dedup) {
                    case NONE -> Snapshot.Layout.DIFFERENTIAL;
                    case FIXED_CHUNKS -> Snapshot.Layout.DIFFERENTIAL_FIXED_CHUNKS;
                    case CDC -> Snapshot.Layout.DIFFERENTIAL_CDC;
                };
            };
        }

        public String configKeyword() {
            return switch (layout()) {
                case FULL -> "full";
                case INCREMENTAL -> "incremental";
                case DIFFERENTIAL -> "differential";
                case FIXED_CHUNKS -> "fixed-chunks";
                case CDC -> "cdc";
                case FULL_FIXED_CHUNKS -> "full_fixed-chunks";
                case INCREMENTAL_FIXED_CHUNKS -> "incremental_fixed-chunks";
                case DIFFERENTIAL_FIXED_CHUNKS -> "differential_fixed-chunks";
                case FULL_CDC -> "full_cdc";
                case INCREMENTAL_CDC -> "incremental_cdc";
                case DIFFERENTIAL_CDC -> "differential_cdc";
            };
        }

        public static ModeSpec parseConfig(String value) {
            if (value == null) throw new IllegalArgumentException("Missing Zstd write mode");
            return switch (value.strip().toLowerCase(Locale.ROOT)) {
                case "full" -> FULL;
                case "incremental" -> INCREMENTAL;
                case "differential" -> DIFFERENTIAL;
                case "fixed-chunks", "fixed-chunks-preview" -> FIXED_CHUNKS;
                case "cdc" -> CDC;
                case "full_fixed-chunks" -> FULL_FIXED_CHUNKS;
                case "incremental_fixed-chunks" -> INCREMENTAL_FIXED_CHUNKS;
                case "differential_fixed-chunks" -> DIFFERENTIAL_FIXED_CHUNKS;
                case "full_cdc" -> FULL_CDC;
                case "incremental_cdc" -> INCREMENTAL_CDC;
                case "differential_cdc" -> DIFFERENTIAL_CDC;
                default -> throw new IllegalArgumentException("Unknown Zstd write mode: " + value);
            };
        }

        public static ModeSpec parseOperation(String operation) {
            if (operation == null) throw new IllegalArgumentException("Missing Zstd operation");
            return switch (operation) {
                case "FULL", "REBUILD" -> FULL;
                case "INCREMENTAL" -> INCREMENTAL;
                case "DIFFERENTIAL" -> DIFFERENTIAL;
                case "FIXED_CHUNKS" -> FIXED_CHUNKS;
                case "CDC" -> CDC;
                case "FULL_FIXED_CHUNKS" -> FULL_FIXED_CHUNKS;
                case "INCREMENTAL_FIXED_CHUNKS" -> INCREMENTAL_FIXED_CHUNKS;
                case "DIFFERENTIAL_FIXED_CHUNKS" -> DIFFERENTIAL_FIXED_CHUNKS;
                case "FULL_CDC" -> FULL_CDC;
                case "INCREMENTAL_CDC" -> INCREMENTAL_CDC;
                case "DIFFERENTIAL_CDC" -> DIFFERENTIAL_CDC;
                default -> throw new IllegalArgumentException("Unsupported Zstd operation: " + operation);
            };
        }

        public static ModeSpec fromLegacyWriteMode(ZstdRepository.WriteMode mode) {
            return switch (mode) {
                case FULL -> FULL;
                case INCREMENTAL -> INCREMENTAL;
                case DIFFERENTIAL -> DIFFERENTIAL;
                case EXPERIMENTAL_FIXED_CHUNKS -> FIXED_CHUNKS;
            };
        }
    }

    public record FullPolicy(int maxFullBackups) {
        public static final FullPolicy DEFAULT = new FullPolicy(0);
        public FullPolicy {
            if (maxFullBackups < 0) throw new IllegalArgumentException("maxFullBackups must be nonnegative");
        }
    }

    public record IncrementalPolicy(int maxFullBackups, int maxIncrementals, int fullThresholdPercent,
                                    long fullIntervalSeconds) {
        public static final IncrementalPolicy DEFAULT = new IncrementalPolicy(0, 8, 0, 0);
        public IncrementalPolicy {
            if (maxFullBackups < 0 || maxIncrementals < 0 || maxIncrementals > ZstdOverlay.MAX_DEPTH ||
                fullThresholdPercent < 0 || fullThresholdPercent > 100 || fullIntervalSeconds < 0)
                throw new IllegalArgumentException("Invalid incremental backup policy");
        }
    }

    public record DifferentialPolicy(int maxFullBackups, int maxDifferentials, int fullThresholdPercent,
                                     long fullIntervalSeconds, UUID baseline) {
        public static final DifferentialPolicy DEFAULT = new DifferentialPolicy(0, 8, 80, 0, null);
        public DifferentialPolicy {
            if (maxFullBackups < 0 || maxDifferentials < 0 || maxDifferentials > ZstdOverlay.MAX_DEPTH ||
                fullThresholdPercent < 0 || fullThresholdPercent > 100 || fullIntervalSeconds < 0)
                throw new IllegalArgumentException("Invalid differential backup policy");
        }
    }

    public record DedupPolicy(DedupKind kind, int maxFullBackups, int chunkSize,
                              int minChunkSize, int avgChunkSize, int maxChunkSize,
                              boolean deduplication, HashAlgorithm hashAlgorithm,
                              boolean independentManifest, boolean cleanUnreferenced,
                              long blockRetentionSeconds, long storageLimitBytes, long fullIntervalSeconds,
                              boolean isolatePools, boolean verifyExistingOnWrite) {
        public static final DedupPolicy DEFAULT_FIXED = new DedupPolicy(
            DedupKind.FIXED_CHUNKS, 0, 256_000, 256_000, 256_000, 256_000,
            true, HashAlgorithm.SHA_256, true, true, 0, 0, 0, false, false);
        public static final DedupPolicy DEFAULT_CDC = new DedupPolicy(
            DedupKind.CDC, 0, 256_000, 64_000, 256_000, 1_000_000,
            true, HashAlgorithm.SHA_256, true, true, 0, 0, 0, false, false);

        public DedupPolicy {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(hashAlgorithm);
            if (kind == DedupKind.NONE) throw new IllegalArgumentException("DedupPolicy requires FIXED_CHUNKS or CDC");
            if (maxFullBackups < 0 || blockRetentionSeconds < 0 || storageLimitBytes < 0 || fullIntervalSeconds < 0)
                throw new IllegalArgumentException("Dedup retention/limit settings must be nonnegative");
            if (kind == DedupKind.FIXED_CHUNKS) {
                if (chunkSize < MIN_CHUNK_BYTES || chunkSize > MAX_CHUNK_BYTES)
                    throw new IllegalArgumentException("fixed-chunks chunkSize must be between 4KiB and 64MiB");
            } else {
                if (minChunkSize < MIN_CHUNK_BYTES || maxChunkSize > MAX_CHUNK_BYTES ||
                    minChunkSize > avgChunkSize || avgChunkSize > maxChunkSize)
                    throw new IllegalArgumentException("CDC chunk sizes must satisfy 4KiB <= min <= avg <= max <= 64MiB");
            }
        }

        public int effectiveMaxChunkBytes() {
            return kind == DedupKind.FIXED_CHUNKS ? chunkSize : maxChunkSize;
        }
    }

    public record PolicySet(FullPolicy full, IncrementalPolicy incremental, DifferentialPolicy differential,
                            DedupPolicy fixedChunks, DedupPolicy cdc) {
        public static final PolicySet DEFAULT = new PolicySet(
            FullPolicy.DEFAULT, IncrementalPolicy.DEFAULT, DifferentialPolicy.DEFAULT,
            DedupPolicy.DEFAULT_FIXED, DedupPolicy.DEFAULT_CDC);

        public PolicySet {
            Objects.requireNonNull(full);
            Objects.requireNonNull(incremental);
            Objects.requireNonNull(differential);
            Objects.requireNonNull(fixedChunks);
            Objects.requireNonNull(cdc);
        }

        public int maxFullBackups(ModeSpec mode) {
            return switch (mode.traditional()) {
                case FULL -> full.maxFullBackups();
                case INCREMENTAL -> incremental.maxFullBackups();
                case DIFFERENTIAL -> differential.maxFullBackups();
                case NONE -> mode.dedup() == DedupKind.FIXED_CHUNKS
                    ? fixedChunks.maxFullBackups() : cdc.maxFullBackups();
            };
        }

        public DedupPolicy dedup(DedupKind kind) {
            return switch (kind) {
                case FIXED_CHUNKS -> fixedChunks;
                case CDC -> cdc;
                case NONE -> null;
            };
        }

    }
}
