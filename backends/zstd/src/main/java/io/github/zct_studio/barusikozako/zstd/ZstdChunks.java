// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.zstd;

import io.github.zct_studio.barusikozako.backend.internal.VerifiedContent;
import static io.github.zct_studio.barusikozako.zstd.ZstdRepository.CHUNK_INDEX;
import static io.github.zct_studio.barusikozako.zstd.ZstdRepository.CHUNK_STAGE;
import static io.github.zct_studio.barusikozako.zstd.ZstdRepository.MANIFEST;

import io.github.zct_studio.barusikozako.backend.Entry;
import io.github.zct_studio.barusikozako.backend.Repository;
import io.github.zct_studio.barusikozako.backend.Snapshot;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 去重分块存储：兼容旧版 v2 固定 64KB 块，并支持 v4 可配置固定分块与 FastCDC */
final class ZstdChunks {
    private static final int BLOCK_BYTES = 64 * 1024;
    private static final int HASH_BYTES = 32;
    private static final long MAX_COMPRESSED_BLOCK = 128 * 1024;
    static final String OBJECTS = "blocks-v2";
    static final String OBJECTS_V4 = "blocks-v4";
    static final String ROLLBACK_LOG = "chunks.rollback";
    static final String LOCAL_BLOCKS = "blocks";
    private static final String ORPHAN_SUFFIX = ".unreferenced";
    private static final System.Logger LOG = System.getLogger(ZstdChunks.class.getName());
    private static final long MAX_MANIFEST_BYTES = 128L * 1024 * 1024;

    private ZstdChunks() {}

    @FunctionalInterface
    interface Publish {
        void commit(String manifestHash, String indexHash, long newBlockBytes, Repository.CommitGate gate) throws IOException;
    }

    @FunctionalInterface
    interface Cleanup {
        void discard() throws IOException;
    }

    @FunctionalInterface
    interface RollbackReferences {
        LiveBlocks read() throws IOException;
    }

    // ==================== Legacy Format 2 (blocks-v2, fixed 64KB, SHA-256) ====================

    static Repository.Writer writer(Path root, Path stage, Snapshot snapshot, int level,
                                    ZstdRepository.DirectoryPersistence persistence, Publish publish,
                                    Cleanup cleanup, Runnable release) throws IOException {
        var manifest = digestOutput(stage.resolve(MANIFEST));
        try {
            Manifest.header(manifest, snapshot, Manifest.CHUNK_FORMAT);
            return new ChunkWriter(root, stage, level, persistence, publish, cleanup, release, manifest,
                digestOutput(stage.resolve(CHUNK_INDEX)));
        } catch (IOException | RuntimeException | LinkageError failure) {
            ZstdRepository.closeAfterFailure(manifest, failure);
            throw failure;
        }
    }

    static Repository.Reader reader(Path root, Path folder, UUID id, LimitedInputStream.Budget stored,
                                    LimitedInputStream.Budget expanded,
                                    String manifestHash, String indexHash, Runnable release) throws IOException {
        var manifest = digestInput(folder.resolve(MANIFEST), MAX_MANIFEST_BYTES);
        try {
            Manifest.readHeader(manifest, id, Manifest.CHUNK_FORMAT);
            var indexPath = folder.resolve(CHUNK_INDEX);
            long indexBytes = regularSize(indexPath);
            if (indexBytes % HASH_BYTES != 0) throw new IOException("invalid chunk index length");
            stored.consume(indexBytes);
            return new ChunkReader(root, stored, expanded, manifestHash, indexHash, manifest,
                digestInput(indexPath, indexBytes), release);
        } catch (IOException | RuntimeException | LinkageError failure) {
            ZstdRepository.closeAfterFailure(manifest, failure);
            throw failure;
        }
    }

    static final class CollectionBudget extends IOException {
        private CollectionBudget(String message) { super(message); }
    }

    static final class LiveBlocks {
        private final Map<String, Set<String>> pools = new LinkedHashMap<>();
        private int remaining;

        LiveBlocks(int maximumBlocks) { remaining = maximumBlocks; }

        Set<String> pool(String key) {
            return pools.computeIfAbsent(key, ignored -> new HashSet<>());
        }

        void mark(Set<String> pool, byte[] hash) throws CollectionBudget {
            if (pool.add(HexFormat.of().formatHex(hash)) && --remaining < 0)
                throw new CollectionBudget("unique block budget exceeded");
        }
    }

    static DigestInputStream collectionInput(Path path, long maximum) throws IOException {
        if (regularSize(path) > maximum) throw new CollectionBudget("metadata byte budget exceeded");
        return digestInput(path, maximum);
    }

    static void mark(Path snapshot, UUID id, String manifestHash, String indexHash, long maximumIndexBytes,
                     LiveBlocks blocks, Repository.CommitGate checkpoint) throws IOException {
        var live = blocks.pool(OBJECTS);
        try (var manifest = collectionInput(snapshot.resolve(MANIFEST), Math.min(maximumIndexBytes, MAX_MANIFEST_BYTES));
             var index = collectionInput(snapshot.resolve(CHUNK_INDEX), maximumIndexBytes)) {
            Manifest.readHeader(manifest, id, Manifest.CHUNK_FORMAT);
            byte[] hash = new byte[HASH_BYTES];
            for (Repository.Item item; (item = Manifest.readItem(manifest)) != null;) {
                checkpoint.enter();
                long remaining = item.entry().size();
                while (remaining > 0) {
                    checkpoint.enter();
                    if (index.readNBytes(hash, 0, hash.length) != hash.length) throw new IOException("truncated chunk index");
                    blocks.mark(live, hash);
                    remaining -= Math.min(remaining, BLOCK_BYTES);
                }
            }
            if (index.read() != -1 || !manifestHash.equals(ZstdRepository.hex(manifest.getMessageDigest())) ||
                !indexHash.equals(ZstdRepository.hex(index.getMessageDigest())))
                throw new IOException("cannot collect with invalid chunk metadata");
        }
    }

