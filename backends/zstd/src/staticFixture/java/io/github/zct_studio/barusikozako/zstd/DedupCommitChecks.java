// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.zstd;

import io.github.zct_studio.barusikozako.backend.Entry;
import io.github.zct_studio.barusikozako.backend.Repository;
import io.github.zct_studio.barusikozako.backend.Snapshot;
import io.github.zct_studio.barusikozako.core.BackupEngine;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class DedupCommitChecks {
    private static final int CHUNK_BYTES = 4096;
    private static final int HALT = 87;
    private static final Instant TIME = Instant.parse("2026-12-02T00:00:00Z");
    private static final UUID ID = UUID.fromString("c32c82bc-5f50-4c44-acf7-38abb98c5279");
    private static final UUID OPERATION = UUID.fromString("0234a8de-14cc-40fa-b4da-1e0596c22528");
    private static final BackupEngine.Limits LIMITS = new BackupEngine.Limits(1 << 20, 1 << 20, 10);
    private static final Repository.CommitGate PROCEED = () -> {};

    private DedupCommitChecks() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            var work = Files.createTempDirectory("barusikozako-dedup-stress-");
            try {
                stress(work, Integer.parseInt(args[0]));
            } finally {
                try (var files = Files.walk(work)) {
                    for (var path : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
                }
            }
            return;
        }

        var root = Path.of(args[0]);
        boolean after = args[1].equals("after");
        require(Files.isRegularFile(root.resolve(".isolated-crash-fixture")), "wrong crash fixture");
        try (var repo = open(root, 0, path -> {
            if (after && path.getFileName().toString().equals("snapshots")) Runtime.getRuntime().halt(HALT);
        })) {
            save(repo, snapshot(ID), data(1), () -> {
                if (!after) Runtime.getRuntime().halt(HALT);
            });
        }
        throw new AssertionError("crash point not reached");
    }

    static void exercise(Path work) throws IOException {
        storageLimit(work);
        linkedStorageLimit(work);
        rollback(work);
        closeFaults(work);
        crashRecovery(work);
        System.out.println("Dedup storage boundaries, rollback faults, shared references and crash recovery passed.");
    }

    private static void storageLimit(Path work) throws IOException {
        var data = data(1);
        long exact;
        var reference = Files.createDirectory(work.resolve("cap-reference"));
        try (var repo = open(reference, 0, ignored -> {})) {
            save(repo, snapshot(ID), data, PROCEED);
            exact = persistedBytes(reference);
            require(exact > data.length / 32, "storage fixture did not write metadata");
        }

        for (long limit : new long[] { exact - 1, exact, exact + 1 }) {
            var root = Files.createDirectory(work.resolve("cap-" + limit));
            try (var repo = open(root, limit, ignored -> {})) {
                if (limit < exact) {
                    var rejected = expectFailure(() -> save(repo, snapshot(ID), data, PROCEED));
                    require(rejected.getMessage().contains("storage limit"), "unexpected rejection: " + rejected);
                    require(persistedBytes(root) == 0 && !repo.isCommitted(ID, OPERATION),
                        "rejected commit left persistent files");
                } else {
                    save(repo, snapshot(ID), data, PROCEED);
                    require(persistedBytes(root) == exact, "committed size differs from exact budget");
                    repo.recordStats(ID, Duration.ofMillis(Long.MAX_VALUE), Long.MAX_VALUE);
                    require(persistedBytes(root) == exact, "stats update grew beyond committed bytes");
                    require(new BackupEngine().verify(repo, ID, LIMITS).bytes() == data.length,
                        "capped backup does not verify");
                }
                require(!Files.exists(root.resolve("snapshots").resolve(ZstdRepository.directoryName(snapshot(ID)))
                    .resolve(ZstdChunks.ROLLBACK_LOG)), "rollback journal published with snapshot");
            }
        }
    }

    private static void linkedStorageLimit(Path work) throws IOException {
        var point = snapshot(UUID.randomUUID());
        long exact = 0;
        var old = data(1);
        var update = data(2);
        for (String test : List.of("reference", "over", "equal")) {
            var root = Files.createDirectory(work.resolve("linked-cap-" + test));
            try (var repo = open(root, 0, ignored -> {}, "FULL_FIXED_CHUNKS", null)) {
                save(repo, snapshot(ID), old, PROCEED);
            }
            long baselineBytes = persistedBytes(root);
            long cap = test.equals("reference") ? 0 : test.equals("over") ? exact - 1 : exact;
            try (var repo = open(root, cap, ignored -> {}, "DIFFERENTIAL_FIXED_CHUNKS", ID)) {
                if (test.equals("over")) {
                    var failure = expectFailure(() -> save(repo, point, update, PROCEED));
                    require(failure.getMessage().contains("storage limit") && persistedBytes(root) == baselineBytes,
                        "linked rejection changed the published baseline or left a new block");
                    require(new BackupEngine().verify(repo, ID, LIMITS).bytes() == old.length,
                        "storage limit rejection damaged the baseline");
                    continue;
                }
                save(repo, point, update, PROCEED);
                var folder = root.resolve("snapshots").resolve(ZstdRepository.directoryName(point));
                require(Files.isRegularFile(folder.resolve(ZstdOverlay.INHERITED))
                    && Files.isRegularFile(folder.resolve(ZstdOverlay.REMOVED)),
                    "fixture did not create linked snapshot sidecars");
                if (test.equals("reference")) exact = persistedBytes(root);
                else require(persistedBytes(root) == exact, "linked snapshot exceeded the combined cap");
                require(new BackupEngine().verify(repo, point.id(), LIMITS).bytes() == update.length,
                    "linked snapshot did not verify");
            }
        }
    }

    private static void rollback(Path work) throws IOException {
        var root = Files.createDirectory(work.resolve("journal-faults"));
        var first = data(1);
        var second = data(2);
        try (var repo = open(root, 0, ignored -> {})) {
            save(repo, snapshot(ID), first, PROCEED);
            long committed = persistedBytes(root);
            var next = snapshot(UUID.randomUUID());
            expectFailure(() -> {
                try (var writer = repo.prepare(next, OPERATION)) {
                    Files.createDirectory(journal(root));
                    add(writer, second);
                }
            });
            require(persistedBytes(root) == committed, "journal open failure published a shared block");

            expectFailure(() -> save(repo, next, concat(first, second, second), () -> {
                require(Files.size(journal(root)) == 32, "duplicate or pre-existing block was journaled");
                throw new IOException("injected cancellation");
            }));
            require(persistedBytes(root) == committed, "cancelled backup did not roll back exactly its new block");

            Path repaired;
            try (var files = Files.walk(root.resolve("blocks-v4"))) {
                repaired = files.filter(Files::isRegularFile).findFirst().orElseThrow();
            }
            Files.delete(repaired);
            expectFailure(() -> save(repo, next, concat(first, second), () -> { throw new IOException("injected cancellation"); }));
            require(Files.isRegularFile(repaired) && persistedBytes(root) == committed,
                "rollback removed a repaired block that was referenced by a committed snapshot");
            require(new BackupEngine().verify(repo, ID, LIMITS).bytes() == first.length, "repaired backup failed verification");

            var existingIndex = root.resolve("snapshots").resolve(ZstdRepository.directoryName(snapshot(ID)))
                .resolve(ZstdRepository.CHUNK_INDEX);
            var originalIndex = Files.readAllBytes(existingIndex);
            var badIndex = originalIndex.clone();
            badIndex[badIndex.length - 1] ^= 1;
            Files.write(existingIndex, badIndex);
            var unproven = expectFailure(() -> save(repo, next, second, () -> { throw new IOException("injected cancellation"); }));
            require(unproven.getSuppressed().length > 0 && persistedBytes(root) > committed,
                "rollback removed a block despite an invalid committed reference index");
            Files.write(existingIndex, originalIndex);
            require(repo.collectUnreferencedBlocks(100, 1 << 20, true, PROCEED) > 0
                && persistedBytes(root) == committed, "safe GC did not reclaim the orphan after reference index repair");

            var cancelled = expectFailure(() -> save(repo, next, second, () -> {
                Files.write(journal(root), new byte[32], StandardOpenOption.TRUNCATE_EXISTING);
                throw new IOException("injected journal corruption");
            }));
            require(Arrays.stream(cancelled.getSuppressed())
                .anyMatch(failure -> failure.getMessage().contains("rollback journal")), "invalid journal was not reported");
            require(persistedBytes(root) > committed, "a block was removed using an untrusted journal");
            var disabled = repo.collectUnreferencedBlocksResult(100, 1 << 20, false, PROCEED);
            require(disabled.status() == io.github.zct_studio.barusikozako.backend.ManagedRepository
                .BlockCollectionStatus.NOTHING_RECLAIMED && disabled.reclaimedBytes() == 0,
                "automatic collection must leave shared pools alone when one mode opts out");
            require(repo.collectUnreferencedBlocks(100, 1 << 20, true, PROCEED) > 0
                && persistedBytes(root) == committed, "safe GC did not reclaim the retained orphan");

            var missing = expectFailure(() -> save(repo, next, second, () -> Files.delete(journal(root))));
            require(missing.getMessage().contains("disappeared") && missing.getSuppressed().length == 0,
                "missing journal should abort publication without attempting a replay");
            require(!repo.isCommitted(next.id(), OPERATION) && persistedBytes(root) > committed,
                "missing journal must retain the unpublished block");
            require(repo.collectUnreferencedBlocks(100, 1 << 20, true, PROCEED) > 0
                && persistedBytes(root) == committed, "missing journal orphan was not safely collected");
        }
    }

    private static void closeFaults(Path work) throws IOException {
        for (var fault : List.of("manifest", "index", "both", "budget", "budget-cancel", "budget-suppressed", "cleanup")) {
            var root = Files.createDirectory(work.resolve("close-" + fault));
            var stage = Files.createDirectory(root.resolve("stage"));
            boolean[] released = {false};
            boolean budgetFault = fault.startsWith("budget");
            var writer = new ZstdChunks.ChunkWriterV4(root, stage, 1, ZstdMode.DedupPolicy.DEFAULT_FIXED,
                ignored -> {}, (manifest, index, bytes, gate) -> { throw new AssertionError("unexpected publication"); },
                () -> {
                    Files.delete(stage.resolve(ZstdChunks.ROLLBACK_LOG));
                    Files.delete(stage);
                    if (fault.equals("cleanup")) throw new IOException("discard");
                }, () -> released[0] = true, () -> {
                    var live = new ZstdChunks.LiveBlocks(0);
                    if (budgetFault) {
                        try {
                            live.mark(live.pool("fixture"), new byte[32]);
                        } catch (ZstdChunks.CollectionBudget exhausted) {
                            if (fault.equals("budget-suppressed")) exhausted.addSuppressed(new IOException("reference-close"));
                            throw exhausted;
                        }
                    }
                    return live;
                }, closeStream("manifest", !fault.equals("index") && !budgetFault),
                   closeStream("index", fault.equals("index") || fault.equals("both")));
            if (fault.equals("budget-cancel")) {
                var cancelled = expectFailure(() -> {
                    try (writer) {
                        add(writer, data(1));
                        throw new java.io.InterruptedIOException("cancelled");
                    }
                });
                require("cancelled".equals(cancelled.getMessage()) && cancelled.getSuppressed().length == 0,
                    "budget exhaustion added failure to normal cancellation");
            } else {
                try (writer) {
                    add(writer, data(1));
                    if (fault.equals("budget")) writer.close();
                    else {
                        var failure = expectFailure(writer::close);
                        if (fault.equals("budget-suppressed")) {
                            var suppressed = Arrays.stream(failure.getSuppressed()).map(Throwable::getMessage).toList();
                            require(suppressed.equals(List.of("reference-close")), "lost reference close I/O error");
                        } else {
                            String primary = fault.equals("both") || fault.equals("index") ? "index" : "manifest";
                            require(primary.equals(failure.getMessage()), "seal failure was replaced: " + failure);
                            var suppressed = Arrays.stream(failure.getSuppressed()).map(Throwable::getMessage).toList();
                            require(suppressed.equals(fault.equals("both") ? List.of("manifest")
                                : fault.equals("cleanup") ? List.of("discard") : List.of()), "wrong suppressed failures");
                        }
                    }
                }
            }
            require(released[0] && !Files.exists(stage), "writer retained its stage or lease");
            require((persistedBytes(root) > 0) == budgetFault, "unsafe or incomplete close rollback");
        }
    }

    private static java.security.DigestOutputStream closeStream(String name, boolean fail) {
        return new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), ZstdRepository.sha256()) {
            @Override public void close() throws IOException {
                super.close();
                if (fail) throw new IOException(name);
            }
        };
    }

    private static void crashRecovery(Path work) throws IOException {
        var java = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        for (var phase : List.of("before", "after")) {
            var root = Files.createDirectory(work.resolve("journal-halt-" + phase));
            Files.createFile(root.resolve(".isolated-crash-fixture"));
            var child = new ProcessBuilder(java.toString(), "-cp", System.getProperty("java.class.path"),
                DedupCommitChecks.class.getName(), root.toString(), phase).inheritIO().start();
            try {
                if (!child.waitFor(30, TimeUnit.SECONDS)) throw new IOException("publication crash fixture timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("publication crash fixture interrupted", interrupted);
            } finally {
                if (child.isAlive()) child.destroyForcibly();
            }
            require(child.exitValue() == HALT, "child did not halt at the intended point");
            try (var repo = open(root, 0, ignored -> {})) {
                try (var pending = Files.newDirectoryStream(root, ".pending-*")) {
                    require(!pending.iterator().hasNext(), "recovery left a pending journal");
                }
                if (phase.equals("after")) {
                    require(repo.isCommitted(ID, OPERATION)
                        && new BackupEngine().verify(repo, ID, LIMITS).bytes() == CHUNK_BYTES,
                        "published backup did not survive process termination");
                    require(repo.collectUnreferencedBlocks(100, 1 << 20, true, PROCEED) == 0,
                        "GC reclaimed a committed block after process termination");
                } else {
                    require(!repo.isCommitted(ID, OPERATION) && persistedBytes(root) > 0,
                        "abandoned stage must stay unpublished and leave blocks for safe GC");
                    require(repo.collectUnreferencedBlocks(100, 1 << 20, true, PROCEED) > 0
                        && persistedBytes(root) == 0, "GC did not safely reclaim crashed writer's blocks");
                }
            }
        }
    }

    private static void stress(Path root, int blocks) throws IOException {
        try (var repo = open(root, 0, ignored -> {})) {
            var failure = expectFailure(() -> {
                try (var writer = repo.prepare(snapshot(ID), OPERATION)) {
                    var stream = new InputStream() {
                        private int next;
                        @Override public int read(byte[] buffer, int offset, int length) {
                            if (next == blocks) return -1;
                            if (length != CHUNK_BYTES) throw new AssertionError("unexpected read size");
                            ByteBuffer.wrap(buffer, offset, length).putInt(next++);
                            return length;
                        }
                        @Override public int read() { return -1; }
                    };
                    writer.add(new Entry(List.of("stress"), false, (long) blocks * CHUNK_BYTES, TIME), stream);
                    writer.commit(() -> {
                        require(Files.size(journal(root)) == 32L * blocks, "journal did not contain every new block");
                        throw new IOException("injected cancellation");
                    });
                }
            });
            require(failure.getSuppressed().length == 0 && persistedBytes(root) == 0, "stress rollback did not finish");
        }
        System.out.println("Streaming rollback of " + blocks + " new blocks passed with heap limit "
            + Runtime.getRuntime().maxMemory() + " bytes.");
    }

    private static ZstdRepository open(Path root, long limit, ZstdRepository.DirectoryPersistence persistence)
        throws IOException {
        return open(root, limit, persistence, "FIXED_CHUNKS", null);
    }

    private static ZstdRepository open(Path root, long limit, ZstdRepository.DirectoryPersistence persistence,
                                       String operation, UUID baseline) throws IOException {
        var provider = new ZstdProvider();
        var settings = new LinkedHashMap<>(provider.defaults());
        settings.put("dedup.fixed-chunks.chunkSize", "4KiB");
        settings.put("dedup.fixed-chunks.storageLimitBytes", Long.toString(limit));
        settings.put("dedup.fixed-chunks.cleanUnreferenced", "false");
        settings.put("dedup.fixed-chunks.independentManifest", "false");
        return (ZstdRepository) provider.configure(settings).open(root, persistence::force, operation, baseline);
    }

    private static long persistedBytes(Path root) throws IOException {
        return ZstdChunks.directoryBytes(root.resolve("snapshots"), PROCEED)
            + ZstdChunks.directoryBytes(root.resolve("blocks-v4"), PROCEED);
    }

    private static Path journal(Path root) throws IOException {
        try (var pending = Files.newDirectoryStream(root, ".pending-*")) {
            return pending.iterator().next().resolve(ZstdChunks.ROLLBACK_LOG);
        }
    }

    private static Snapshot snapshot(UUID id) { return new Snapshot(id, TIME, "fixture"); }

    private static byte[] data(int marker) {
        var bytes = new byte[CHUNK_BYTES];
        new java.util.Random(marker).nextBytes(bytes);
        return bytes;
    }

    private static byte[] concat(byte[]... chunks) {
        var result = ByteBuffer.allocate(CHUNK_BYTES * chunks.length);
        for (var chunk : chunks) result.put(chunk);
        return result.array();
    }

    private static void add(Repository.Writer writer, byte[] bytes) throws IOException {
        writer.add(new Entry(List.of("data.bin"), false, bytes.length, TIME), new ByteArrayInputStream(bytes),
            () -> new ByteArrayInputStream(bytes));
    }

    private static void save(ZstdRepository repo, Snapshot snapshot, byte[] bytes, Repository.CommitGate gate)
        throws IOException {
        try (var writer = repo.prepare(snapshot, OPERATION)) {
            add(writer, bytes);
            writer.commit(gate);
        }
    }

    private static IOException expectFailure(Repository.CommitGate operation) throws IOException {
        try {
            operation.enter();
        } catch (IOException failure) {
            return failure;
        }
        throw new AssertionError("expected IOException");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
