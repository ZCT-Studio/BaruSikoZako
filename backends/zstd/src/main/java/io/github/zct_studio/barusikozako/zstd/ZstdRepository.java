// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.zstd;

import io.github.zct_studio.barusikozako.backend.internal.VerifiedContent;
import io.github.zct_studio.barusikozako.backend.Entry;
import io.github.zct_studio.barusikozako.backend.Repository;
import io.github.zct_studio.barusikozako.backend.Snapshot;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;

/** 用于初始受控文件开发路径的本地 Zstd 存储库 */
public final class ZstdRepository implements io.github.zct_studio.barusikozako.backend.ManagedRepository {
    private static final String ARCHIVE = "data.tar.zst";
    static final String MANIFEST = "manifest.jsonl";
    static final String CHUNK_INDEX = "chunks.idx";
    static final String CHUNK_STAGE = "chunk.tmp";
    /** 可选展示统计，旧快照可以没有该文件。 */
    static final String STATS = "stats";
    private static final String COMMIT = "commit";
    private static final String STATS_HEADER = "BaruSikoZako zstd stats 1\n";
    private static final int ROLLBACK_REFERENCE_LIMIT = 65_536;
    private static final int DEDUP_STATS_RESERVE =
        ("elapsedMillis=" + Long.MAX_VALUE + "\nlogicalBytes=" + Long.MAX_VALUE + "\n").length();
    private static final String COMMIT_FORMAT = "BaruSikoZako zstd development " + Manifest.FORMAT;
    private static final String CHUNK_COMMIT = "BaruSikoZako zstd development " + Manifest.CHUNK_FORMAT;
    private static final long DELTA_FORMAT = 3;
    private static final String DELTA_COMMIT = "BaruSikoZako zstd development 3";
    private static final String DEDUP_COMMIT = "BaruSikoZako zstd development " + Manifest.DEDUP_FORMAT;
    private static final String ZERO_DIGEST = "0".repeat(64);
    private static final String PENDING_PREFIX = ".pending-";
    private static final String DELETED_PREFIX = ".deleted-";
    private static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Pattern PENDING_NAME = Pattern.compile("\\.pending-" + UUID_PATTERN +
        "-(" + UUID_PATTERN + "|[0-9]{1,20})");
    private final Path root;
    private final Path snapshots;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final DirectoryPersistence directoryPersistence;
    private final Compression compression;
    private final ZstdMode.ModeSpec mode;
    private final UUID baseline;
    private final ZstdMode.PolicySet policies;
    private final boolean legacyFixedChunks;
    private boolean busy;
    private boolean closed;

    private ZstdRepository(Path root, FileChannel lockChannel, FileLock lock, DirectoryPersistence directoryPersistence,
                           Compression compression, ZstdMode.ModeSpec mode, UUID baseline,
                           ZstdMode.PolicySet policies, boolean legacyFixedChunks)
        throws IOException {
        this.root = root;
        this.lockChannel = lockChannel;
        this.lock = lock;
        this.directoryPersistence = directoryPersistence;
        this.compression = compression;
        this.mode = mode;
        this.baseline = baseline;
        this.policies = policies;
        this.legacyFixedChunks = legacyFixedChunks;
        snapshots = root.resolve("snapshots");
        Files.createDirectories(snapshots);
        ordinaryDirectory(snapshots);
        recoverPending();
    }

    /** 存储库是本地的，其包含的目录由调用者管理 */
    public static ZstdRepository open(Path location) throws IOException {
        return open(location, directory -> {});
    }

    public static ZstdRepository open(Path location, DirectoryPersistence directoryPersistence) throws IOException {
        return open(location, directoryPersistence, new Compression(3, 1));
    }

    public static ZstdRepository open(Path location, DirectoryPersistence directoryPersistence, Compression compression)
        throws IOException {
        return open(location, directoryPersistence, compression, WriteMode.FULL);
    }

    public static ZstdRepository open(Path location, DirectoryPersistence directoryPersistence, Compression compression,
                                      WriteMode writeMode) throws IOException {
        return open(location, directoryPersistence, compression, writeMode, null);
    }

    public static ZstdRepository open(Path location, DirectoryPersistence directoryPersistence, Compression compression,
                                      WriteMode writeMode, UUID baseline) throws IOException {
        return open(location, directoryPersistence, compression, writeMode, baseline, Rollover.DEFAULT);
    }

    public static ZstdRepository open(Path location, DirectoryPersistence directoryPersistence, Compression compression,
                                      WriteMode writeMode, UUID baseline, Rollover rollover) throws IOException {
        java.util.Objects.requireNonNull(rollover);
        java.util.Objects.requireNonNull(writeMode);
        if ((writeMode == WriteMode.DIFFERENTIAL) != (baseline != null))
            throw new IllegalArgumentException("a full baseline UUID is required only for differential mode");
        var policies = new ZstdMode.PolicySet(
            ZstdMode.FullPolicy.DEFAULT,
            new ZstdMode.IncrementalPolicy(0, rollover.maxIncrementals(), rollover.fullThresholdPercent(), rollover.fullIntervalSeconds()),
            new ZstdMode.DifferentialPolicy(0, 8, 80, 0, baseline),
            ZstdMode.DedupPolicy.DEFAULT_FIXED,
            ZstdMode.DedupPolicy.DEFAULT_CDC);
        return openInternal(location, directoryPersistence, compression,
            ZstdMode.ModeSpec.fromLegacyWriteMode(writeMode), baseline, policies,
            writeMode == WriteMode.EXPERIMENTAL_FIXED_CHUNKS);
    }

    public static ZstdRepository open(Path location, DirectoryPersistence directoryPersistence, Compression compression,
                                      ZstdMode.ModeSpec mode, UUID baseline, ZstdMode.PolicySet policies) throws IOException {
        java.util.Objects.requireNonNull(mode);
        java.util.Objects.requireNonNull(policies);
        if (!mode.isDifferential() && baseline != null)
            throw new IllegalArgumentException("a baseline UUID is only allowed for differential modes");
        return openInternal(location, directoryPersistence, compression, mode, baseline, policies, false);
    }

    private static ZstdRepository openInternal(Path location, DirectoryPersistence directoryPersistence,
                                               Compression compression, ZstdMode.ModeSpec mode, UUID baseline,
                                               ZstdMode.PolicySet policies, boolean legacyFixedChunks) throws IOException {
        var root = location.toRealPath();
        var channel = FileChannel.open(root.resolve(".lock"), StandardOpenOption.CREATE,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            var lock = channel.tryLock();
            if (lock == null) throw new IOException("repository is already locked");
            return new ZstdRepository(root, channel, lock, java.util.Objects.requireNonNull(directoryPersistence),
                java.util.Objects.requireNonNull(compression), mode, baseline, policies, legacyFixedChunks);
        } catch (OverlappingFileLockException e) {
            var failure = new IOException("repository is already locked", e);
            closeAfterFailure(channel, failure);
            throw failure;
        } catch (IOException | RuntimeException | LinkageError e) {
            closeAfterFailure(channel, e);
            throw e;
        }
    }

    /** 选择新快照的提交布局；所有已识别的布局仍然可读 */
    public enum WriteMode { FULL, EXPERIMENTAL_FIXED_CHUNKS, INCREMENTAL, DIFFERENTIAL }

    public record Rollover(int maxIncrementals, int fullThresholdPercent, long fullIntervalSeconds) {
        static final Rollover DEFAULT = new Rollover(ZstdOverlay.DEFAULT_DEPTH, 0, 0);

        public Rollover {
            if (maxIncrementals < 0 || maxIncrementals > ZstdOverlay.MAX_DEPTH ||
                fullThresholdPercent < 0 || fullThresholdPercent > 100 || fullIntervalSeconds < 0)
                throw new IllegalArgumentException("Invalid incremental rollover configuration");
        }
    }


    public record Compression(int level, int threads) {
        public Compression {
            if (level < 1 || level > 9 || threads < 1 || threads > 4)
                throw new IllegalArgumentException("invalid Zstd compression settings");
        }
    }

    @FunctionalInterface
    public interface DirectoryPersistence {
        void force(Path directory) throws IOException;
    }

    public static final class PublicationUncertain extends CommitUncertain {
        private PublicationUncertain(IOException failure) {
            super("Snapshot is visible but publication persistence could not be confirmed", failure);
        }
    }

    public static final class DeletionUncertain extends CommitUncertain {
        private DeletionUncertain(IOException failure) {
            super("Snapshot was moved out of the live catalog but removal persistence could not be confirmed", failure);
        }
    }

    @Override
    public Writer prepare(Snapshot snapshot, UUID operationId) throws IOException {
        return prepare(snapshot, operationId, new Preparation(256L << 30, 320L << 30, 100_000, () -> {}));
    }