    // ==================== Format 4 (Fixed-Chunks & FastCDC, configurable hash/size/dedup) ====================

    static Repository.Writer writerV4(Path root, Path stage, Snapshot snapshot, int level,
                                      ZstdMode.DedupPolicy policy, Snapshot.Layout layout,
                                      ZstdRepository.DirectoryPersistence persistence, Publish publish,
                                      Cleanup cleanup, RollbackReferences rollbackReferences, Runnable release) throws IOException {
        var dedupHeader = new Manifest.DedupHeader(
            policy.kind(), policy.hashAlgorithm(),
            policy.chunkSize(), policy.minChunkSize(), policy.avgChunkSize(), policy.maxChunkSize(),
            policy.deduplication(), policy.independentManifest(), layout, policy.isolatePools());
        var manifest = digestOutput(stage.resolve(MANIFEST));
        try {
            Manifest.header(manifest, snapshot, Manifest.DEDUP_FORMAT, dedupHeader);
            return new ChunkWriterV4(root, stage, level, policy, persistence, publish, cleanup, release,
                rollbackReferences, manifest, digestOutput(stage.resolve(CHUNK_INDEX)));
        } catch (IOException | RuntimeException | LinkageError failure) {
            ZstdRepository.closeAfterFailure(manifest, failure);
            throw failure;
        }
    }

    static Repository.Reader readerV4(Path root, Path folder, UUID id, LimitedInputStream.Budget stored,
                                      LimitedInputStream.Budget expanded,
                                      String manifestHash, String indexHash, Runnable release) throws IOException {
        var manifest = digestInput(folder.resolve(MANIFEST), MAX_MANIFEST_BYTES);
        try {
            var parsed = Manifest.readParsedHeader(manifest, id, Manifest.DEDUP_FORMAT);
            var dedup = parsed.dedup();
            if (dedup == null) throw new IOException("missing dedup v4 header");
            var indexPath = folder.resolve(CHUNK_INDEX);
            long indexBytes = regularSize(indexPath);
            int entryBytes = 4 + dedup.hashAlgorithm().digestBytes();
            if (indexBytes % entryBytes != 0) throw new IOException("invalid v4 chunk index length");
            stored.consume(indexBytes);
            return new ChunkReaderV4(root, folder, dedup, stored, expanded, manifestHash, indexHash, manifest,
                digestInput(indexPath, indexBytes), release);
        } catch (IOException | RuntimeException | LinkageError failure) {
            ZstdRepository.closeAfterFailure(manifest, failure);
            throw failure;
        }
    }

    static void markV4(Path snapshot, UUID id, String manifestHash, String indexHash, long maximumIndexBytes,
                       LiveBlocks blocks,
                       Repository.CommitGate checkpoint) throws IOException {
        try (var manifest = collectionInput(snapshot.resolve(MANIFEST), Math.min(maximumIndexBytes, MAX_MANIFEST_BYTES));
             var index = collectionInput(snapshot.resolve(CHUNK_INDEX), maximumIndexBytes)) {
            var parsed = Manifest.readParsedHeader(manifest, id, Manifest.DEDUP_FORMAT);
            var dedup = parsed.dedup();
            if (dedup == null) throw new IOException("missing dedup v4 header");
            int hashBytes = dedup.hashAlgorithm().digestBytes();
            int maxChunk = dedup.effectiveMaxChunkBytes();
            byte[] lenBuf = new byte[4];
            byte[] hash = new byte[hashBytes];
            Set<String> live = dedup.deduplication()
                ? blocks.pool(poolKey(dedup.kind(), dedup.hashAlgorithm(), dedup.isolatedPool()))
                : null;
            for (Repository.Item item; (item = Manifest.readItem(manifest)) != null;) {
                checkpoint.enter();
                long remaining = item.entry().size();
                while (remaining > 0) {
                    checkpoint.enter();
                    if (index.readNBytes(lenBuf, 0, 4) != 4 || index.readNBytes(hash, 0, hashBytes) != hashBytes)
                        throw new IOException("truncated v4 chunk index");
                    int chunkLen = ByteBuffer.wrap(lenBuf).getInt();
                    if (chunkLen < 1 || chunkLen > maxChunk || chunkLen > remaining)
                        throw new IOException("invalid v4 chunk length in index");
                    if (live != null) blocks.mark(live, hash);
                    remaining -= chunkLen;
                }
            }
            if (index.read() != -1 || !manifestHash.equals(ZstdRepository.hex(manifest.getMessageDigest())) ||
                !indexHash.equals(ZstdRepository.hex(index.getMessageDigest())))
                throw new IOException("cannot collect with invalid v4 chunk metadata");
        }
    }

    static long sweep(Path root, LiveBlocks live, boolean cleanFixed, boolean cleanCdc,
                      long fixedRetention, long cdcRetention, ZstdRepository.DirectoryPersistence persistence,
                      Repository.CommitGate checkpoint) throws IOException {
        Instant now = Instant.now();
        long reclaimed = 0;
        var legacy = root.resolve(OBJECTS);
        if (cleanFixed && Files.exists(legacy, LinkOption.NOFOLLOW_LINKS) && sweepDirectory(legacy)) {
            reclaimed = sweepPool(legacy, live.pool(OBJECTS), 64, now, fixedRetention, persistence, checkpoint);
        }
        var objectsRoot = root.resolve(OBJECTS_V4);
        if (Files.notExists(objectsRoot, LinkOption.NOFOLLOW_LINKS) || !sweepDirectory(objectsRoot)) return reclaimed;
        try (var topDirs = Files.newDirectoryStream(objectsRoot)) {
            for (var topDir : topDirs) {
                checkpoint.enter();
                var topName = topDir.getFileName().toString();
                if ("fixed-chunks".equals(topName) || "cdc".equals(topName)) {
                    boolean fixed = "fixed-chunks".equals(topName);
                    if (!(fixed ? cleanFixed : cleanCdc) || !sweepDirectory(topDir)) continue;
                    try (var algDirs = Files.newDirectoryStream(topDir)) {
                        for (var algDir : algDirs) {
                            checkpoint.enter();
                            reclaimed = Math.addExact(reclaimed, sweepV4Pool(algDir, topName + "/", live,
                                now, fixed ? fixedRetention : cdcRetention, persistence, checkpoint));
                        }
                    }
                } else if (cleanFixed && cleanCdc) {
                    reclaimed = Math.addExact(reclaimed, sweepV4Pool(topDir, "", live, now,
                        Math.max(fixedRetention, cdcRetention), persistence, checkpoint));
                }
            }
        }
        return reclaimed;
    }

    private static long sweepV4Pool(Path directory, String prefix, LiveBlocks live, Instant now, long retention,
                                    ZstdRepository.DirectoryPersistence persistence,
                                    Repository.CommitGate checkpoint) throws IOException {
        String name = directory.getFileName().toString();
        var algorithm = parseStorageAlg(name);
        if (algorithm == null) {
            warnUnexpected(directory);
            return 0;
        }
        if (!sweepDirectory(directory)) return 0;
        return sweepPool(directory, live.pool(prefix + name), algorithm.hexLength(), now, retention,
            persistence, checkpoint);
    }

    private static long sweepPool(Path directory, Set<String> live, int hexLength, Instant now, long retention,
                                  ZstdRepository.DirectoryPersistence persistence,
                                  Repository.CommitGate checkpoint) throws IOException {
        long reclaimed = 0;
        try (var shards = Files.newDirectoryStream(directory)) {
            for (var shard : shards) {
                checkpoint.enter();
                String prefix = shard.getFileName().toString();
                if (!prefix.matches("[0-9a-f]{2}")) {
                    warnUnexpected(shard);
                    continue;
                }
                if (!sweepDirectory(shard)) continue;
                boolean changed = false;
                try (var files = Files.newDirectoryStream(shard)) {
                    for (var file : files) {
                        checkpoint.enter();
                        String name = file.getFileName().toString();
                        boolean marker = name.endsWith(ORPHAN_SUFFIX);
                        String object = marker ? name.substring(0, name.length() - ORPHAN_SUFFIX.length()) : name;
                        if (!object.startsWith(prefix) || object.length() != hexLength + 4 ||
                            !object.endsWith(".zst") || !isLowerHex(object.substring(0, hexLength))) {
                            warnUnexpected(file);
                            continue;
                        }
                        // 文件系统可能在本轮枚举中返回已移除的标记。
                        if (marker) {
                            if (Files.notExists(shard.resolve(object), LinkOption.NOFOLLOW_LINKS))
                                changed |= removeMarker(file);
                            continue;
                        }
                        var attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (!attrs.isRegularFile()) {
                            warnUnexpected(file);
                            continue;
                        }
                        Path orphan = orphanMarker(file);
                        if (live.contains(name.substring(0, hexLength))) {
                            changed |= removeMarker(orphan);
                            continue;
                        }
                        if (retention > 0) {
                            try {
                                var stamp = Files.readAttributes(orphan, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                                if (!stamp.isRegularFile()) {
                                    warnUnexpected(orphan);
                                    continue;
                                }
                                if (Duration.between(stamp.lastModifiedTime().toInstant(), now).getSeconds() < retention)
                                    continue;
                            } catch (java.nio.file.NoSuchFileException missing) {
                                Files.createFile(orphan);
                                changed = true;
                                continue;
                            }
                        }
                        Files.delete(file);
                        changed = true;
                        removeMarker(orphan);
                        reclaimed = Math.addExact(reclaimed, attrs.size());
                    }
                } finally {
                    if (changed) persistence.force(shard);
                }
            }
        }
        return reclaimed;
    }

    private static Path orphanMarker(Path block) {
        return block.resolveSibling(block.getFileName() + ORPHAN_SUFFIX);
    }

    private static boolean removeMarker(Path marker) throws IOException {
        return Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) && Files.deleteIfExists(marker);
    }

    private static boolean sweepDirectory(Path path) throws IOException {
        var info = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (info.isDirectory() && !info.isOther()) return true;
        warnUnexpected(path);
        return false;
    }

    private static void warnUnexpected(Path path) {
        LOG.log(System.Logger.Level.WARNING, "Skipping unexpected block storage entry: {0}", path);
    }

    static long directoryBytes(Path dir, Repository.CommitGate checkpoint) throws IOException {
        return directoryBytes(dir, checkpoint, null);
    }