    @Override
    public Writer prepare(Snapshot snapshot, UUID operationId, Preparation limits) throws IOException {
        acquire();
        Path staged = null;
        OutputStream archive = null;
        TarArchiveOutputStream tar = null;
        OutputStream manifest = null;
        try {
            migrateSnapshotDirectories(limits.checkpoint());
            boolean delta = mode.isDelta();
            Snapshot base = null;
            List<Point> chain = List.of();
            if (delta) {
                base = selectBase(snapshot, limits.checkpoint());
                chain = base == null ? List.of() : checkedChain(base.id(), limits.checkpoint());
                if (mode.isIncremental()) {
                    var reason = rolloverReason(chain, snapshot, limits.checkpoint());
                    if (reason != null) {
                        System.getLogger(ZstdRepository.class.getName()).log(System.Logger.Level.INFO,
                            "Incremental backup {0} is writing an independent full checkpoint ({1})", snapshot.id(), reason);
                        base = null;
                    }
                } else if (mode.isDifferential() && baseline == null) {
                    var reason = differentialRolloverReason(chain, snapshot, limits.checkpoint());
                    if (reason != null) {
                        System.getLogger(ZstdRepository.class.getName()).log(System.Logger.Level.INFO,
                            "Differential backup {0} is writing an independent full checkpoint ({1})", snapshot.id(), reason);
                        base = null;
                    }
                }
            }
            Commit baseRecord = null;
            java.util.Map<List<String>, Item> baseCatalog = null;
            var stored = new LimitedInputStream.Budget(limits.archiveBytes());
            var expanded = new LimitedInputStream.Budget(limits.archiveBytes());
            ZstdMode.DedupPolicy dedupPolicy = mode.isDedup() ? policies.dedup(mode.dedup()) : null;
            boolean needBaseCatalog = base != null && (dedupPolicy == null || !dedupPolicy.independentManifest());
            if (base != null) {
                baseRecord = chain.get(0).commit();
                if (needBaseCatalog) {
                    try (var reader = openReader(chain, 0, new ZstdOverlay.MemoryBudget(),
                        limits.checkpoint(), stored, expanded)) {
                        baseCatalog = ZstdOverlay.verifiedCatalog(reader, limits);
                    }
                }
            }
            var destination = snapshots.resolve(directoryName(snapshot));
            if (!Files.notExists(destination, LinkOption.NOFOLLOW_LINKS) ||
                findSnapshotDirectory(snapshot.id(), limits.checkpoint()) != null ||
                !Files.notExists(root.resolve(DELETED_PREFIX + snapshot.id()), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("snapshot identity is already used or pending removal");
            staged = Files.createTempDirectory(root, PENDING_PREFIX + operationId + "-");
            if (legacyFixedChunks) {
                var stage = staged;
                return ZstdChunks.writer(root, stage, snapshot, compression.level(), directoryPersistence,
                    (catalog, index, newBlockBytes, gate) -> {
                        publish(stage, destination, snapshot.id(), operationId, CHUNK_COMMIT, catalog, index, gate);
                        recordDedupAddedBytes(destination, snapshot.id(), newBlockBytes);
                    }, () -> discard(stage), this::release);
            }
            if (dedupPolicy != null) {
                var stage = staged;
                Snapshot.Layout actualLayout = (base == null && mode.isDelta())
                    ? mode.rolledOverLayout() : mode.layout();
                if (base == null || dedupPolicy.independentManifest()) {
                    DeltaLink link = base == null ? null : new DeltaLink(base.id(), baseRecord.identity(),
                        ZERO_DIGEST, ZERO_DIGEST, mode.isDifferential(), true);
                    return ZstdChunks.writerV4(root, stage, snapshot, compression.level(), dedupPolicy, actualLayout,
                        directoryPersistence, (catalog, index, newBlockBytes, gate) ->
                            publishDedup(stage, destination, snapshot.id(), operationId, catalog, index, link,
                                newBlockBytes, dedupPolicy, limits.checkpoint(), gate),
                        () -> discard(stage), this::rollbackLiveBlocks, this::release);
                }
                UUID baseId = base.id();
                String baseHash = baseRecord.identity();
                var linkHolder = new DeltaLink[1];
                var chunkWriter = ZstdChunks.writerV4(root, stage, snapshot, compression.level(), dedupPolicy, actualLayout,
                    directoryPersistence, (catalog, index, newBlockBytes, gate) ->
                        publishDedup(stage, destination, snapshot.id(), operationId, catalog, index, linkHolder[0],
                            newBlockBytes, dedupPolicy, limits.checkpoint(), gate),
                    () -> discard(stage), this::rollbackLiveBlocks, this::release);
                return new ZstdOverlay.Writer(stage, chunkWriter, baseCatalog, limits.checkpoint(),
                    (inherited, removed, gate) -> {
                        linkHolder[0] = new DeltaLink(baseId, baseHash, inherited, removed, mode.isDifferential(), false);
                        chunkWriter.commit(gate);
                    });
            }
            var archiveHash = sha256();
            var manifestHash = sha256();
            archive = new DigestOutputStream(new BufferedOutputStream(newFile(staged.resolve(ARCHIVE))), archiveHash);
            archive = ZstdStreams.compress(archive, compression.level(), compression.threads());
            if (base != null) archive = new BoundedOutput(archive, expanded);
            tar = new TarArchiveOutputStream(archive, "UTF-8");
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
            tar.setAddPaxHeadersForNonAsciiNames(true);
            manifest = new DigestOutputStream(new BufferedOutputStream(newFile(staged.resolve(MANIFEST))), manifestHash);
            Manifest.header(manifest, snapshot);
            var writer = new TarWriter(staged, destination, snapshot.id(), operationId, tar, manifest, archiveHash, manifestHash);
            if (base == null) return writer;
            UUID baseId = base.id();
            String baseHash = baseRecord.identity();
            return new ZstdOverlay.Writer(staged, writer, baseCatalog, limits.checkpoint(), (inherited, removed, gate) -> {
                writer.maximumStored = stored.remaining();
                writer.link = new DeltaLink(baseId, baseHash, inherited, removed, mode.isDifferential(), false);
                writer.commit(gate);
            });
        } catch (IOException | RuntimeException | LinkageError e) {
            closeAfterFailure(manifest, e);
            closeAfterFailure(tar == null ? archive : tar, e);
            if (staged != null) {
                try {
                    discard(staged);
                } catch (IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            release();
            throw e;
        }
    }

    private static final class BoundedOutput extends java.io.FilterOutputStream {
        private final LimitedInputStream.Budget budget;

        BoundedOutput(OutputStream output, LimitedInputStream.Budget budget) {
            super(output);
            this.budget = budget;
        }

        @Override public void write(int value) throws IOException {
            budget.consume(1);
            out.write(value);
        }
        @Override public void write(byte[] data, int offset, int count) throws IOException {
            budget.consume(count);
            out.write(data, offset, count);
        }
    }

    private long effectiveFullIntervalSeconds(long traditionalSeconds) {
        long dedupSeconds = mode.isDedup() ? policies.dedup(mode.dedup()).fullIntervalSeconds() : 0;
        if (traditionalSeconds <= 0) return dedupSeconds;
        if (dedupSeconds <= 0) return traditionalSeconds;
        return Math.min(traditionalSeconds, dedupSeconds);
    }

    private String rolloverReason(List<Point> chain, Snapshot current, CommitGate checkpoint) throws IOException {
        if (chain.isEmpty()) return "no baseline";
        if (chain.size() > ZstdOverlay.MAX_DEPTH) return "maximum chain depth";
        var inc = policies.incremental();
        if (inc.maxIncrementals() > 0 && chain.size() > inc.maxIncrementals()) return "incremental count";
        var full = chain.get(chain.size() - 1);
        if (!mode.isDedup() && full.commit().format() != Manifest.FORMAT) return "baseline is not an independent tar.zst";
        if (mode.isDedup() && full.commit().link() != null) return "baseline is not an independent full backup";
        long intervalSeconds = effectiveFullIntervalSeconds(inc.fullIntervalSeconds());
        if (intervalSeconds > 0) {
            var previous = readMetadata(full.folder(), full.id(), full.commit(), 128L << 20, checkpoint);
            if (java.time.Duration.between(previous.createdAt(), current.createdAt()).getSeconds()
                >= intervalSeconds) return "full checkpoint interval";
        }
        if (inc.fullThresholdPercent() > 0 && chain.size() > 1) {
            var fullBytes = snapshotStoredBytes(full, checkpoint);
            if (fullBytes > 0) {
                // 乘法之前先除以避免溢出，四舍五入为整个字节
                var percent = inc.fullThresholdPercent();
                long remaining = (fullBytes / 100) * percent + ((fullBytes % 100) * percent + 99) / 100;
                for (int i = 0; i < chain.size() - 1; i++) {
                    checkpoint.enter();
                    var bytes = snapshotStoredBytes(chain.get(i), checkpoint);
                    if (bytes >= remaining) return "cumulative compressed incrementals";
                    remaining -= bytes;
                }
            }
        }
        return null;
    }

    private String differentialRolloverReason(List<Point> chain, Snapshot current, CommitGate checkpoint) throws IOException {
        if (chain.isEmpty()) return "no full baseline";
        var full = chain.get(0);
        if (full.commit().link() != null) return "baseline is not an independent full backup";
        if (!mode.isDedup() && full.commit().format() != Manifest.FORMAT) return "baseline is not an independent tar.zst";
        var diff = policies.differential();
        long intervalSeconds = effectiveFullIntervalSeconds(diff.fullIntervalSeconds());
        if (intervalSeconds > 0) {
            var previous = readMetadata(full.folder(), full.id(), full.commit(), 128L << 20, checkpoint);
            if (java.time.Duration.between(previous.createdAt(), current.createdAt()).getSeconds()
                >= intervalSeconds) return "full checkpoint interval";
        }
        int diffCount = 0;
        Point latestDiff = null;
        Snapshot latestDiffMeta = null;
        try (var folders = Files.newDirectoryStream(snapshots)) {
            for (var path : folders) {
                checkpoint.enter();
                UUID id = snapshotDirectoryId(path);
                var folder = ordinaryDirectory(path);
                var record = readCommit(folder, id);
                if (record.link() != null && record.link().differential() && record.link().baseline().equals(full.id())) {
                    diffCount++;
                    var meta = readMetadata(folder, id, record, 128L << 20, checkpoint);
                    if (latestDiffMeta == null || meta.createdAt().isAfter(latestDiffMeta.createdAt()) ||
                        meta.createdAt().equals(latestDiffMeta.createdAt()) && meta.id().compareTo(latestDiffMeta.id()) > 0) {
                        latestDiffMeta = meta;
                        latestDiff = new Point(id, folder, record);
                    }
                }
            }
        } catch (java.nio.file.DirectoryIteratorException failure) {
            throw failure.getCause();
        }
        if (diff.maxDifferentials() > 0 && diffCount >= diff.maxDifferentials()) return "differential count";
        if (diff.fullThresholdPercent() > 0 && latestDiff != null) {
            long fullBytes = snapshotStoredBytes(full, checkpoint);
            if (fullBytes > 0) {
                int percent = diff.fullThresholdPercent();
                long threshold = (fullBytes / 100) * percent + ((fullBytes % 100) * percent + 99) / 100;
                if (snapshotStoredBytes(latestDiff, checkpoint) >= threshold) return "differential size threshold";
            }
        }
        return null;
    }

    private void checkStorageLimit(ZstdMode.DedupPolicy policy, Path staged, UUID stagedId,
                                   String stagedManifestHash, String stagedIndexHash,
                                   CommitGate checkpoint) throws IOException {
        long limit = policy.storageLimitBytes();
        if (limit <= 0) return;
        long total = totalRepositoryBytes(staged, checkpoint);
        if (total <= limit) return;
        if (policy.cleanUnreferenced()) {
            sweepUnreferencedInternal(1_000_000, 128L << 20, policies.fixedChunks().cleanUnreferenced(),
                policies.cdc().cleanUnreferenced(), staged, stagedId, stagedManifestHash, stagedIndexHash, checkpoint);
            total = totalRepositoryBytes(staged, checkpoint);
        }
        if (total > limit) throw new IOException("Repository storage limit exceeded (" + total + " > " + limit + ")");
    }

    private long totalRepositoryBytes(Path staged, CommitGate checkpoint) throws IOException {
        long total = ZstdChunks.directoryBytes(snapshots, checkpoint);
        total = Math.addExact(total, ZstdChunks.directoryBytes(root.resolve(ZstdChunks.OBJECTS), checkpoint));
        total = Math.addExact(total, ZstdChunks.directoryBytes(root.resolve(ZstdChunks.OBJECTS_V4), checkpoint));
        if (staged != null)
            total = Math.addExact(total, ZstdChunks.directoryBytes(staged, checkpoint, staged.resolve(ZstdChunks.ROLLBACK_LOG)));
        return total;
    }

    private static long snapshotStoredBytes(Point point, CommitGate checkpoint) throws IOException {
        if (point.commit().format() == Manifest.FORMAT || point.commit().format() == DELTA_FORMAT)
            return archiveSize(point);
        var statsBytes = readArchiveBytesFromStats(point.folder());
        if (statsBytes.isPresent()) return statsBytes.getAsLong();
        return ZstdChunks.directoryBytes(point.folder(), checkpoint);
    }

    private static long archiveSize(Point point) throws IOException {
        var attributes = Files.readAttributes(point.folder().resolve(ARCHIVE),
            java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) throw new IOException("Snapshot payload is not a regular file");
        return attributes.size();
    }

    private Snapshot selectBase(Snapshot current, CommitGate checkpoint) throws IOException {
        if (mode.isDifferential()) {
            if (baseline != null) {
                var folder = snapshotDirectory(baseline, checkpoint);
                var record = readCommit(folder, baseline);
                if (record.link() != null) throw new IOException("differential baseline must be a full backup");
                if (!mode.isDedup() && record.format() != Manifest.FORMAT)
                    throw new IOException("differential baseline must be a full tar.zst");
                var base = readMetadata(folder, baseline, record, 128L << 20, checkpoint);
                if (!base.source().equals(current.source())) throw new IOException("baseline belongs to a different source");
                return base;
            }
            return selectLatest(current, true, checkpoint);
        }
        return selectLatest(current, false, checkpoint);
    }

    private Snapshot selectLatest(Snapshot current, boolean fullOnly, CommitGate checkpoint) throws IOException {
        Snapshot latest = null;
        try (var folders = Files.newDirectoryStream(snapshots)) {
            for (var path : folders) {
                checkpoint.enter();
                UUID id = snapshotDirectoryId(path);
                var folder = ordinaryDirectory(path);
                var record = readCommit(folder, id);
                if (fullOnly && record.link() != null) continue;
                if (fullOnly && !mode.isDedup() && record.format() != Manifest.FORMAT) continue;
                var candidate = readMetadata(folder, id, record, 128L << 20, checkpoint);
                if (!candidate.source().equals(current.source())) continue;
                if (latest == null || candidate.createdAt().isAfter(latest.createdAt()) ||
                    candidate.createdAt().equals(latest.createdAt()) && candidate.id().compareTo(latest.id()) > 0)
                    latest = candidate;
            }
        } catch (java.nio.file.DirectoryIteratorException failure) {
            throw failure.getCause();
        }
        return latest;
    }

    private static long manifestFormat(long commitFormat) {
        return commitFormat == DELTA_FORMAT ? Manifest.FORMAT : commitFormat;
    }

    private static Snapshot readMetadata(Path folder, UUID id, Commit record, long budget, CommitGate checkpoint)
        throws IOException {
        return readParsedMetadata(folder, id, record, budget, checkpoint).snapshot();
    }

    private static Manifest.ParsedHeader readParsedMetadata(Path folder, UUID id, Commit record, long budget,
                                                            CommitGate checkpoint) throws IOException {
        try (var manifest = new DigestInputStream(new LimitedInputStream(
            new BufferedInputStream(openFile(folder.resolve(MANIFEST))), budget), sha256())) {
            var parsed = Manifest.readParsedHeader(manifest, id, manifestFormat(record.format()));
            byte[] buffer = new byte[64 * 1024];
            while (manifest.read(buffer) != -1) checkpoint.enter();
            if (!record.manifestHash().equals(hex(manifest.getMessageDigest())))
                throw new IOException("snapshot manifest differs from its commit");
            String name = folder.getFileName().toString();
            if (!canonicalId(name) && !name.equals(directoryName(parsed.snapshot())))
                throw new IOException("snapshot directory time differs from its manifest");
            return parsed;
        }
    }

    /** 编写一个单独识别、验证的完整点，而不改变原始点或其后代 */
    public void rebuild(UUID source, Snapshot independent, UUID operation, Preparation limits, CommitGate gate)
        throws IOException {
        if (!mode.equals(ZstdMode.ModeSpec.FULL)) throw new IOException("rebuild requires a full writer");
        var chain = checkedChain(source, limits.checkpoint());
        var first = chain.get(0);
        var origin = readMetadata(first.folder(), first.id(), first.commit(), 128L << 20, limits.checkpoint());
        if (!origin.source().equals(independent.source())) throw new IOException("rebuild source differs from snapshot source");
        if (origin.consistency() != independent.consistency())
            independent = new Snapshot(independent.id(), independent.createdAt(), independent.source(),
                origin.consistency(), independent.trigger());
        try (var writer = prepare(independent, operation, limits)) {
            try (var reader = openReader(chain, 0, limits.archiveBytes(), new ZstdOverlay.MemoryBudget(), limits.checkpoint())) {
                ZstdOverlay.copyVerified(reader, limits, writer);
            }
            limits.checkpoint().enter();
            writer.commit(gate);
        }
    }

    @Override
    public Reader read(UUID snapshotId, long archiveByteBudget) throws IOException {
        return read(snapshotId, archiveByteBudget, () -> {});
    }

    @Override
    public Reader read(UUID snapshotId, long archiveByteBudget, CommitGate checkpoint) throws IOException {
        acquire();
        try {
            var chain = checkedChain(snapshotId, checkpoint);
            var reader = openReader(chain, 0, archiveByteBudget, new ZstdOverlay.MemoryBudget(), checkpoint);
            return new Reader() {
                private boolean closed;
                @Override public Item next() throws IOException { return reader.next(); }
                @Override public InputStream openContent() throws IOException { return reader.openContent(); }
                @Override public void close() throws IOException {
                    if (closed) return;
                    closed = true;
                    try (reader) {
                        // 在修改存储库之前，所有相关流必须关闭
                    } finally {
                        release();
                    }
                }
            };
        } catch (IOException | RuntimeException | LinkageError failure) {
            release();
            throw failure;
        }
    }

    private List<Point> checkedChain(UUID id, CommitGate checkpoint) throws IOException {
        var chain = new ArrayList<Point>();
        var seen = new java.util.HashSet<UUID>();
        String pinned = null;
        String source = null;
        boolean fullRequired = false;
        while (true) {
            checkpoint.enter();
            if (chain.size() > ZstdOverlay.MAX_DEPTH || !seen.add(id)) throw new IOException("invalid delta depth or cycle");
            var folder = snapshotDirectory(id, checkpoint);
            var record = readCommit(folder, id);
            if (pinned != null && !pinned.equals(record.identity())) throw new IOException("baseline commit identity differs");
            if (fullRequired && record.link() != null) throw new IOException("differential baseline is not full");
            if (record.link() != null || source != null) {
                try (var manifest = new BufferedInputStream(openFile(folder.resolve(MANIFEST)))) {
                    var header = Manifest.readHeader(manifest, id, manifestFormat(record.format()));
                    if (source != null && !source.equals(header.source())) throw new IOException("baseline source differs");
                    source = header.source();
                }
            }
            chain.add(new Point(id, folder, record));
            if (record.link() == null) return chain;
            var link = record.link();
            id = link.baseline();
            pinned = link.identity();
            fullRequired = link.differential();
        }
    }

    private record Point(UUID id, Path folder, Commit commit) {}

    private Reader openReader(List<Point> chain, int offset, long budget, ZstdOverlay.MemoryBudget memory,
                              CommitGate checkpoint) throws IOException {
        return openReader(chain, offset, memory, checkpoint,
            new LimitedInputStream.Budget(budget), new LimitedInputStream.Budget(budget));
    }

    private Reader openReader(List<Point> chain, int offset, ZstdOverlay.MemoryBudget memory,
                              CommitGate checkpoint, LimitedInputStream.Budget stored, LimitedInputStream.Budget expanded)
        throws IOException {
        var point = chain.get(offset);
        var folder = point.folder();
        var record = point.commit();
        if (record.format() == Manifest.CHUNK_FORMAT)
            return ZstdChunks.reader(root, folder, point.id(), stored, expanded, record.manifestHash(),
                record.archiveHash(), () -> {});
        if (record.format() == Manifest.DEDUP_FORMAT) {
            var payload = ZstdChunks.readerV4(root, folder, point.id(), stored, expanded, record.manifestHash(),
                record.archiveHash(), () -> {});
            if (record.link() == null || record.link().independent()) return payload;
            Reader parent = null;
            try {
                parent = openReader(chain, offset + 1, memory, checkpoint, stored, expanded);
                return ZstdOverlay.read(folder, record.link().inherited(), record.link().removed(), payload, parent, memory, checkpoint);
            } catch (IOException | RuntimeException | LinkageError failure) {
                closeAfterFailure(parent, failure);
                closeAfterFailure(payload, failure);
                throw failure;
            }
        }
        var payload = openTar(point, stored, expanded);
        if (record.link() == null) return payload;
        Reader parent = null;
        try {
            parent = openReader(chain, offset + 1, memory, checkpoint, stored, expanded);
            return ZstdOverlay.read(folder, record.link().inherited(), record.link().removed(), payload, parent, memory, checkpoint);
        } catch (IOException | RuntimeException | LinkageError failure) {
            closeAfterFailure(parent, failure);
            closeAfterFailure(payload, failure);
            throw failure;
        }
    }

    private Reader openTar(Point point, LimitedInputStream.Budget stored, LimitedInputStream.Budget expanded) throws IOException {
        DigestInputStream manifest = null;
        DigestInputStream archive = null;
        InputStream inflated = null;
        try {
            var folder = point.folder();
            manifest = new DigestInputStream(new BufferedInputStream(openFile(folder.resolve(MANIFEST))), sha256());
            Manifest.readHeader(manifest, point.id());
            if (Files.size(folder.resolve(ARCHIVE)) > stored.remaining()) throw new IOException("archive exceeds budget");
            archive = new DigestInputStream(new LimitedInputStream(
                new BufferedInputStream(openFile(folder.resolve(ARCHIVE))), stored), sha256());
            inflated = new LimitedInputStream(ZstdStreams.decompress(archive), expanded);
            var tar = new GuardedTarInputStream(inflated);
            return new TarReader(point.commit(), manifest, archive, inflated, tar);
        } catch (IOException | RuntimeException | LinkageError e) {
            closeAfterFailure(inflated == null ? archive : inflated, e);
            closeAfterFailure(manifest, e);
            throw e;
        }
    }

    @Override
    public synchronized java.util.OptionalLong archiveBytes(UUID id) throws IOException {
        if (closed) throw new IOException("repository is closed");
        var folder = snapshotDirectory(id, () -> {});
        var commit = readCommit(folder, id);
        if (commit.format() == Manifest.FORMAT || commit.format() == DELTA_FORMAT)
            return java.util.OptionalLong.of(archiveSize(new Point(id, folder, commit)));
        return readArchiveBytesFromStats(folder);
    }

    public synchronized boolean isCommitted(UUID snapshotId, UUID operationId) throws IOException {
        if (closed) throw new IOException("repository is closed");
        var folder = findSnapshotDirectory(snapshotId, () -> {});
        if (folder == null) return false;
        ordinaryDirectory(folder);
        return readCommit(ordinaryDirectory(folder), snapshotId).operationId().equals(operationId);
    }

    @Override
    public Optional<Path> snapshotDirectory(UUID id, long metadataBudget) throws IOException {
        return querySnapshot(id, metadataBudget, (folder, metadata) -> folder);
    }

    @Override
    public Optional<Instant> snapshotCreatedAt(UUID id, long metadataBudget) throws IOException {
        return querySnapshot(id, metadataBudget, (folder, metadata) -> metadata.createdAt());
    }

    private <T> Optional<T> querySnapshot(UUID id, long metadataBudget,
            java.util.function.BiFunction<Path, Snapshot, T> result) throws IOException {
        acquire();
        try {
            var folder = findSnapshotDirectory(id, () -> {});
            if (folder == null) return Optional.empty();
            ordinaryDirectory(folder);
            var metadata = readMetadata(folder, id, readCommit(folder, id), metadataBudget, () -> {});
            return Optional.of(result.apply(folder, metadata));
        } finally {
            release();
        }
    }

    /** 按规范 ID 列出已提交记录的有界页面，而不将存储库索引加载到内存中 */
    public SnapshotPage snapshots(Optional<UUID> after, int limit, long manifestBytes) throws IOException {
        if (limit < 1 || limit > 256 || manifestBytes < 1) throw new IllegalArgumentException("invalid query budget");
        acquire();
        try {
            var selected = new TreeMap<String, Path>();
            var lower = after.map(UUID::toString).orElse("");
            try (var entries = Files.newDirectoryStream(snapshots)) {
                for (var folder : entries) {
                    String id = snapshotDirectoryId(folder).toString();
                    if (id.compareTo(lower) <= 0) continue;
                    if (selected.put(id, folder) != null) throw new IOException("duplicate snapshot UUID " + id);
                    if (selected.size() > limit + 1) selected.pollLastEntry();
                }
            } catch (java.nio.file.DirectoryIteratorException failure) {
                throw failure.getCause();
            }
            boolean more = selected.size() > limit;
            if (more) selected.pollLastEntry();
            var page = new ArrayList<Snapshot>(selected.size());
            for (var entry : selected.entrySet()) {
                UUID id = UUID.fromString(entry.getKey());
                Path folder = ordinaryDirectory(entry.getValue());
                var record = readCommit(folder, id);
                var parsed = readParsedMetadata(folder, id, record, manifestBytes, () -> {});
                var metadata = parsed.snapshot();
                Snapshot.Layout layout;
                if (record.format() == Manifest.DEDUP_FORMAT && parsed.dedup() != null) {
                    layout = parsed.dedup().layout();
                } else if (record.format() == Manifest.CHUNK_FORMAT) {
                    layout = Snapshot.Layout.FIXED_CHUNKS;
                } else {
                    layout = record.link() == null ? Snapshot.Layout.FULL :
                        record.link().differential() ? Snapshot.Layout.DIFFERENTIAL : Snapshot.Layout.INCREMENTAL;
                }
                var archiveBytes = record.format() == Manifest.FORMAT || record.format() == DELTA_FORMAT
                    ? java.util.OptionalLong.of(archiveSize(new Point(id, folder, record)))
                    : readArchiveBytesFromStats(folder);
                page.add(new Snapshot(metadata.id(), metadata.createdAt(), metadata.source(), metadata.consistency(),
                    metadata.trigger(), readStats(folder, layout, archiveBytes)));
            }
            return new SnapshotPage(page, more ? Optional.of(page.get(page.size() - 1).id()) : Optional.empty());
        } finally {
            release();
        }
    }

    /**
     * 在已发布的快照旁记录展示用的耗时与逻辑体积。
     *
     * <p>统计文件是可选的展示数据，不参与提交校验；写入失败不影响快照本身的可用性。
     */
    @Override
    public void recordStats(UUID id, java.time.Duration elapsed, long logicalBytes) throws IOException {
        if (elapsed.isNegative() || logicalBytes < 0) throw new IllegalArgumentException("invalid snapshot statistics");
        acquire();
        try {
            var folder = snapshotDirectory(id, () -> {});
            var record = readCommit(folder, id);
            var existingArchive = readArchiveBytesFromStats(folder);
            var timing = "elapsedMillis=" + elapsed.toMillis() + "\nlogicalBytes=" + logicalBytes + "\n";
            if (record.format() == Manifest.DEDUP_FORMAT) {
                var content = dedupStats(existingArchive, timing);
                var stats = folder.resolve(STATS);
                long before = Files.isRegularFile(stats, LinkOption.NOFOLLOW_LINKS) ? Files.size(stats) : 0;
                if (content.length() > before) {
                    // A snapshot created before reserved stats may need extra bytes.
                    try (var manifest = new BufferedInputStream(openFile(folder.resolve(MANIFEST)))) {
                        var kind = Manifest.readParsedHeader(manifest, id, Manifest.DEDUP_FORMAT).dedup().kind();
                        long limit = policies.dedup(kind).storageLimitBytes();
                        if (limit > 0 && Math.addExact(totalRepositoryBytes(null, () -> {}), content.length() - before) > limit)
                            throw new IOException("Repository storage limit would be exceeded by snapshot statistics");
                    }
                }
                writeStatsFile(folder, id, content);
            } else {
                writeStatsFile(folder, id, STATS_HEADER + timing + archiveStatsLine(existingArchive));
            }
        } finally {
            release();
        }
    }

    private static String archiveStatsLine(java.util.OptionalLong bytes) {
        return bytes.isPresent() ? "archiveBytes=" + bytes.getAsLong() + "\n" : "";
    }

    private static String dedupStats(java.util.OptionalLong bytes, String timing) {
        // The blank padding reserves space for a later stats update without another budget increase.
        return STATS_HEADER + archiveStatsLine(bytes) + timing + " ".repeat(DEDUP_STATS_RESERVE - timing.length());
    }

    private static long dedupArchiveBytes(Path folder, long newBlockBytes) throws IOException {
        long bytes = newBlockBytes;
        for (String file : new String[] { COMMIT, MANIFEST, CHUNK_INDEX, ZstdOverlay.INHERITED, ZstdOverlay.REMOVED }) {
            Path path = folder.resolve(file);
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) bytes = Math.addExact(bytes, Files.size(path));
        }
        return bytes;
    }

    private void recordDedupAddedBytes(Path folder, UUID id, long newBlockBytes) {
        try {
            writeStatsFile(folder, id, STATS_HEADER + archiveStatsLine(java.util.OptionalLong.of(
                dedupArchiveBytes(folder, newBlockBytes))));
        } catch (IOException | RuntimeException failure) {
            System.getLogger(ZstdRepository.class.getName()).log(System.Logger.Level.WARNING,
                "Snapshot committed but dedup archive size statistics could not be recorded", failure);
        }
    }

    private void writeStatsFile(Path folder, UUID id, String content) throws IOException {
        var temporary = root.resolve(".stats-" + id + ".tmp");
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var bytes = java.nio.ByteBuffer.wrap(content.getBytes(StandardCharsets.US_ASCII));
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            Files.move(temporary, folder.resolve(STATS), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
            directoryPersistence.force(folder);
            directoryPersistence.force(root);
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static java.util.OptionalLong readArchiveBytesFromStats(Path folder) {
        try {
            var file = folder.resolve(STATS);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return java.util.OptionalLong.empty();
            for (var line : Files.readAllLines(file, StandardCharsets.US_ASCII)) {
                if (line.startsWith("archiveBytes=")) {
                    long bytes = Long.parseLong(line.substring("archiveBytes=".length()).strip());
                    if (bytes >= 0) return java.util.OptionalLong.of(bytes);
                }
            }
        } catch (IOException | NumberFormatException ignored) {
            // 统计文件不可读或损坏时保持未知
        }
        return java.util.OptionalLong.empty();
    }

    /** 损坏或缺失的统计只影响展示，不影响快照列表 */
    private static Optional<Snapshot.Stats> readStats(Path folder, Snapshot.Layout layout,
                                                      java.util.OptionalLong archiveBytes) {
        var logical = java.util.OptionalLong.empty();
        var elapsed = Optional.<java.time.Duration>empty();
        try {
            var file = folder.resolve(STATS);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                for (var line : Files.readAllLines(file, StandardCharsets.US_ASCII)) {
                    int separator = line.indexOf('=');
                    if (separator < 0) continue;
                    var key = line.substring(0, separator);
                    var value = line.substring(separator + 1).strip();
                    try {
                        if (key.equals("elapsedMillis")) {
                            long millis = Long.parseLong(value);
                            if (millis >= 0) elapsed = Optional.of(java.time.Duration.ofMillis(millis));
                        } else if (key.equals("logicalBytes")) {
                            long bytes = Long.parseLong(value);
                            if (bytes >= 0) logical = java.util.OptionalLong.of(bytes);
                        }
                    } catch (NumberFormatException ignored) {
                        // 单行损坏时继续读取其余统计
                    }
                }
            }
        } catch (IOException ignored) {
            // 统计文件不可读时保持未知
        }
        return Optional.of(new Snapshot.Stats(archiveBytes, logical, elapsed, layout));
    }



    /** 仅在确认没有已知点依赖快照后，才将快照移出目录 */
    public void deleteIndependentSnapshot(UUID id, CommitGate gate) throws IOException {
        deleteIndependentSnapshot(id, () -> {}, gate);
    }

    public void deleteIndependentSnapshot(UUID id, CommitGate checkpoint, CommitGate gate) throws IOException {
        acquire();
        try {
            // 包含未知格式的存储库不能被假定为无依赖性
            try (var folders = Files.newDirectoryStream(snapshots)) {
                for (var folder : folders) {
                    checkpoint.enter();
                    UUID folderId = snapshotDirectoryId(folder);
                    var record = readCommit(ordinaryDirectory(folder), folderId);
                    if (record.link() != null) {
                        checkedChain(folderId, checkpoint);
                        if (!record.link().independent())
                            ZstdOverlay.checkSidecars(folder, record.link().inherited(), record.link().removed(), checkpoint);
                        if (record.link().baseline().equals(id))
                            throw new io.github.zct_studio.barusikozako.backend.SnapshotInUseException(
                                "snapshot is a live backup baseline");
                    }
                }
            }
            var source = snapshotDirectory(id, checkpoint);
            checkArtifacts(source);
            var tombstone = root.resolve(DELETED_PREFIX + id);
            if (Files.exists(tombstone, LinkOption.NOFOLLOW_LINKS)) throw new IOException("snapshot removal is pending");
            directoryPersistence.force(root);
            gate.enter();
            Files.move(source, tombstone, StandardCopyOption.ATOMIC_MOVE);
            try {
                forceRemoval();
            } catch (IOException failure) {
                throw new DeletionUncertain(failure);
            }
            collectBlocksIfNoSnapshots(checkpoint);
            // 提交的删除现在独立于回收其文件。镜像的
            // 在维护期间，目录会在同一存储库锁下进行清理
        } finally {
            release();
        }
    }

    @Override
    public List<UUID> oldestFullBackups(int count, boolean retention, long metadataBudget) throws IOException {
        return oldestFullBackups(count, retention, metadataBudget, null);
    }

    @Override
    public List<UUID> oldestFullBackups(int count, boolean retention, long metadataBudget, String source) throws IOException {
        if (count < 0) throw new IllegalArgumentException("negative backup count");
        acquire();
        try {
            var full = new ArrayList<Snapshot>();
            try (var folders = Files.newDirectoryStream(snapshots)) {
                for (var folder : folders) {
                    UUID id = snapshotDirectoryId(folder);
                    var record = readCommit(ordinaryDirectory(folder), id);
                    if (record.link() == null) {
                        var snapshot = readMetadata(folder, id, record, metadataBudget, () -> {});
                        if (source == null || source.equals(snapshot.source())) full.add(snapshot);
                    }
                }
            }
            full.sort(java.util.Comparator.comparing(Snapshot::createdAt).thenComparing(Snapshot::id));
            int amount = retention ? Math.max(0, full.size() - count) : Math.min(count, full.size());
            return full.subList(0, amount).stream().map(Snapshot::id).toList();
        } finally {
            release();
        }
    }

    @Override
    public List<UUID> expiredFullBackups(Instant cutoff, boolean strict, long metadataBudget) throws IOException {
        java.util.Objects.requireNonNull(cutoff);
        acquire();
        try {
            var metadata = new java.util.HashMap<UUID, Snapshot>();
            var children = new java.util.HashMap<UUID, List<UUID>>();
            var roots = new ArrayList<Snapshot>();
            try (var folders = Files.newDirectoryStream(snapshots)) {
                for (var folder : folders) {
                    UUID id = snapshotDirectoryId(folder);
                    var record = readCommit(ordinaryDirectory(folder), id);
                    var snap = readMetadata(folder, id, record, metadataBudget, () -> {});
                    metadata.put(id, snap);
                    if (record.link() == null) {
                        roots.add(snap);
                    } else {
                        children.computeIfAbsent(record.link().baseline(), k -> new ArrayList<>()).add(id);
                    }
                }
            }
            // 至少保留每个来源最新的全量备份家族。
            roots.sort(java.util.Comparator.comparing(Snapshot::createdAt).thenComparing(Snapshot::id).reversed());
            var sources = new java.util.HashSet<String>();
            var expired = new ArrayList<Snapshot>();
            for (var rootSnap : roots) {
                if (sources.add(rootSnap.source()) || !rootSnap.createdAt().isBefore(cutoff)) continue;
                if (strict) {
                    expired.add(rootSnap);
                    continue;
                }
                boolean allExpired = true;
                var visited = new java.util.HashSet<UUID>();
                var queue = new ArrayList<UUID>();
                queue.add(rootSnap.id());
                visited.add(rootSnap.id());
                for (int i = 0; i < queue.size(); i++) {
                    var current = queue.get(i);
                    var snap = metadata.get(current);
                    if (snap == null || !snap.createdAt().isBefore(cutoff)) {
                        allExpired = false;
                        break;
                    }
                    for (var child : children.getOrDefault(current, List.of())) {
                        if (visited.add(child)) queue.add(child);
                    }
                }
                if (allExpired) expired.add(rootSnap);
            }
            expired.sort(java.util.Comparator.comparing(Snapshot::createdAt).thenComparing(Snapshot::id));
            return expired.stream().map(Snapshot::id).toList();
        } finally {
            release();
        }
    }

    @Override
    public List<UUID> previewSnapshotFamilies(List<UUID> roots, RemovalGuard guard) throws IOException {
        return previewSnapshotFamilies(roots, true, guard);
    }

    @Override
    public List<UUID> previewSnapshotFamilies(List<UUID> roots, boolean fullOnly, RemovalGuard guard) throws IOException {
        if (roots.isEmpty()) return List.of();
        acquire();
        try {
            return snapshotRemovalOrder(roots, fullOnly, guard, () -> {}).stream().map(Point::id).toList();
        } finally {
            release();
        }
    }

    private List<Point> snapshotRemovalOrder(List<UUID> roots, boolean fullOnly, RemovalGuard guard,
                                             CommitGate checkpoint) throws IOException {
        var all = new java.util.HashMap<UUID, Point>();
        var children = new java.util.HashMap<UUID, List<UUID>>();
        try (var folders = Files.newDirectoryStream(snapshots)) {
            for (var folder : folders) {
                checkpoint.enter();
                var id = snapshotDirectoryId(folder);
                var record = readCommit(ordinaryDirectory(folder), id);
                if (all.put(id, new Point(id, folder, record)) != null)
                    throw new IOException("Duplicate snapshot " + id);
                if (record.link() != null) {
                    checkedChain(id, checkpoint);
                    if (!record.link().independent())
                        ZstdOverlay.checkSidecars(folder, record.link().inherited(), record.link().removed(), checkpoint);
                    children.computeIfAbsent(record.link().baseline(), key -> new ArrayList<>()).add(id);
                }
            }
        }
        var removal = new java.util.LinkedHashSet<UUID>();
        var queue = new ArrayList<UUID>();
        for (var id : roots) {
            var point = all.get(id);
            if (point == null || (fullOnly && point.commit().link() != null))
                throw new IOException("Cleanup snapshot is missing or no longer a full backup: " + id);
            if (point.commit().link() != null && children.containsKey(id))
                throw new io.github.zct_studio.barusikozako.backend.SnapshotInUseException("snapshot is a live backup baseline");
            queue.add(id);
        }
        for (int i = 0; i < queue.size(); i++) {
            var id = queue.get(i);
            if (removal.add(id)) queue.addAll(children.getOrDefault(id, List.of()));
        }
        var visited = new java.util.HashSet<UUID>();
        var order = new ArrayList<UUID>(removal.size());
        for (var id : removal) {
            appendChildrenFirst(id, children, removal, visited, order);
        }
        var points = new ArrayList<Point>(order.size());
        for (var id : order) {
            checkpoint.enter();
            guard.check(id);
            checkArtifacts(all.get(id).folder());
            if (!Files.notExists(root.resolve(DELETED_PREFIX + id), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("snapshot removal is pending");
            points.add(all.get(id));
        }
        return points;
    }

    private static void appendChildrenFirst(UUID id, java.util.Map<UUID, List<UUID>> children,
                                            java.util.Set<UUID> scope, java.util.Set<UUID> visited,
                                            List<UUID> order) {
        if (!visited.add(id)) return;
        for (var child : children.getOrDefault(id, List.of())) {
            if (scope.contains(child)) appendChildrenFirst(child, children, scope, visited, order);
        }
        order.add(id);
    }

    @Override
    public int deleteSnapshotFamilies(List<UUID> roots, boolean fullOnly, RemovalGuard guard,
                                      CommitGate checkpoint, CommitGate gate) throws IOException {
        if (roots.isEmpty()) return 0;
        acquire();
        try {
            var order = snapshotRemovalOrder(roots, fullOnly, guard, checkpoint);
            directoryPersistence.force(root);
            gate.enter();
            int moved = 0;
            try {
                for (var point : order) {
                    Files.move(point.folder(), root.resolve(DELETED_PREFIX + point.id()), StandardCopyOption.ATOMIC_MOVE);
                    moved++;
                    forceRemoval();
                }
            } catch (IOException failure) {
                if (moved != 0) throw new DeletionUncertain(failure);
                throw failure;
            }
            try {
                recoverDeleted(checkpoint);
            } catch (IOException failure) {
                System.getLogger(ZstdRepository.class.getName()).log(System.Logger.Level.WARNING,
                    "Snapshot removals committed but file cleanup needs a retry", failure);
            }
            collectBlocksIfNoSnapshots(checkpoint);
            return order.size();
        } finally {
            release();
        }
    }

    private void collectBlocksIfNoSnapshots(CommitGate checkpoint) {
        try {
            try (var entries = Files.newDirectoryStream(snapshots)) {
                if (entries.iterator().hasNext()) return;
            }
            recoverDeleted(checkpoint);
            sweepBlocks(new ZstdChunks.LiveBlocks(1), policies.fixedChunks().cleanUnreferenced(),
                policies.cdc().cleanUnreferenced(), checkpoint);
        } catch (IOException failure) {
            System.getLogger(ZstdRepository.class.getName()).log(System.Logger.Level.WARNING,
                "All snapshots removed but dedup block cleanup needs a retry", failure);
        }
    }

    /** 在回收任何对象之前成功标记每个提交的块索引 */
    @Override
    public long collectUnreferencedBlocks(int maximumReferences, long maximumIndexBytes, CommitGate checkpoint)
        throws IOException {
        return collectUnreferencedBlocks(maximumReferences, maximumIndexBytes, false, checkpoint);
    }

    @Override
    public long collectUnreferencedBlocks(int maximumReferences, long maximumIndexBytes, boolean forceSweep,
                                          CommitGate checkpoint) throws IOException {
        return collectUnreferencedBlocksResult(maximumReferences, maximumIndexBytes, forceSweep, checkpoint).reclaimedBytes();
    }

    @Override
    public BlockCollection collectUnreferencedBlocksResult(int maximumReferences, long maximumIndexBytes, boolean forceSweep,
                                                            CommitGate checkpoint) throws IOException {
        if (maximumReferences < 1 || maximumReferences > 1_000_000 || maximumIndexBytes < 1)
            throw new IllegalArgumentException("invalid collection budget");
        acquire();
        try {
            boolean cleanFixed = forceSweep || policies.fixedChunks().cleanUnreferenced();
            boolean cleanCdc = forceSweep || policies.cdc().cleanUnreferenced();
            return sweepUnreferencedInternal(maximumReferences, maximumIndexBytes, cleanFixed, cleanCdc,
                null, null, null, null, checkpoint);
        } finally {
            release();
        }
    }

    private BlockCollection sweepUnreferencedInternal(int maximumReferences, long maximumIndexBytes,
                                           boolean cleanFixed, boolean cleanCdc,
                                           Path stagedV4, UUID stagedId, String stagedManifestHash,
                                           String stagedIndexHash, CommitGate checkpoint) throws IOException {
        forceRemoval();
        recoverDeleted(checkpoint);
        if (!cleanFixed && !cleanCdc) return new BlockCollection(BlockCollectionStatus.DISABLED, 0);
        var live = new ZstdChunks.LiveBlocks(maximumReferences);
        try {
            markLiveBlocks(maximumIndexBytes, stagedV4, stagedId, stagedManifestHash, stagedIndexHash, checkpoint, live);
        } catch (ZstdChunks.CollectionBudget exhausted) {
            System.getLogger(ZstdRepository.class.getName()).log(System.Logger.Level.WARNING,
                "Skipping Zstd block collection: {0}", exhausted.getMessage());
            return new BlockCollection(BlockCollectionStatus.SKIPPED_MARK_BUDGET, 0);
        }
        return BlockCollection.swept(sweepBlocks(live, cleanFixed, cleanCdc, checkpoint));
    }

    private long sweepBlocks(ZstdChunks.LiveBlocks live, boolean cleanFixed, boolean cleanCdc, CommitGate checkpoint)
        throws IOException {
        if (!cleanFixed && !cleanCdc) return 0;
        return ZstdChunks.sweep(root, live, cleanFixed, cleanCdc, policies.fixedChunks().blockRetentionSeconds(),
            policies.cdc().blockRetentionSeconds(), directoryPersistence, checkpoint);
    }

    private ZstdChunks.LiveBlocks rollbackLiveBlocks() throws IOException {
        // Only a complete, durable view of the committed references permits immediate unlink.
        forceRemoval();
        var live = new ZstdChunks.LiveBlocks(ROLLBACK_REFERENCE_LIMIT);
        markLiveBlocks(128L << 20, null, null, null, null, () -> {}, live);
        return live;
    }

    private void markLiveBlocks(long maximumIndexBytes, Path stagedV4, UUID stagedId, String stagedManifestHash,
                                String stagedIndexHash, CommitGate checkpoint, ZstdChunks.LiveBlocks live)
        throws IOException {
        try (var folders = Files.newDirectoryStream(snapshots)) {
            for (var folder : folders) {
                checkpoint.enter();
                UUID id = snapshotDirectoryId(folder);
                var record = readCommit(ordinaryDirectory(folder), id);
                if (record.link() != null) {
                    checkedChain(id, checkpoint);
                    if (!record.link().independent())
                        ZstdOverlay.checkSidecars(folder, record.link().inherited(), record.link().removed(), checkpoint);
                }
                if (record.format() == Manifest.CHUNK_FORMAT) {
                    ZstdChunks.mark(folder, id, record.manifestHash(), record.archiveHash(), maximumIndexBytes,
                        live, checkpoint);
                } else if (record.format() == Manifest.DEDUP_FORMAT) {
                    ZstdChunks.markV4(folder, id, record.manifestHash(), record.archiveHash(), maximumIndexBytes,
                        live, checkpoint);
                } else {
                    try (var input = ZstdChunks.collectionInput(folder.resolve(MANIFEST), maximumIndexBytes)) {
                        Manifest.readHeader(input, id);
                        byte[] buffer = new byte[64 * 1024];
                        while (input.read(buffer) != -1) checkpoint.enter();
                        if (!record.manifestHash().equals(hex(input.getMessageDigest())))
                            throw new IOException("legacy manifest differs from its commit");
                    }
                }
            }
        }
        // 将正在提交中的暂存快照也计入活跃引用，避免存储限额清扫误删刚写入的新块
        if (stagedV4 != null) {
            ZstdChunks.markV4(stagedV4, stagedId, stagedManifestHash, stagedIndexHash,
                maximumIndexBytes, live, checkpoint);
        }
    }

    private void forceRemoval() throws IOException {
        directoryPersistence.force(snapshots);
        directoryPersistence.force(root);
    }

    private void recoverDeleted(CommitGate checkpoint) throws IOException {
        try (var folders = Files.newDirectoryStream(root, folder -> {
            String name = folder.getFileName().toString();
            return name.startsWith(DELETED_PREFIX) && canonicalId(name.substring(DELETED_PREFIX.length()));
        })) {
            for (var folder : folders) {
                checkpoint.enter();
                var name = folder.getFileName().toString().substring(DELETED_PREFIX.length());
                if (findSnapshotDirectory(UUID.fromString(name), checkpoint) != null)
                    throw new IOException("ambiguous snapshot removal");
                checkArtifacts(ordinaryDirectory(folder));
                forceRemoval();
                discard(folder);
            }
        }
    }

    private static Path ordinaryDirectory(Path path) throws IOException {
        var info = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!info.isDirectory() || info.isOther()) throw new IOException("invalid repository directory");
        return path;
    }

    static String directoryName(Snapshot snapshot) {
        return snapshot.createdAt().toString().replace(':', '-') + "--" + snapshot.id();
    }

    private static UUID snapshotDirectoryId(Path folder) throws IOException {
        String name = folder.getFileName().toString();
        if (canonicalId(name)) return UUID.fromString(name);
        int separator = name.length() - 38;
        if (separator > 0 && name.startsWith("--", separator)) {
            String uuid = name.substring(separator + 2);
            if (canonicalId(uuid) && directoryTime(name.substring(0, separator)))
                return UUID.fromString(uuid);
        }
        throw new IOException("unexpected snapshot directory " + name);
    }

    private static boolean directoryTime(String text) {
        int start = text.indexOf('T');
        if (start < 0) return false;
        try {
            var time = Instant.parse(text.substring(0, start) + text.substring(start).replace('-', ':'));
            return time.toString().replace(':', '-').equals(text);
        } catch (DateTimeParseException ignored) {
            return false;
        }
    }

    private Path snapshotDirectory(UUID id, CommitGate checkpoint) throws IOException {
        var folder = findSnapshotDirectory(id, checkpoint);
        if (folder == null) throw new java.nio.file.NoSuchFileException(id.toString());
        return ordinaryDirectory(folder);
    }

    private Path findSnapshotDirectory(UUID id, CommitGate checkpoint) throws IOException {
        Path found = null;
        String suffix = id.toString();
        try (var folders = Files.newDirectoryStream(snapshots)) {
            for (var folder : folders) {
                checkpoint.enter();
                if (!folder.getFileName().toString().endsWith(suffix) || !id.equals(snapshotDirectoryId(folder))) continue;
                if (found != null) throw new IOException("duplicate snapshot UUID " + id);
                found = folder;
            }
        } catch (java.nio.file.DirectoryIteratorException failure) {
            throw failure.getCause();
        }
        return found;
    }

    /** 迁移只改目录名，提交、清单及增量依赖仍使用原来的 UUID */
    private void migrateSnapshotDirectories(CommitGate checkpoint) throws IOException {
        while (true) {
            var legacy = new ArrayList<Path>();
            try (var folders = Files.newDirectoryStream(snapshots)) {
                for (var path : folders) {
                    checkpoint.enter();
                    if (canonicalId(path.getFileName().toString())) legacy.add(path);
                    if (legacy.size() == 256) break;
                }
            } catch (java.nio.file.DirectoryIteratorException failure) {
                throw failure.getCause();
            }
            if (legacy.isEmpty()) return;
            for (var path : legacy) {
                checkpoint.enter();
                UUID id = snapshotDirectoryId(path);
                var folder = snapshotDirectory(id, checkpoint);
                var metadata = readMetadata(folder, id, readCommit(folder, id), 128L << 20, checkpoint);
                var destination = snapshots.resolve(directoryName(metadata));
                if (!Files.notExists(destination, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("snapshot migration destination already exists " + id);
                Files.move(folder, destination, StandardCopyOption.ATOMIC_MOVE);
                directoryPersistence.force(snapshots);
            }
        }
    }

    private static boolean canonicalId(String name) {
        if (name.length() != 36) return false;
        try {
            return UUID.fromString(name).toString().equals(name);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private synchronized void acquire() throws IOException {
        if (closed || busy) throw new IOException("repository is unavailable for this operation");
        busy = true;
    }

    private synchronized void release() {
        busy = false;
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        if (busy) throw new IOException("close repository readers and writers first");
        closed = true;
        try (lockChannel; lock) {
            // 必须在通道关闭之前释放操作系统锁
        }
    }

    private final class TarWriter implements Writer {
        private final Path staged;
        private final Path destination;
        private final UUID id;
        private final UUID operationId;
        private final TarArchiveOutputStream tar;
        private final OutputStream manifest;
        private final MessageDigest archiveHash;
        private final MessageDigest manifestHash;
        private final byte[] buffer = new byte[64 * 1024];
        private boolean sealed;
        private boolean closed;
        private boolean failedEntry;
        private DeltaLink link;
        private long maximumStored = Long.MAX_VALUE;

        TarWriter(Path staged, Path destination, UUID id, UUID operationId, TarArchiveOutputStream tar,
                  OutputStream manifest, MessageDigest archiveHash, MessageDigest manifestHash) {
            this.staged = staged;
            this.destination = destination;
            this.id = id;
            this.operationId = operationId;
            this.tar = tar;
            this.manifest = manifest;
            this.archiveHash = archiveHash;
            this.manifestHash = manifestHash;
        }

        @Override
        public void add(Entry entry, InputStream content) throws IOException {
            if (sealed || closed || failedEntry) throw new IOException("snapshot writer cannot accept another entry");
            failedEntry = true;
            var header = new TarArchiveEntry(tarName(entry), true);
            header.setSize(entry.size());
            header.setModTime(java.nio.file.attribute.FileTime.from(
                entry.modifiedAt() == null ? java.time.Instant.EPOCH : entry.modifiedAt()));
            tar.putArchiveEntry(header);
            var digest = content instanceof VerifiedContent ? null : sha256();
            long remaining = entry.size();
            if (!entry.directory()) {
                for (int count; (count = content.read(buffer)) != -1; ) {
                    if (count > remaining) throw new IOException("source file grew: " + entry.path());
                    tar.write(buffer, 0, count);
                    if (digest != null) digest.update(buffer, 0, count);
                    remaining -= count;
                }
            }
            if (remaining != 0) throw new IOException("source file shrank: " + entry.path());
            tar.closeArchiveEntry();
            Manifest.item(manifest, entry, content instanceof VerifiedContent verified
                ? verified.verifiedSha256() : hex(digest));
            failedEntry = false;
        }

        @Override
        public void commit() throws IOException {
            commit(() -> {});
        }

        @Override
        public void commit(CommitGate gate) throws IOException {
            if (sealed || closed || failedEntry) throw new IOException("snapshot writer cannot be committed");
            seal();
            if (Files.size(staged.resolve(ARCHIVE)) > maximumStored) throw new IOException("delta chain exceeds its stored byte budget");
            force(staged.resolve(ARCHIVE));
            force(staged.resolve(MANIFEST));
            publish(staged, destination, id, operationId, link == null ? COMMIT_FORMAT : DELTA_COMMIT,
                hex(manifestHash), hex(archiveHash), link, gate);
        }

        private void seal() throws IOException {
            if (sealed) return;
            sealed = true;
            try (manifest; tar) {
                // 在使用其摘要之前，存档必须完成并释放其压缩字节
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                try {
                    seal();
                } finally {
                    if (Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) discard(staged);
                }
            } finally {
                release();
            }
        }
    }

    private final class TarReader implements Reader {
        private final Commit record;
        private final DigestInputStream manifest;
        private final DigestInputStream archive;
        private final InputStream inflated;
        private final TarArchiveInputStream tar;
        private boolean fileSelected;
        private boolean contentOpen;
        private boolean ended;
        private boolean closed;

        TarReader(Commit record, DigestInputStream manifest, DigestInputStream archive, InputStream inflated,
                  TarArchiveInputStream tar) {
            this.record = record;
            this.manifest = manifest;
            this.archive = archive;
            this.inflated = inflated;
            this.tar = tar;
        }

        @Override
        public Item next() throws IOException {
            if (closed) throw new IOException("snapshot reader is closed");
            if (fileSelected || contentOpen) throw new IOException("close the current file before advancing");
            if (ended) return null;
            var item = Manifest.readItem(manifest);
            var header = tar.getNextEntry();
            fileSelected = false;
            if (item == null && header == null) {
                byte[] padding = new byte[8192];
                for (int count; (count = inflated.read(padding)) != -1; ) {
                    for (int i = 0; i < count; i++)
                        if (padding[i] != 0) throw new IOException("unexpected bytes following TAR archive");
                }
                archive.transferTo(OutputStream.nullOutputStream());
                if (!record.manifestHash().equals(hex(manifest.getMessageDigest())) ||
                    !record.archiveHash().equals(hex(archive.getMessageDigest())))
                    throw new IOException("snapshot digest differs from its commit record");
                ended = true;
                return null;
            }
            if (item == null || header == null) throw new IOException("archive and manifest entry counts differ");
            var entry = item.entry();
            byte type = header.getLinkFlag();
            boolean supportedType = entry.directory() ? type == TarConstants.LF_DIR :
                type == TarConstants.LF_NORMAL || type == TarConstants.LF_OLDNORM;
            if (!header.isCheckSumOK() || !tarName(entry).equals(header.getName()) || header.getSize() != entry.size() ||
                !supportedType || header.isSparse())
                throw new IOException("archive entry differs from the manifest");
            fileSelected = !entry.directory();
            return item;
        }

        @Override
        public InputStream openContent() throws IOException {
            if (closed || !fileSelected) throw new IOException("no file is selected");
            fileSelected = false;
            contentOpen = true;
            return new InputStream() {
                private boolean released;

                @Override
                public int read() throws IOException {
                    if (released || TarReader.this.closed) throw new IOException("archive content is closed");
                    return tar.read();
                }

                @Override
                public int read(byte[] bytes, int offset, int count) throws IOException {
                    if (released || TarReader.this.closed) throw new IOException("archive content is closed");
                    return tar.read(bytes, offset, count);
                }

                @Override
                public void close() {
                    if (!released) {
                        released = true;
                        contentOpen = false;
                    }
                }
            };
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try (manifest; tar) { /* TAR owns its decompressor and archive stream. */ }
        }
    }

    private void publish(Path staged, Path destination, UUID id, UUID operationId, String format,
                         String manifestHash, String payloadHash, CommitGate gate) throws IOException {
        publish(staged, destination, id, operationId, format, manifestHash, payloadHash, null, gate);
    }

    private void publish(Path staged, Path destination, UUID id, UUID operationId, String format,
                         String manifestHash, String payloadHash, DeltaLink link, CommitGate gate) throws IOException {
        writeCommit(staged, id, operationId, format, manifestHash, payloadHash, link);
        publishPrepared(staged, destination, gate);
    }

    private void publishDedup(Path staged, Path destination, UUID id, UUID operationId,
                              String manifestHash, String indexHash, DeltaLink link, long newBlockBytes,
                              ZstdMode.DedupPolicy policy, CommitGate checkpoint, CommitGate gate) throws IOException {
        writeCommit(staged, id, operationId, DEDUP_COMMIT, manifestHash, indexHash, link);
        var stats = staged.resolve(STATS);
        try (var output = newFile(stats)) {
            var bytes = java.util.OptionalLong.of(dedupArchiveBytes(staged, newBlockBytes));
            output.write(dedupStats(bytes, "").getBytes(StandardCharsets.US_ASCII));
        }
        force(stats);
        checkStorageLimit(policy, staged, id, manifestHash, indexHash, checkpoint);
        publishPrepared(staged, destination, gate);
    }

    private static void writeCommit(Path staged, UUID id, UUID operationId, String format,
                                    String manifestHash, String payloadHash, DeltaLink link) throws IOException {
        try (var record = newFile(staged.resolve(COMMIT))) {
            var value = format + "\n" + id + "\n" + operationId + "\n" + manifestHash + "\n" + payloadHash + "\n";
            if (link != null) {
                String kind = (link.differential() ? "differential" : "incremental")
                    + (link.independent() ? "-independent" : "");
                value += kind + "\n" + link.baseline() + "\n" + link.identity() + "\n"
                    + link.inherited() + "\n" + link.removed() + "\n";
            }
            record.write(value.getBytes(StandardCharsets.US_ASCII));
        }
        force(staged.resolve(COMMIT));
    }

    private void publishPrepared(Path staged, Path destination, CommitGate gate) throws IOException {
        directoryPersistence.force(staged);
        directoryPersistence.force(root);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw new IOException("snapshot already exists");
        gate.enter();
        Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE);
        try {
            directoryPersistence.force(snapshots);
            directoryPersistence.force(root);
        } catch (IOException failure) {
            throw new PublicationUncertain(failure);
        }
    }

    private record DeltaLink(UUID baseline, String identity, String inherited, String removed,
                             boolean differential, boolean independent) {}

    private record Commit(UUID operationId, String manifestHash, String archiveHash, long format, String identity,
                          DeltaLink link) {}

    private static Commit readCommit(Path folder, UUID expected) throws IOException {
        try (var in = openFile(folder.resolve(COMMIT))) {
            var data = in.readNBytes(1024);
            if (data.length == 1024) throw new IOException("oversized snapshot commit");
            var lines = new String(data, StandardCharsets.US_ASCII).split("\n", -1);
            boolean delta = lines[0].equals(DELTA_COMMIT);
            boolean dedup = lines[0].equals(DEDUP_COMMIT);
            boolean hasLink = delta || (dedup && lines.length > 5 && !lines[5].isEmpty());
            if (lines.length != (hasLink ? 11 : 6) ||
                !(delta || dedup || lines[0].equals(COMMIT_FORMAT) || lines[0].equals(CHUNK_COMMIT)) ||
                !lines[1].equals(expected.toString()) || !isDigest(lines[3]) || !isDigest(lines[4]) ||
                !lines[lines.length - 1].isEmpty())
                throw new IOException("invalid snapshot commit");
            UUID operation = UUID.fromString(lines[2]);
            if (!operation.toString().equals(lines[2])) throw new IOException("noncanonical snapshot operation");
            DeltaLink link = null;
            long format = dedup ? Manifest.DEDUP_FORMAT
                : lines[0].equals(CHUNK_COMMIT) ? Manifest.CHUNK_FORMAT : Manifest.FORMAT;
            if (hasLink) {
                boolean differential;
                boolean independent;
                switch (lines[5]) {
                    case "differential" -> { differential = true; independent = false; }
                    case "incremental" -> { differential = false; independent = false; }
                    case "differential-independent" -> {
                        if (!dedup) throw new IOException("invalid snapshot baseline reference");
                        differential = true; independent = true;
                    }
                    case "incremental-independent" -> {
                        if (!dedup) throw new IOException("invalid snapshot baseline reference");
                        differential = false; independent = true;
                    }
                    default -> throw new IOException("invalid snapshot baseline reference");
                }
                if (!canonicalId(lines[6]) || !isDigest(lines[7]) || !isDigest(lines[8]) || !isDigest(lines[9]))
                    throw new IOException("invalid snapshot baseline reference");
                if (independent && (!ZERO_DIGEST.equals(lines[8]) || !ZERO_DIGEST.equals(lines[9])))
                    throw new IOException("invalid independent delta link digests");
                if (delta) format = DELTA_FORMAT;
                link = new DeltaLink(UUID.fromString(lines[6]), lines[7], lines[8], lines[9], differential, independent);
            }
            if (dedup) {
                try (var manifest = new BufferedInputStream(openFile(folder.resolve(MANIFEST)))) {
                    var header = Manifest.readParsedHeader(manifest, expected, Manifest.DEDUP_FORMAT).dedup();
                    boolean differential = switch (header.layout()) {
                        case DIFFERENTIAL_FIXED_CHUNKS, DIFFERENTIAL_CDC -> true;
                        default -> false;
                    };
                    boolean requiresLink = differential || switch (header.layout()) {
                        case INCREMENTAL_FIXED_CHUNKS, INCREMENTAL_CDC -> true;
                        default -> false;
                    };
                    if (requiresLink != hasLink || (link != null
                        && (link.differential() != differential || link.independent() != header.independentManifest())))
                        throw new IOException("dedup manifest layout differs from snapshot commit");
                }
            }
            var digest = sha256();
            digest.update(data);
            return new Commit(operation, lines[3], lines[4], format, hex(digest), link);
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid snapshot commit identity", e);
        }
    }

    private static boolean isDigest(String candidate) { return candidate.matches("[0-9a-f]{64}"); }

    private static String tarName(Entry entry) {
        return String.join("/", entry.path()) + (entry.directory() ? "/" : "");
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String hex(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest());
    }

    static OutputStream newFile(Path path) throws IOException {
        return Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);
    }

    static InputStream openFile(Path path) throws IOException {
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
    }

    static void force(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private static void discard(Path staged) throws IOException {
        for (String file : new String[] { COMMIT, MANIFEST, ARCHIVE, CHUNK_INDEX, CHUNK_STAGE, STATS,
            ZstdChunks.ROLLBACK_LOG, ZstdOverlay.INHERITED, ZstdOverlay.REMOVED })
            Files.deleteIfExists(staged.resolve(file));
        Path localBlocks = staged.resolve(ZstdChunks.LOCAL_BLOCKS);
        if (Files.exists(localBlocks, LinkOption.NOFOLLOW_LINKS)) {
            deleteLocalBlocks(localBlocks);
        }
        Files.delete(staged);
    }

    private static void deleteLocalBlocks(Path dir) throws IOException {
        try (var shards = Files.newDirectoryStream(ordinaryDirectory(dir))) {
            for (var shard : shards) {
                try (var files = Files.newDirectoryStream(ordinaryDirectory(shard))) {
                    for (var file : files) Files.delete(file);
                }
                Files.delete(shard);
            }
        }
        Files.delete(dir);
    }

    private void recoverPending() throws IOException {
        try (var candidates = Files.newDirectoryStream(root, path -> PENDING_NAME.matcher(path.getFileName().toString()).matches())) {
            for (var candidate : candidates) {
                checkArtifacts(ordinaryDirectory(candidate), true);
                // 规范快照是不可变的。一个已完全编写但未发表的阶段
                // 仍处于废弃状态，并且无法在重新打开时替换或删除已提交的快照
                discard(candidate);
            }
        } catch (java.nio.file.DirectoryIteratorException failure) {
            throw failure.getCause();
        }
    }

    private static void checkArtifacts(Path folder) throws IOException {
        checkArtifacts(folder, false);
    }

    private static void checkArtifacts(Path folder, boolean staged) throws IOException {
        try (var files = Files.newDirectoryStream(folder)) {
            for (var file : files) {
                var name = file.getFileName().toString();
                if (name.equals(ZstdChunks.LOCAL_BLOCKS)) {
                    try (var shards = Files.newDirectoryStream(ordinaryDirectory(file))) {
                        for (var shard : shards) {
                            if (!shard.getFileName().toString().matches("[0-9a-f]{2}"))
                                throw new IOException("unexpected local block shard");
                            try (var blocks = Files.newDirectoryStream(ordinaryDirectory(shard))) {
                                for (var block : blocks) {
                                    if (!block.getFileName().toString().matches("[0-9]+\\.zst") ||
                                        !Files.isRegularFile(block, LinkOption.NOFOLLOW_LINKS))
                                        throw new IOException("unexpected local block object");
                                }
                            }
                        }
                    }
                    continue;
                }
                if (!(name.equals(COMMIT) || name.equals(MANIFEST) || name.equals(ARCHIVE) ||
                    name.equals(CHUNK_INDEX) || name.equals(CHUNK_STAGE) || name.equals(STATS) ||
                    (staged && name.equals(ZstdChunks.ROLLBACK_LOG)) ||
                    name.equals(ZstdOverlay.INHERITED) || name.equals(ZstdOverlay.REMOVED)) ||
                    !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("unexpected snapshot artifact");
            }
        }
    }

    static void closeAfterFailure(AutoCloseable resource, Throwable error) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Exception | LinkageError close) {
            error.addSuppressed(close);
        }
    }
}