    static long directoryBytes(Path dir, Repository.CommitGate checkpoint, Path excluded) throws IOException {
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) return 0;
        var total = new long[1];
        try (var stream = Files.walk(dir)) {
            var it = stream.iterator();
            while (it.hasNext()) {
                checkpoint.enter();
                var path = it.next();
                if (path.equals(excluded)) continue;
                var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isRegularFile()) total[0] = Math.addExact(total[0], attrs.size());
            }
        }
        return total[0];
    }

    private static ZstdMode.HashAlgorithm parseStorageAlg(String dirName) {
        for (var alg : ZstdMode.HashAlgorithm.values()) {
            if (alg.storageDir().equals(dirName)) return alg;
        }
        return null;
    }

    private static boolean isLowerHex(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    private static long maxCompressedLimit(int maxUncompressed) {
        return Math.max(MAX_COMPRESSED_BLOCK, (long) maxUncompressed + (maxUncompressed / 8L) + 64L * 1024L);
    }

    // ==================== Shared Helpers ====================

    private static DigestOutputStream digestOutput(Path file) throws IOException {
        return new DigestOutputStream(new BufferedOutputStream(ZstdRepository.newFile(file)), ZstdRepository.sha256());
    }

    private static DigestInputStream digestInput(Path file, long maximum) throws IOException {
        if (regularSize(file) > maximum) throw new IOException("chunk metadata exceeds its byte limit");
        return new DigestInputStream(new LimitedInputStream(
            new BufferedInputStream(ZstdRepository.openFile(file)), maximum), ZstdRepository.sha256());
    }

    private static Path directory(Path path) throws IOException {
        var info = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!info.isDirectory() || info.isOther()) throw new IOException("invalid block store directory");
        return path;
    }

    private static void ensureDirectory(Path path) throws IOException {
        try {
            Files.createDirectory(path);
        } catch (java.nio.file.FileAlreadyExistsException existing) {
            directory(path);
        }
    }

    private static long regularSize(Path path) throws IOException {
        var info = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!info.isRegularFile()) throw new IOException("expected a regular chunk storage file");
        return info.size();
    }

    private static Path object(Path root, String hash) {
        return root.resolve(OBJECTS).resolve(hash.substring(0, 2)).resolve(hash + ".zst");
    }

    private static String modePoolName(ZstdMode.DedupKind kind) {
        return kind == ZstdMode.DedupKind.CDC ? "cdc" : "fixed-chunks";
    }

    private static String poolKey(ZstdMode.DedupKind kind, ZstdMode.HashAlgorithm alg, boolean isolated) {
        return isolated ? modePoolName(kind) + "/" + alg.storageDir() : alg.storageDir();
    }

    private static Path poolDir(Path root, ZstdMode.DedupKind kind, ZstdMode.HashAlgorithm alg, boolean isolated) {
        Path base = root.resolve(OBJECTS_V4);
        if (isolated) base = base.resolve(modePoolName(kind));
        return base.resolve(alg.storageDir());
    }

    private static Path objectV4(Path root, ZstdMode.DedupKind kind, ZstdMode.HashAlgorithm alg,
                                 boolean isolated, String hash) {
        return poolDir(root, kind, alg, isolated).resolve(hash.substring(0, 2)).resolve(hash + ".zst");
    }

    private static Path localBlock(Path folder, long sequence) {
        String shard = String.format("%02x", (sequence >>> 8) & 0xFFL);
        return folder.resolve(LOCAL_BLOCKS).resolve(shard).resolve(sequence + ".zst");
    }

    private static void load(Path path, byte[] output, int length, byte[] wanted, long compressedLength,
                             MessageDigest digest, long maxCompressed) throws IOException {
        if (compressedLength < 1 || compressedLength > maxCompressed)
            throw new IOException("invalid compressed block size");
        try (var source = ZstdRepository.openFile(path);
             var stream = ZstdStreams.decompressBlock(new LimitedInputStream(source, compressedLength))) {
            if (stream.readNBytes(output, 0, length) != length || stream.read() != -1)
                throw new IOException("chunk content length differs from its index");
            digest.reset();
            digest.update(output, 0, length);
            if (!MessageDigest.isEqual(wanted, digest.digest()))
                throw new IOException("chunk hash verification failed");
        }
    }

    private static void verifyBlock(Path path, byte[] scratch, int length, byte[] wanted, long compressedLength,
                                    MessageDigest digest, long maxCompressed) throws IOException {
        if (compressedLength < 1 || compressedLength > maxCompressed)
            throw new IOException("invalid compressed block size");
        digest.reset();
        try (var source = ZstdRepository.openFile(path);
             var stream = ZstdStreams.decompressBlock(new LimitedInputStream(source, compressedLength))) {
            for (int remaining = length; remaining > 0;) {
                int count = Math.min(remaining, scratch.length);
                if (stream.readNBytes(scratch, 0, count) != count)
                    throw new IOException("chunk content length differs from its index");
                digest.update(scratch, 0, count);
                remaining -= count;
            }
            if (stream.read() != -1) throw new IOException("chunk content length differs from its index");
            if (!MessageDigest.isEqual(wanted, digest.digest())) throw new IOException("chunk hash verification failed");
        }
    }

    // ==================== Legacy Format 2 Writer & Reader ====================

    private static final class ChunkWriter implements Repository.Writer {
        private final Path root;
        private final Path stage;
        private final int level;
        private final ZstdRepository.DirectoryPersistence persistence;
        private final Publish publish;
        private final Cleanup cleanup;
        private final Runnable release;
        private final DigestOutputStream manifest;
        private final DigestOutputStream index;
        private final byte[] block = new byte[BLOCK_BYTES];
        private final byte[] verification = new byte[BLOCK_BYTES];
        private final Set<Path> changedDirectories = new HashSet<>();
        private final LinkedHashMap<String, Integer> verified = new LinkedHashMap<>(16, .75f, true);
        private long newBlockBytes;
        private boolean sealed;
        private boolean closed;
        private boolean failed;

        ChunkWriter(Path root, Path stage, int level, ZstdRepository.DirectoryPersistence persistence, Publish publish,
                    Cleanup cleanup, Runnable release, DigestOutputStream manifest, DigestOutputStream index) {
            this.root = root;
            this.stage = stage;
            this.level = level;
            this.persistence = persistence;
            this.publish = publish;
            this.cleanup = cleanup;
            this.release = release;
            this.manifest = manifest;
            this.index = index;
        }

        @Override
        public void add(Entry entry, InputStream content) throws IOException {
            if (sealed || closed || failed) throw new IOException("chunk writer is unavailable");
            failed = true;
            var fileDigest = content instanceof VerifiedContent ? null : ZstdRepository.sha256();
            if (!entry.directory()) {
                for (long remaining = entry.size(); remaining > 0;) {
                    int length = (int) Math.min(remaining, BLOCK_BYTES);
                    if (content.readNBytes(block, 0, length) != length) throw new IOException("snapshot file shrank");
                    if (fileDigest != null) fileDigest.update(block, 0, length);
                    store(length);
                    remaining -= length;
                }
                if (content.read() != -1) throw new IOException("snapshot file grew");
            }
            Manifest.item(manifest, entry, content instanceof VerifiedContent verified
                ? verified.verifiedSha256() : ZstdRepository.hex(fileDigest));
            failed = false;
        }

        private void store(int length) throws IOException {
            var digest = ZstdRepository.sha256();
            digest.update(block, 0, length);
            byte[] identity = digest.digest();
            String hash = HexFormat.of().formatHex(identity);
            Integer cached = verified.get(hash);
            if (cached != null && cached != length) throw new IOException("chunk hash has conflicting lengths");
            if (cached == null) {
                Path destination = object(root, hash);
                Path parent = destination.getParent();
                if (changedDirectories.add(parent)) {
                    if (changedDirectories.size() == 1) ensureDirectory(root.resolve(OBJECTS));
                    ensureDirectory(parent);
                }
                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    load(destination, verification, length, identity, regularSize(destination),
                        ZstdRepository.sha256(), MAX_COMPRESSED_BLOCK);
                    ZstdRepository.force(destination);
                } else {
                    Path temporary = stage.resolve(CHUNK_STAGE);
                    try (var target = ZstdRepository.newFile(temporary);
                         var compressed = ZstdStreams.compressBlock(new BufferedOutputStream(target), level)) {
                        compressed.write(block, 0, length);
                    }
                    ZstdRepository.force(temporary);
                    long written = regularSize(temporary);
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
                    newBlockBytes = Math.addExact(newBlockBytes, written);
                }
                removeMarker(orphanMarker(destination));
                verified.put(hash, length);
                if (verified.size() > 4096) verified.remove(verified.keySet().iterator().next());
            }
            index.write(identity);
        }

        @Override public void commit() throws IOException { commit(() -> {}); }

        @Override
        public void commit(Repository.CommitGate gate) throws IOException {
            if (sealed || closed || failed) throw new IOException("chunk writer cannot be committed");
            seal();
            if (regularSize(stage.resolve(MANIFEST)) > MAX_MANIFEST_BYTES)
                throw new IOException("chunk manifest exceeds its byte limit");
            ZstdRepository.force(stage.resolve(MANIFEST));
            ZstdRepository.force(stage.resolve(CHUNK_INDEX));
            if (!changedDirectories.isEmpty()) {
                for (var shard : changedDirectories) persistence.force(shard);
                persistence.force(root.resolve(OBJECTS));
            }
            publish.commit(ZstdRepository.hex(manifest.getMessageDigest()),
                ZstdRepository.hex(index.getMessageDigest()), newBlockBytes, gate);
        }

        private void seal() throws IOException {
            if (sealed) return;
            sealed = true;
            try (manifest; index) {
                // 在绑定摘要之前关闭数据流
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
                    if (Files.exists(stage, LinkOption.NOFOLLOW_LINKS)) cleanup.discard();
                }
            } finally {
                release.run();
            }
        }
    }

    private static final class ChunkReader implements Repository.Reader {
        private final Path root;
        private final String manifestHash;
        private final String indexHash;
        private final DigestInputStream manifest;
        private final DigestInputStream index;
        private final Runnable release;
        private final byte[] block = new byte[BLOCK_BYTES];
        private byte[] lastHash;
        private int lastLength;
        private final LimitedInputStream.Budget stored;
        private final LimitedInputStream.Budget expanded;
        private long remaining;
        private boolean selected;
        private boolean open;
        private boolean ended;
        private boolean closed;

        ChunkReader(Path root, LimitedInputStream.Budget stored, LimitedInputStream.Budget expanded,
                    String manifestHash, String indexHash, DigestInputStream manifest,
                    DigestInputStream index, Runnable release) {
            this.root = root;
            this.stored = stored;
            this.expanded = expanded;
            this.manifestHash = manifestHash;
            this.indexHash = indexHash;
            this.manifest = manifest;
            this.index = index;
            this.release = release;
        }

        @Override
        public Repository.Item next() throws IOException {
            if (closed || selected || open || remaining != 0) throw new IOException("finish the current chunk file first");
            if (ended) return null;
            var item = Manifest.readItem(manifest);
            if (item == null) {
                if (index.read() != -1 || !manifestHash.equals(ZstdRepository.hex(manifest.getMessageDigest())) ||
                    !indexHash.equals(ZstdRepository.hex(index.getMessageDigest())))
                    throw new IOException("chunk index or manifest differs from its commit");
                ended = true;
                return null;
            }
            if (!item.entry().directory()) {
                selected = true;
                remaining = item.entry().size();
            }
            return item;
        }

        @Override
        public InputStream openContent() throws IOException {
            if (closed || !selected) throw new IOException("no chunk file is selected");
            selected = false;
            open = true;
            return new InputStream() {
                private final byte[] one = new byte[1];
                private int position;
                private int end;
                private boolean released;

                @Override public int read() throws IOException {
                    return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
                }

                @Override public int read(byte[] output, int offset, int length) throws IOException {
                    java.util.Objects.checkFromIndexSize(offset, length, output.length);
                    if (released || closed) throw new IOException("chunk content is closed");
                    if (length == 0) return 0;
                    if (remaining == 0) return -1;
                    if (position == end) {
                        byte[] hash = index.readNBytes(HASH_BYTES);
                        if (hash.length != HASH_BYTES) throw new IOException("truncated chunk index");
                        end = (int) Math.min(remaining, BLOCK_BYTES);
                        loadBlock(hash, end);
                        position = 0;
                    }
                    int copied = Math.min(length, end - position);
                    expanded.consume(copied);
                    System.arraycopy(block, position, output, offset, copied);
                    position += copied;
                    remaining -= copied;
                    return copied;
                }

                @Override public void close() {
                    if (released) return;
                    released = true;
                    open = false;
                }
            };
        }

        private void loadBlock(byte[] hash, int length) throws IOException {
            if (length == lastLength && Arrays.equals(hash, lastHash)) return;
            lastHash = null;
            var path = object(root, HexFormat.of().formatHex(hash));
            directory(root.resolve(OBJECTS));
            directory(path.getParent());
            long compressed = regularSize(path);
            stored.consume(compressed);
            load(path, block, length, hash, compressed, ZstdRepository.sha256(), MAX_COMPRESSED_BLOCK);
            lastHash = hash;
            lastLength = length;
        }

        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            try (manifest; index) {
                // 在释放存储库会话之前释放所有快照流
            } finally {
                release.run();
            }
        }
    }

    // ==================== Format 4 Writer & Reader ====================

    static final class ChunkWriterV4 implements Repository.Writer {
        private final Path root;
        private final Path stage;
        private final int level;
        private final ZstdMode.DedupPolicy policy;
        private final FastCdcChunker cdc;
        private final ZstdRepository.DirectoryPersistence persistence;
        private final Publish publish;
        private final Cleanup cleanup;
        private final Runnable release;
        private final DigestOutputStream manifest;
        private final DigestOutputStream index;
        private final byte[] block;
        private final byte[] verification;
        private final byte[] lengthBytes = new byte[4];
        private final MessageDigest chunkDigest;
        private final long maxCompressed;
        private final Set<Path> changedDirectories = new HashSet<>();
        private final Path journal;
        private final RollbackReferences rollbackReferences;
        private final MessageDigest journalDigest = ZstdRepository.sha256();
        private DigestOutputStream journalOutput;
        private boolean journalUsable;
        private final LinkedHashMap<String, Integer> verified = new LinkedHashMap<>(16, .75f, true);
        private long localSeq;
        private long newBlockBytes;
        private boolean sealed;
        private boolean closed;
        private boolean failed;

        ChunkWriterV4(Path root, Path stage, int level, ZstdMode.DedupPolicy policy,
                      ZstdRepository.DirectoryPersistence persistence, Publish publish,
                      Cleanup cleanup, Runnable release, RollbackReferences rollbackReferences,
                      DigestOutputStream manifest, DigestOutputStream index) {
            this.root = root;
            this.stage = stage;
            this.journal = stage.resolve(ROLLBACK_LOG);
            this.rollbackReferences = rollbackReferences;
            this.level = level;
            this.policy = policy;
            this.cdc = policy.kind() == ZstdMode.DedupKind.CDC
                ? new FastCdcChunker(policy.minChunkSize(), policy.avgChunkSize(), policy.maxChunkSize()) : null;
            this.persistence = persistence;
            this.publish = publish;
            this.cleanup = cleanup;
            this.release = release;
            this.manifest = manifest;
            this.index = index;
            int maxBytes = policy.effectiveMaxChunkBytes();
            this.block = new byte[maxBytes];
            this.verification = (policy.deduplication() && policy.verifyExistingOnWrite())
                ? new byte[Math.min(maxBytes, 64 * 1024)] : null;
            this.chunkDigest = policy.hashAlgorithm().newDigest();
            this.maxCompressed = maxCompressedLimit(maxBytes);
        }

        @Override
        public void add(Entry entry, InputStream content) throws IOException {
            if (sealed || closed || failed) throw new IOException("v4 chunk writer is unavailable");
            failed = true;
            var fileDigest = content instanceof VerifiedContent ? null : ZstdRepository.sha256();
            if (!entry.directory()) {
                if (cdc != null) {
                    cdc.chunk(content, entry.size(), block, (buf, off, len) -> {
                        if (fileDigest != null) fileDigest.update(buf, off, len);
                        storeChunk(buf, off, len);
                    });
                } else {
                    int fixedSize = policy.chunkSize();
                    for (long remaining = entry.size(); remaining > 0;) {
                        int length = (int) Math.min(remaining, fixedSize);
                        if (content.readNBytes(block, 0, length) != length) throw new IOException("snapshot file shrank");
                        if (fileDigest != null) fileDigest.update(block, 0, length);
                        storeChunk(block, 0, length);
                        remaining -= length;
                    }
                    if (content.read() != -1) throw new IOException("snapshot file grew");
                }
            }
            Manifest.item(manifest, entry, content instanceof VerifiedContent verified
                ? verified.verifiedSha256() : ZstdRepository.hex(fileDigest));
            failed = false;
        }

        private void storeChunk(byte[] data, int offset, int length) throws IOException {
            chunkDigest.reset();
            chunkDigest.update(data, offset, length);
            byte[] identity = chunkDigest.digest();
            if (policy.deduplication()) {
                storeDedup(data, offset, length, identity);
            } else {
                storeLocal(data, offset, length);
            }
            ByteBuffer.wrap(lengthBytes).putInt(length);
            index.write(lengthBytes);
            index.write(identity);
        }

        private void storeDedup(byte[] data, int offset, int length, byte[] identity) throws IOException {
            String hash = HexFormat.of().formatHex(identity);
            Integer cached = verified.get(hash);
            if (cached != null && cached != length) throw new IOException("chunk hash has conflicting lengths");
            if (cached == null) {
                Path destination = objectV4(root, policy.kind(), policy.hashAlgorithm(), policy.isolatePools(), hash);
                Path shard = destination.getParent();
                if (changedDirectories.add(shard)) {
                    ensureDirectory(root.resolve(OBJECTS_V4));
                    if (policy.isolatePools()) ensureDirectory(root.resolve(OBJECTS_V4).resolve(modePoolName(policy.kind())));
                    ensureDirectory(shard.getParent());
                    ensureDirectory(shard);
                }
                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    long existingBytes = regularSize(destination);
                    if (existingBytes < 1) throw new IOException("corrupted empty block object");
                    if (policy.verifyExistingOnWrite()) {
                        verifyBlock(destination, verification, length, identity, existingBytes,
                            chunkDigest, maxCompressed);
                        ZstdRepository.force(destination);
                    }
                } else {
                    Path temporary = stage.resolve(CHUNK_STAGE);
                    try (var target = ZstdRepository.newFile(temporary);
                         var compressed = ZstdStreams.compressBlock(new BufferedOutputStream(target), level)) {
                        compressed.write(data, offset, length);
                    }
                    ZstdRepository.force(temporary);
                    long written = regularSize(temporary);
                    if (journalOutput == null) {
                        journalOutput = new DigestOutputStream(new BufferedOutputStream(ZstdRepository.newFile(journal)),
                            journalDigest);
                        journalUsable = true;
                    }
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
                    // Only record objects whose move succeeded. A failed append leaves the object for GC.
                    try {
                        journalOutput.write(identity);
                    } catch (IOException failure) {
                        journalUsable = false;
                        throw failure;
                    }
                    newBlockBytes = Math.addExact(newBlockBytes, written);
                }
                removeMarker(orphanMarker(destination));
                verified.put(hash, length);
                if (verified.size() > 65536) verified.remove(verified.keySet().iterator().next());
            }
        }

        private void storeLocal(byte[] data, int offset, int length) throws IOException {
            Path destination = localBlock(stage, localSeq++);
            Path shard = destination.getParent();
            if (changedDirectories.add(shard)) {
                ensureDirectory(stage.resolve(LOCAL_BLOCKS));
                ensureDirectory(shard);
            }
            try (var target = ZstdRepository.newFile(destination);
                 var compressed = ZstdStreams.compressBlock(new BufferedOutputStream(target), level)) {
                compressed.write(data, offset, length);
            }
            ZstdRepository.force(destination);
            newBlockBytes = Math.addExact(newBlockBytes, regularSize(destination));
        }

        @Override public void commit() throws IOException { commit(() -> {}); }

        @Override
        public void commit(Repository.CommitGate gate) throws IOException {
            if (sealed || closed || failed) throw new IOException("v4 chunk writer cannot be committed");
            seal();
            if (regularSize(stage.resolve(MANIFEST)) > MAX_MANIFEST_BYTES)
                throw new IOException("chunk manifest exceeds its byte limit");
            ZstdRepository.force(stage.resolve(MANIFEST));
            ZstdRepository.force(stage.resolve(CHUNK_INDEX));
            if (!changedDirectories.isEmpty()) {
                for (var shard : changedDirectories) persistence.force(shard);
                if (policy.deduplication()) {
                    Path algDir = poolDir(root, policy.kind(), policy.hashAlgorithm(), policy.isolatePools());
                    persistence.force(algDir);
                    if (policy.isolatePools()) persistence.force(algDir.getParent());
                    persistence.force(root.resolve(OBJECTS_V4));
                } else {
                    persistence.force(stage.resolve(LOCAL_BLOCKS));
                }
            }
            publish.commit(ZstdRepository.hex(manifest.getMessageDigest()),
                ZstdRepository.hex(index.getMessageDigest()), newBlockBytes, () -> {
                    gate.enter();
                    boolean expectedJournal = journalUsable;
                    // Never replay a journal across publication or from crash recovery.
                    journalUsable = false;
                    boolean removed = Files.deleteIfExists(journal);
                    if (expectedJournal && !removed) throw new IOException("Block rollback journal disappeared before publication");
                    if (removed) persistence.force(stage);
                });
        }

        private void seal() throws IOException {
            if (sealed) return;
            sealed = true;
            try (manifest; index; var journalStream = (java.io.Closeable) this::closeJournal) {
                // 关闭以完成摘要计算
            }
        }

        private void closeJournal() throws IOException {
            if (journalOutput == null) return;
            try {
                journalOutput.close();
            } catch (IOException failure) {
                journalUsable = false;
                throw failure;
            } finally {
                journalOutput = null;
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try (var lease = (java.io.Closeable) release::run;
                 var discard = (java.io.Closeable) () -> {
                if (Files.exists(stage, LinkOption.NOFOLLOW_LINKS)) cleanup.discard();
            }; var rollback = (java.io.Closeable) () -> {
                if (journalUsable) {
                    journalUsable = false;
                    rollbackCreatedBlocks();
                }
            }) {
                verified.clear();
                seal();
            }
        }

        private void rollbackCreatedBlocks() throws IOException {
            var identity = new byte[policy.hashAlgorithm().digestBytes()];
            if (regularSize(journal) % identity.length != 0) throw new IOException("Incomplete block rollback journal");
            try (var input = new DigestInputStream(new BufferedInputStream(ZstdRepository.openFile(journal)),
                    ZstdRepository.sha256())) {
                byte[] scratch = new byte[8192];
                while (input.read(scratch) != -1) { /* verify the complete journal before unlinking */ }
                if (!MessageDigest.isEqual(journalDigest.digest(), input.getMessageDigest().digest()))
                    throw new IOException("Block rollback journal differs from the written records");
            }
            final LiveBlocks live;
            try {
                live = rollbackReferences.read();
            } catch (CollectionBudget exhausted) {
                // Closing the reference streams may also have failed. Preserve real I/O errors.
                if (exhausted.getSuppressed().length != 0) throw exhausted;
                LOG.log(System.Logger.Level.WARNING, "Immediate block rollback skipped: {0}. Leaving blocks for GC.",
                    exhausted.getMessage());
                return;
            } catch (IOException failure) {
                LOG.log(System.Logger.Level.WARNING, "Cannot prove rollback blocks are unreferenced; leaving them for GC", failure);
                throw failure;
            }
            var referenced = live.pool(poolKey(policy.kind(), policy.hashAlgorithm(), policy.isolatePools()));
            var touchedShards = new HashSet<Path>(); // At most 256 shared-pool shards per writer.
            try (var syncShards = (java.io.Closeable) () -> {
                for (var shard : touchedShards) persistence.force(shard);
            }; var records = new BufferedInputStream(ZstdRepository.openFile(journal))) {
                for (int count; (count = records.readNBytes(identity, 0, identity.length)) != 0;) {
                    if (count != identity.length) throw new IOException("Incomplete block rollback journal");
                    String hash = HexFormat.of().formatHex(identity);
                    if (referenced.contains(hash)) continue;
                    Path blockPath = objectV4(root, policy.kind(), policy.hashAlgorithm(), policy.isolatePools(), hash);
                    if (Files.deleteIfExists(blockPath)) touchedShards.add(blockPath.getParent());
                }
            }
        }
    }

    private static final class ChunkReaderV4 implements Repository.Reader {
        private final Path root;
        private final Path folder;
        private final Manifest.DedupHeader dedup;
        private final String manifestHash;
        private final String indexHash;
        private final DigestInputStream manifest;
        private final DigestInputStream index;
        private final Runnable release;
        private byte[] block;
        private final byte[] lenBuf = new byte[4];
        private final int hashBytes;
        private final int maxChunk;
        private final long maxCompressed;
        private final MessageDigest digest;
        private byte[] lastHash;
        private int lastLength;
        private long localSeq;
        private final LimitedInputStream.Budget stored;
        private final LimitedInputStream.Budget expanded;
        private long remaining;
        private boolean selected;
        private boolean open;
        private boolean ended;
        private boolean closed;

        ChunkReaderV4(Path root, Path folder, Manifest.DedupHeader dedup,
                      LimitedInputStream.Budget stored, LimitedInputStream.Budget expanded,
                      String manifestHash, String indexHash, DigestInputStream manifest,
                      DigestInputStream index, Runnable release) {
            this.root = root;
            this.folder = folder;
            this.dedup = dedup;
            this.stored = stored;
            this.expanded = expanded;
            this.manifestHash = manifestHash;
            this.indexHash = indexHash;
            this.manifest = manifest;
            this.index = index;
            this.release = release;
            this.maxChunk = dedup.effectiveMaxChunkBytes();
            this.block = new byte[0];
            this.hashBytes = dedup.hashAlgorithm().digestBytes();
            this.maxCompressed = maxCompressedLimit(maxChunk);
            this.digest = dedup.hashAlgorithm().newDigest();
        }

        @Override
        public Repository.Item next() throws IOException {
            if (closed || selected || open || remaining != 0) throw new IOException("finish the current chunk file first");
            if (ended) return null;
            var item = Manifest.readItem(manifest);
            if (item == null) {
                if (index.read() != -1 || !manifestHash.equals(ZstdRepository.hex(manifest.getMessageDigest())) ||
                    !indexHash.equals(ZstdRepository.hex(index.getMessageDigest())))
                    throw new IOException("v4 chunk index or manifest differs from its commit");
                ended = true;
                return null;
            }
            if (!item.entry().directory()) {
                selected = true;
                remaining = item.entry().size();
            }
            return item;
        }

        @Override
        public InputStream openContent() throws IOException {
            if (closed || !selected) throw new IOException("no chunk file is selected");
            selected = false;
            open = true;
            return new InputStream() {
                private final byte[] one = new byte[1];
                private int position;
                private int end;
                private boolean released;
                private boolean failed;

                @Override public int read() throws IOException {
                    return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
                }

                @Override public int read(byte[] output, int offset, int length) throws IOException {
                    java.util.Objects.checkFromIndexSize(offset, length, output.length);
                    if (released || closed || failed) throw new IOException("chunk content is unavailable");
                    if (length == 0) return 0;
                    if (remaining == 0) return -1;
                    try {
                        if (position == end) {
                            if (index.readNBytes(lenBuf, 0, 4) != 4) throw new IOException("truncated v4 chunk length");
                            int chunkLen = ByteBuffer.wrap(lenBuf).getInt();
                            if (chunkLen < 1 || chunkLen > maxChunk || chunkLen > remaining)
                                throw new IOException("invalid v4 chunk length");
                            byte[] hash = index.readNBytes(hashBytes);
                            if (hash.length != hashBytes) throw new IOException("truncated v4 chunk hash");
                            loadBlock(hash, chunkLen);
                            end = chunkLen;
                            position = 0;
                        }
                        int copied = Math.min(length, end - position);
                        expanded.consume(copied);
                        System.arraycopy(block, position, output, offset, copied);
                        position += copied;
                        remaining -= copied;
                        return copied;
                    } catch (IOException invalid) {
                        failed = true;
                        throw invalid;
                    }
                }

                @Override public void close() {
                    if (released) return;
                    released = true;
                    open = false;
                }
            };
        }

        private void loadBlock(byte[] hash, int length) throws IOException {
            if (length > block.length) block = new byte[length];
            if (dedup.deduplication()) {
                if (length == lastLength && Arrays.equals(hash, lastHash)) return;
                lastHash = null;
                var path = objectV4(root, dedup.kind(), dedup.hashAlgorithm(), dedup.isolatedPool(),
                    HexFormat.of().formatHex(hash));
                directory(root.resolve(OBJECTS_V4));
                if (dedup.isolatedPool()) directory(path.getParent().getParent().getParent());
                directory(path.getParent().getParent());
                directory(path.getParent());
                long compressed = regularSize(path);
                stored.consume(compressed);
                load(path, block, length, hash, compressed, digest, maxCompressed);
                lastHash = hash;
                lastLength = length;
            } else {
                // Local block numbers follow the order of chunk index records.
                var path = localBlock(folder, localSeq++);
                directory(folder.resolve(LOCAL_BLOCKS));
                directory(path.getParent());
                long compressed = regularSize(path);
                stored.consume(compressed);
                load(path, block, length, hash, compressed, digest, maxCompressed);
            }
        }

        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            try (manifest; index) {
                // 在释放存储库会话之前释放所有快照流
            } finally {
                release.run();
            }
        }
    }
}
