// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.zstd;

import io.github.zct_studio.barusikozako.backend.Snapshot;
import io.github.zct_studio.barusikozako.core.BackupEngine;
import io.github.zct_studio.barusikozako.core.BackupExclusions;
import io.github.zct_studio.barusikozako.core.RestoreResult;
import io.github.zct_studio.barusikozako.core.StagedDirectoryView;
import io.github.zct_studio.barusikozako.platform.ReadView;
import io.github.zct_studio.barusikozako.platform.RestoreWindow;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;

public final class StaticRoundTrip {
    private static final BackupEngine.Limits LIMITS = new BackupEngine.Limits(8L << 20, 10L << 20, 100);

    public static void main(String[] args) throws IOException {
        if (args.length == 7 && args[0].equals("--halt-delta-publication")) {
            crashDelta(args);
            throw new AssertionError("the publication crash hook was not reached");
        }
        exerciseTarMetadataGuard();
        var work = Files.createTempDirectory("barusikozako-static-test-");
        try {
            exercise(work);
            exerciseExclusions(work);
            exerciseChunks(work);
            exerciseFileModes(work);
            exerciseChainLimit(work);
            exerciseEarlyRollover(work, "size", new ZstdRepository.Rollover(0, 75, 0), 2);
            exerciseEarlyRollover(work, "time", new ZstdRepository.Rollover(8, 0, 60), 61);
            exerciseModularConfigAndDedup(work);
            exerciseDifferentialRollover(work);
            exerciseBlockRetentionPools(work);
            DedupCommitChecks.exercise(work);
            exerciseLiveCopy(work);
            exerciseVerifiedCapture(work);
        } finally {
            try (var paths = Files.walk(work)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("Static Zstd backup, full verification, staged recovery and failure checks passed on Java "
                + Runtime.version().feature() + ".");
    }

    private static void exerciseExclusions(Path work) throws IOException {
        var game = Files.createDirectory(work.resolve("ignore-game"));
        var config = Files.createDirectories(game.resolve("config/barusikozako"));
        var world = Files.createDirectories(game.resolve("worlds/world"));
        var stages = Files.createDirectory(work.resolve("ignore-stages"));
        var repo = Files.createDirectory(work.resolve("ignore-repository"));
        Files.writeString(config.resolve("save.gitignore"), "*.log\n!keep.log\n!forced.tmp\ncache/\n!cache/keep\ndatapacks/\n");
        Files.writeString(world.resolve("forced.tmp"), "excluded by mod");
        int ignoredBytes = 2 * 1024 * 1024;
        Files.write(world.resolve("omit.log"), new byte[ignoredBytes]);
        Files.writeString(world.resolve("keep.log"), "included by world exception");
        Files.createDirectory(world.resolve("cache"));
        Files.writeString(world.resolve("cache/keep"), "excluded with its parent");
        Files.writeString(world.resolve("cache/local.gitignore"), "!keep\n");
        Files.createDirectory(world.resolve("datapacks"));
        Files.writeString(world.resolve("datapacks/local.gitignore"), "!keep-local.log\n");
        Files.writeString(world.resolve("datapacks/keep-local.log"), "nested override");
        Files.writeString(world.resolve("datapacks/omit-local.log"), "world rule still applies");
        Files.writeString(world.resolve("local.gitignore"), "!datapacks/\n");
        var dimension = Files.createDirectories(world.resolveSibling("world_nether").resolve("DIM-1"));
        Files.writeString(dimension.resolve("level.dat"), "separate dimension");
        var engine = new BackupEngine();
        for (boolean container : new boolean[] {false, true}) {
            var source = container ? world.getParent() : world;
            BackupExclusions rules;
            try (var registration = BackupExclusions.register("WORLD", "fixture.mod", "forced.tmp")) {
                rules = BackupExclusions.load(config, source, container);
            } catch (Exception failure) {
                throw new IOException(failure);
            }
            var point = new Snapshot(UUID.randomUUID(), Instant.now(), "ignore");
            var mode = container ? ZstdMode.ModeSpec.FULL : ZstdMode.ModeSpec.CDC;
            try (var repository = ZstdRepository.open(repo, ignored -> {}, new ZstdRepository.Compression(3, 1),
                    mode, null, ZstdMode.PolicySet.DEFAULT)) {
                var view = captureForBackup(source, stages, new StagedDirectoryView.CopyBudget(4L << 20, 100, 16));
                long capturedBytes = view.totalBytes();
                var notices = new java.util.ArrayList<String>();
                var progress = new java.util.ArrayList<Long>();
                var totals = new java.util.ArrayList<Long>();
                engine.backupWithProgress(view, repository, point, UUID.randomUUID(), LIMITS,
                        () -> {}, () -> {}, (bytes, total) -> {
                            progress.add(bytes);
                            totals.add(total.orElseThrow());
                        }, 0, rules, notices::addAll);
                var verified = engine.verify(repository, point.id(), LIMITS);
                require(verified.entries() == (container ? 10 : 7), "exclusions changed the expected snapshot entries");
                require(progress.size() >= 2 && progress.get(0) == 0 && progress.get(progress.size() - 1) == verified.bytes(),
                        "filtered logical bytes did not match completed progress");
                require(capturedBytes - verified.bytes() >= ignoredBytes
                        && totals.stream().allMatch(total -> total == verified.bytes()),
                        "excluded bytes were included in the reported progress total");
                require(notices.contains("mod fixture.mod [WORLD]: forced.tmp") &&
                                notices.contains(".worlds/world/datapacks/local.gitignore: !keep-local.log") &&
                                notices.stream().noneMatch(line -> line.contains("cache/local.gitignore")),
                        "missing expected rule sources in the notice");
                var archive = engine.prepareRestore(repository, point.id(), LIMITS, stages);
                require(Files.isRegularFile(archive.resolve(".worlds/world/keep.log")), "missing world archive namespace");
                var restored = Files.createTempDirectory(stages, "scoped-restore-");
                engine.readWorld(repository, point.id(), LIMITS, restored, "world", container);
                var data = container ? restored.resolve("world") : restored;
                require(Files.readString(data.resolve("keep.log")).equals("included by world exception"),
                        "re-included content did not survive restore");
                require(Files.readString(data.resolve("datapacks/keep-local.log")).equals("nested override"),
                        "nested rule failed to override ordinary global rules");
                require(Files.notExists(data.resolve("forced.tmp")) && Files.notExists(data.resolve("omit.log"))
                                && Files.notExists(data.resolve("cache")) && Files.notExists(data.resolve("datapacks/omit-local.log")),
                        "excluded data was restored");
                if (container) require(Files.readString(restored.resolve("world_nether/DIM-1/level.dat"))
                        .equals("separate dimension"), "separate dimension collided with another world");
                var target = Files.createDirectories(stages.resolve(container ? "restored-container" : "restored-one")
                        .resolve(container ? "worlds" : "world")).toRealPath();
                var original = container ? Files.createDirectory(target.resolve("world")) : target;
                Files.writeString(original.resolve("forced.tmp"), "retain in the original world");
                try (var window = new RestoreWindow() {
                    @Override public Path target() { return target; }
                    @Override public void requireExclusiveAccess() {}
                    @Override public void forceDirectory(Path directory) {}
                    @Override public void close() {}
                }) {
                    var result = engine.restoreWorld(repository, point.id(), UUID.randomUUID(), LIMITS, window, container,
                            stage -> require(Files.isRegularFile((container ? stage.resolve("world") : stage).resolve("keep.log")),
                                    "restore validation did not see the projected world path"));
                    require(result.status() == RestoreResult.Status.RESTORED, "namespaced restore did not commit");
                    var previous = result.previousWorld().orElseThrow();
                    if (container) previous = previous.resolve("world");
                    require(Files.readString(previous.resolve("forced.tmp")).equals("retain in the original world"),
                            "restore did not protect the excluded file in the original world");
                    require(Files.notExists(original.resolve("forced.tmp")), "excluded file leaked into the restored world");
                }
            }
        }
        Files.writeString(game.resolve(".pteroignore"), "worlds/world/ptero-omit.dat\n");
        Files.writeString(world.resolve(".gitignore"), "git-omit.dat\n");
        Files.writeString(world.resolve("ptero-omit.dat"), "excluded from the game root");
        Files.writeString(world.resolve("git-omit.dat"), "excluded by the nested .gitignore");
        for (boolean container : new boolean[] {false, true}) {
            var source = container ? world.getParent() : world;
            var rules = BackupExclusions.load(config, source, container, true, true, game);
            var point = new Snapshot(UUID.randomUUID(), Instant.now(), "ignore-switches");
            var notices = new java.util.ArrayList<String>();
            try (var repository = ZstdRepository.open(repo)) {
                var view = captureForBackup(source, stages, new StagedDirectoryView.CopyBudget(4L << 20, 100, 16));
                engine.backup(view, repository, point, UUID.randomUUID(), LIMITS,
                        () -> {}, () -> {}, ignored -> {}, 0, rules, notices::addAll);
                var archive = engine.prepareRestore(repository, point.id(), LIMITS, stages);
                require(Files.notExists(archive.resolve(".worlds/world/git-omit.dat")) &&
                                Files.notExists(archive.resolve(".worlds/world/ptero-omit.dat")),
                        "ignore switches did not exclude the expected entries");
                require(notices.contains(".worlds/world/.gitignore: git-omit.dat") &&
                                notices.contains("[.pteroignore]: worlds/world/ptero-omit.dat"),
                        "ignore switches were not reported as used rules");
            }
        }
        require(Files.isRegularFile(config.resolve("world.gitignore")) && Files.notExists(config.resolve("save.gitignore")),
                "old world rule file was not renamed");
        System.out.println("World namespaces, scoped rules, notifications and restored data verified.");
    }

    private static void exerciseLiveCopy(Path work) throws IOException {
        var source = Files.createDirectory(work.resolve("live-copy-source"));
        var stages = Files.createDirectory(work.resolve("live-copy-stages"));
        var file = source.resolve("region.mca");
        byte[] data = new byte[2 * 1024 * 1024];
        new Random(73).nextBytes(data);
        Files.write(file, data);
        var timestamp = Files.getLastModifiedTime(file);
        var changed = new java.util.concurrent.atomic.AtomicBoolean();
        var budget = new StagedDirectoryView.CopyBudget(8L << 20, 100, 32);
        try (var view = StagedDirectoryView.copyLiveForBackup(source, stages, budget, () -> {
            if (changed.get()) return;
            try (var candidates = Files.newDirectoryStream(stages, ".barusikozako-view-*")) {
                for (var stage : candidates) {
                    var partial = stage.resolve("region.mca");
                    if (Files.exists(partial) && Files.size(partial) > 0) {
                        try (var channel = java.nio.channels.FileChannel.open(file, StandardOpenOption.WRITE)) {
                            channel.write(java.nio.ByteBuffer.wrap(new byte[] { (byte) (data[0] ^ 1) }), 0);
                        }
                        Files.setLastModifiedTime(file, timestamp);
                        changed.set(true);
                        break;
                    }
                }
            }
        }, (input, target, length) -> false, 0, 2, 10, ignored -> true,
                io.github.zct_studio.barusikozako.backend.Consistency.STRICT); var session = view.openSession()) {
            require(changed.get(), "live copy fixture did not modify the source");
            require(session.next() != null, "live copy did not contain the file");
            try (var content = session.openContent()) {
                require(java.util.Arrays.equals(content.readAllBytes(), Files.readAllBytes(file)),
                        "live copy did not retry same-size, same-time modification");
            }
        }
        var armed = new java.util.concurrent.atomic.AtomicBoolean(true);
        var modifications = new java.util.concurrent.atomic.AtomicInteger();
        expectFailure(() -> StagedDirectoryView.copyLive(source, stages, budget, () -> {
            try (var candidates = Files.newDirectoryStream(stages, ".barusikozako-view-*")) {
                for (var stage : candidates) {
                    var partial = stage.resolve("region.mca");
                    if (!Files.exists(partial)) {
                        armed.set(true);
                    } else if (armed.get() && Files.size(partial) > 0) {
                        try (var channel = java.nio.channels.FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                            var first = java.nio.ByteBuffer.allocate(1);
                            channel.read(first, 0);
                            first.flip();
                            channel.write(java.nio.ByteBuffer.wrap(new byte[] { (byte) (first.get() ^ 1) }), 0);
                        }
                        Files.setLastModifiedTime(file, timestamp);
                        modifications.incrementAndGet();
                        armed.set(false);
                    }
                }
            }
        }, (input, target, length) -> false));
        require(modifications.get() == 3, "unstable file was not retried exactly three times");
        expectFailure(() -> StagedDirectoryView.copyLive(source, stages, budget, () -> {
            try (var candidates = Files.newDirectoryStream(stages, ".barusikozako-view-*")) {
                for (var stage : candidates) {
                    if (Files.exists(stage.resolve("region.mca")))
                        throw new InterruptedIOException("cancel live capture");
                }
            }
        }, (input, target, length) -> false));
        var corrupted = new java.util.concurrent.atomic.AtomicBoolean();
        expectFailure(() -> StagedDirectoryView.copyLive(source, stages, budget, () -> {
            if (corrupted.get()) return;
            try (var candidates = Files.newDirectoryStream(stages, ".barusikozako-view-*")) {
                for (var stage : candidates) {
                    var output = stage.resolve("region.mca");
                    if (!Files.exists(output) || Files.size(output) != data.length) continue;
                    // A source and its staged file can agree after changing independently of the copy.
                    byte changedByte = (byte) (Files.readAllBytes(file)[0] ^ 1);
                    for (var path : java.util.List.of(file, output)) {
                        try (var channel = java.nio.channels.FileChannel.open(path, StandardOpenOption.WRITE)) {
                            channel.write(java.nio.ByteBuffer.wrap(new byte[] { changedByte }), 0);
                        }
                    }
                    Files.setLastModifiedTime(file, timestamp);
                    corrupted.set(true);
                }
            }
        }, (input, target, length) -> false, 0, 0, 0, path -> true,
            io.github.zct_studio.barusikozako.backend.Consistency.RELAXED));
        require(corrupted.get(), "staged corruption fixture did not reach verification");
        var writeAttempt = new java.util.concurrent.atomic.AtomicBoolean();
        expectFailure(() -> StagedDirectoryView.copyLive(source, stages, budget, () -> {}, (input, target, length) -> {
            Files.writeString(target, "partial");
            writeAttempt.set(true);
            throw new java.nio.file.FileSystemException(target.toString(), null, "No space left on device");
        }));
        require(writeAttempt.get(), "space exhaustion fixture did not reach capture write");
        try (var candidates = Files.newDirectoryStream(stages, ".barusikozako-view-*")) {
            require(!candidates.iterator().hasNext(), "failed live copy left staging files");
        }
        System.out.println("Live copy retries changed content and cleans up after cancellation.");
    }

    private static void exerciseVerifiedCapture(Path work) throws IOException {
        var source = Files.createDirectory(work.resolve("verified-source"));
        var stages = Files.createDirectory(work.resolve("verified-stages"));
        var path = source.resolve("region.mca");
        byte[] initial = new byte[256 * 1024];
        new Random(31).nextBytes(initial);
        var budget = new StagedDirectoryView.CopyBudget(8L << 20, 100, 32);
        var engine = new BackupEngine();
        var epoch = Instant.parse("2026-01-01T00:00:00Z");
        for (var mode : java.util.List.of(ZstdMode.ModeSpec.FULL, ZstdMode.ModeSpec.INCREMENTAL,
                ZstdMode.ModeSpec.FIXED_CHUNKS, ZstdMode.ModeSpec.CDC, ZstdMode.ModeSpec.INCREMENTAL_CDC)) {
            var root = Files.createDirectory(work.resolve("verified-" + mode.layout()));
            Files.write(path, initial);
            Files.write(source.resolve("empty"), new byte[0]);
            try (var repository = ZstdRepository.open(root, ignored -> {}, new ZstdRepository.Compression(3, 1),
                    mode, null, ZstdMode.PolicySet.DEFAULT)) {
                for (int generation = 0; generation < 3; generation++) {
                    if (generation == 2) {
                        byte[] changed = initial.clone();
                        changed[13] ^= 1;
                        Files.write(path, changed);
                    }
                    var snapshot = new Snapshot(UUID.randomUUID(), epoch.plusSeconds(generation), "verified");
                    engine.backup(captureForBackup(source, stages, budget), repository, snapshot,
                        UUID.randomUUID(), LIMITS);
                    require(engine.verify(repository, snapshot.id(), LIMITS).bytes() == initial.length,
                        "verified capture did not round trip: " + mode);
                }

                for (boolean corruptSize : new boolean[] {false, true}) {
                    try (var view = captureForBackup(source, stages, budget)) {
                        Path staged;
                        try (var entries = Files.list(stages)) {
                            staged = entries.findFirst().orElseThrow().resolve("region.mca");
                        }
                        if (corruptSize) {
                            Files.write(staged, new byte[] { 1 }, StandardOpenOption.APPEND);
                        } else {
                            byte[] bad = Files.readAllBytes(staged);
                            bad[13] ^= 1;
                            Files.write(staged, bad);
                        }
                        var snapshot = new Snapshot(UUID.randomUUID(), epoch.plusSeconds(3), "verified");
                        expectFailure(() -> engine.backup(view, repository, snapshot, UUID.randomUUID(), LIMITS));
                        expectFailure(() -> engine.verify(repository, snapshot.id(), LIMITS));
                    }
                }
            }
        }

        // Excluded files still require independent verification before publication.
        var config = Files.createDirectory(work.resolve("verified-exclusion-config"));
        Files.writeString(config.resolve("world.gitignore"), "region.mca\n");
        var rules = BackupExclusions.load(config, source, false);
        var excluded = new Snapshot(UUID.randomUUID(), epoch, "excluded");
        try (var repository = ZstdRepository.open(Files.createDirectory(work.resolve("verified-excluded")));
             var view = captureForBackup(source, stages, budget)) {
            try (var entries = Files.list(stages)) {
                var file = entries.findFirst().orElseThrow().resolve("region.mca");
                Files.write(file, initial);
            }
            expectFailure(() -> engine.backup(view, repository, excluded, UUID.randomUUID(), LIMITS,
                () -> {}, () -> {}, ignored -> {}, 0, rules, ignored -> {}));
            expectFailure(() -> engine.verify(repository, excluded.id(), LIMITS));
        }

        var writes = new java.util.concurrent.atomic.AtomicInteger();
        var inheritWithoutRead = new java.util.concurrent.atomic.AtomicBoolean();
        var generic = new io.github.zct_studio.barusikozako.backend.Repository() {
            @Override public Writer prepare(Snapshot snapshot, UUID operation) {
                return new Writer() {
                    @Override public void add(io.github.zct_studio.barusikozako.backend.Entry entry, InputStream in)
                            throws IOException {
                        // A legacy backend can consume exactly the declared length without probing EOF.
                        if (!inheritWithoutRead.get())
                            require(in.readNBytes((int) entry.size()).length == entry.size(), "legacy backend short read");
                    }
                    @Override public void commit() { writes.incrementAndGet(); }
                    @Override public void close() {}
                };
            }
            @Override public Reader read(UUID snapshot, long budget) { throw new UnsupportedOperationException(); }
            @Override public void close() {}
        };
        var snapshot = new Snapshot(UUID.randomUUID(), epoch, "legacy-backend");
        engine.backup(captureForBackup(source, stages, budget), generic, snapshot, UUID.randomUUID(), LIMITS);
        require(writes.get() == 1, "legacy backend did not commit the verified input");
        inheritWithoutRead.set(true);
        engine.backup(captureForBackup(source, stages, budget), generic, snapshot, UUID.randomUUID(), LIMITS);
        require(writes.get() == 2, "legacy backend did not commit after independent staged verification");

        try (var view = captureForBackup(source, stages, budget)) {
            Path staged;
            try (var entries = Files.list(stages)) {
                staged = entries.findFirst().orElseThrow().resolve("region.mca");
            }
            // Keep content length and mtime, and modify on a separate thread after capture.
            var time = Files.getLastModifiedTime(staged);
            try {
                java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        Files.write(staged, initial);
                        Files.setLastModifiedTime(staged, time);
                    } catch (IOException failure) {
                        throw new java.io.UncheckedIOException(failure);
                    }
                }).join();
            } catch (java.util.concurrent.CompletionException failure) {
                throw new IOException("could not inject staged corruption", failure);
            }
            expectFailure(() -> engine.backup(view, generic, snapshot, UUID.randomUUID(), LIMITS));
        }
        require(writes.get() == 2, "legacy backend committed invalid content");
    }

    private static StagedDirectoryView captureForBackup(Path source, Path stages, StagedDirectoryView.CopyBudget budget)
            throws IOException {
        return StagedDirectoryView.copyLiveForBackup(source, stages, budget, () -> {}, (file, output, size) -> false,
            0, 0, 0, path -> true, io.github.zct_studio.barusikozako.backend.Consistency.STRICT);
    }

    private static void crashDelta(String[] args) throws IOException {
        var root = Path.of(args[1]);
        require(Files.isRegularFile(root.resolve(".isolated-crash-fixture")), "wrong crash fixture");
        var snapshot = new Snapshot(UUID.fromString(args[5]), Instant.now(), "delta");
        var stop = args[6];
        var compression = new ZstdRepository.Compression(3, 1);
        try (var repository = ZstdRepository.open(root, directory -> {
            var name = directory.getFileName().toString();
            if (stop.equals("before") && name.startsWith(".pending-") ||
                    stop.equals("after") && name.equals("snapshots")) Runtime.getRuntime().halt(86);
        }, compression, ZstdRepository.WriteMode.DIFFERENTIAL, UUID.fromString(args[4]))) {
            var view = StagedDirectoryView.copy(Path.of(args[2]), Path.of(args[3]),
                    new StagedDirectoryView.CopyBudget(8L << 20, 100, 32), () -> {});
            new BackupEngine().backup(view, repository, snapshot, UUID.randomUUID(), LIMITS);
        }
    }

    private static void exerciseDeltaPublicationCrash(Path root, Path source, Path stage, Snapshot full)
            throws IOException {
        Files.writeString(root.resolve(".isolated-crash-fixture"), "fixture");
        var engine = new BackupEngine();
        var javaExecutable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        for (String location : java.util.List.of("before", "after")) {
            UUID snapshot = UUID.randomUUID();
            var process = new ProcessBuilder(javaExecutable.toString(), "-cp", System.getProperty("java.class.path"),
                    StaticRoundTrip.class.getName(), "--halt-delta-publication", root.toString(), source.toString(),
                    stage.toString(), full.id().toString(), snapshot.toString(), location).inheritIO().start();
            try {
                if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new IOException("child publication crash timed out");
                }
            } catch (InterruptedException interrupted) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("publication crash fixture interrupted");
            }
            require(process.exitValue() == 86, "child did not halt at the intended boundary");
            try (var repository = ZstdRepository.open(root)) {
                require(engine.verify(repository, full.id(), LIMITS).entries() == 4, "process crash damaged full baseline");
                if (location.equals("before")) expectFailure(() -> engine.verify(repository, snapshot, LIMITS));
                else require(engine.verify(repository, snapshot, LIMITS).entries() == 3, "visible delta lost verified content");
                try (var files = Files.newDirectoryStream(root, ".pending-*")) {
                    require(!files.iterator().hasNext(), "crashed publication left a pending snapshot");
                }
            }
        }
        StagedDirectoryView.cleanupAbandoned(stage);
    }

    private static void exerciseEarlyRollover(Path work, String policy, ZstdRepository.Rollover rollover, int seconds)
            throws IOException {
        var root = Files.createDirectory(work.resolve(policy + "-rollover-repo"));
        var source = Files.createDirectory(work.resolve(policy + "-rollover-source"));
        var stage = Files.createDirectory(work.resolve(policy + "-rollover-stage"));
        var file = source.resolve("content");
        var engine = new BackupEngine();
        var epoch = Instant.parse("2026-01-01T00:00:00Z");
        var budget = new StagedDirectoryView.CopyBudget(8L << 20, 100, 32);
        try (var repository = ZstdRepository.open(root, ignored -> {}, new ZstdRepository.Compression(3, 1),
                ZstdRepository.WriteMode.INCREMENTAL, null, rollover)) {
            var random = new java.util.Random(42);
            for (int i = 0; i < 3; i++) {
                byte[] contents = new byte[32 * 1024];
                random.nextBytes(contents);
                Files.write(file, contents);
                var point = new Snapshot(UUID.randomUUID(), epoch.plusSeconds(i == 2 ? seconds : i), policy);
                engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository,
                        point, UUID.randomUUID(), LIMITS);
                var metadata = root.resolve("snapshots").resolve(ZstdRepository.directoryName(point)).resolve(ZstdOverlay.INHERITED);
                require(Files.exists(metadata) == (i == 1), "wrong archive type for " + policy + " rollover");
                require(engine.verify(repository, point.id(), LIMITS).bytes() == contents.length, "rollover verification failed");
            }
        }
    }

    private static void exerciseChainLimit(Path work) throws IOException {
        final int chainLimit = 8;
        var root = Files.createDirectory(work.resolve("chain-repository"));
        var source = Files.createDirectory(work.resolve("chain-world"));
        var stage = Files.createDirectory(work.resolve("chain-stage"));
        var file = Files.writeString(source.resolve("stable"), "0");
        var full = new Snapshot(UUID.randomUUID(), Instant.parse("2026-01-01T00:00:00Z"), "chain");
        var engine = new BackupEngine();
        var budget = new StagedDirectoryView.CopyBudget(8L << 20, 100, 32);
        try (var repository = ZstdRepository.open(root)) {
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository, full, UUID.randomUUID(), LIMITS);
        }
        var compression = new ZstdRepository.Compression(3, 1);
        try (var repository = ZstdRepository.open(root, ignored -> {}, compression, ZstdRepository.WriteMode.INCREMENTAL, null,
                new ZstdRepository.Rollover(chainLimit, 0, 0))) {
            for (int depth = 1; depth <= chainLimit; depth++) {
                Files.writeString(file, Integer.toString(depth));
                var snapshot = new Snapshot(UUID.randomUUID(), full.createdAt().plusSeconds(depth), full.source());
                engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository, snapshot,
                        UUID.randomUUID(), LIMITS);
                require(Files.isRegularFile(root.resolve("snapshots").resolve(ZstdRepository.directoryName(snapshot))
                        .resolve(ZstdOverlay.INHERITED)), "premature rollover at depth " + depth);
                require(engine.verify(repository, snapshot.id(), LIMITS).entries() == 1, "allowed chain depth did not verify");
            }
            var excess = new Snapshot(UUID.randomUUID(), full.createdAt().plusSeconds(chainLimit + 1L), full.source());
            var operation = UUID.randomUUID();
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository, excess,
                    operation, LIMITS);
            require(repository.isCommitted(excess.id(), operation), "independent checkpoint was not committed");
            require(!Files.exists(root.resolve("snapshots").resolve(ZstdRepository.directoryName(excess)).resolve(ZstdOverlay.INHERITED)),
                    "chain rollover wrote another delta");
            require(engine.verify(repository, excess.id(), LIMITS).entries() == 1, "checkpoint did not verify");
            var followup = new Snapshot(UUID.randomUUID(), excess.createdAt().plusSeconds(1), full.source());
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository, followup,
                    UUID.randomUUID(), LIMITS);
            require(Files.isRegularFile(root.resolve("snapshots").resolve(ZstdRepository.directoryName(followup)).resolve(ZstdOverlay.INHERITED)),
                    "incremental backup did not resume after rollover");
            require(engine.verify(repository, followup.id(), LIMITS).entries() == 1, "new chain did not verify");
        }
    }

    private static void exerciseFileModes(Path work) throws IOException {
        var repositoryPath = Files.createDirectory(work.resolve("delta-repository"));
        var source = Files.createDirectory(work.resolve("delta-source"));
        var stage = Files.createDirectory(work.resolve("delta-stage"));
        var dir = Files.createDirectories(source.resolve("region"));
        var retained = Files.writeString(dir.resolve("retained.mca"), "unchanged");
        var change = Files.writeString(dir.resolve("edit.mca"), "AAAA");
        var initialTime = Files.getLastModifiedTime(change);
        Files.writeString(dir.resolve("removed.mca"), "gone");
        var full = new Snapshot(UUID.randomUUID(), Instant.parse("2026-01-01T00:00:00Z"), "delta");
        var first = new Snapshot(UUID.randomUUID(), full.createdAt().plusSeconds(1), full.source());
        var second = new Snapshot(UUID.randomUUID(), full.createdAt().plusSeconds(2), full.source());
        var differential = new Snapshot(UUID.randomUUID(), full.createdAt().plusSeconds(3), full.source());
        var engine = new BackupEngine();
        var budget = new StagedDirectoryView.CopyBudget(8L << 20, 100, 32);
        var compression = new ZstdRepository.Compression(3, 1);
        try (var repository = ZstdRepository.open(repositoryPath)) {
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository, full, UUID.randomUUID(), LIMITS);
        }
        Files.writeString(change, "BBBB");
        Files.setLastModifiedTime(change, initialTime);
        Files.delete(dir.resolve("removed.mca"));
        try (var repository = ZstdRepository.open(repositoryPath, ignored -> {}, compression, ZstdRepository.WriteMode.INCREMENTAL, null,
                new ZstdRepository.Rollover(8, 0, 0))) {
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository, first, UUID.randomUUID(), LIMITS);
            Files.writeString(change, "CCCC");
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository, second, UUID.randomUUID(), LIMITS);
        }
        try (var repository = ZstdRepository.open(repositoryPath, ignored -> {}, compression,
                ZstdRepository.WriteMode.DIFFERENTIAL, full.id())) {
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository, differential,
                    UUID.randomUUID(), LIMITS);
            var rejected = new Snapshot(UUID.randomUUID(), differential.createdAt().plusSeconds(1), full.source());
            expectFailure(() -> engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repository,
                    rejected, UUID.randomUUID(), LIMITS, () -> {}, () -> { throw new IOException("injected cancellation"); }));
            expectFailure(() -> engine.verify(repository, rejected.id(), LIMITS));
        }
        var noSpace = new Snapshot(UUID.randomUUID(), differential.createdAt().plusSeconds(1), full.source());
        try (var repository = ZstdRepository.open(repositoryPath, directory -> {
            if (directory.getFileName().toString().startsWith(".pending-"))
                throw new java.nio.file.FileSystemException(directory.toString(), null, "injected ENOSPC before publication");
        }, compression, ZstdRepository.WriteMode.DIFFERENTIAL, full.id())) {
            expectFailure(() -> engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}),
                    repository, noSpace, UUID.randomUUID(), LIMITS));
            expectFailure(() -> engine.verify(repository, noSpace.id(), LIMITS));
            require(engine.verify(repository, differential.id(), LIMITS).entries() == 3, "disk fault damaged prior delta");
        }
        try (var repository = ZstdRepository.open(repositoryPath)) {
            require(repository.snapshots(Optional.empty(), 8, 1 << 20).entries().size() == 4, "deltas were not listed");
            for (var point : java.util.List.of(first, second, differential)) {
                require(engine.verify(repository, point.id(), LIMITS).entries() == 3, "wrong logical delta entry count");
                var restored = engine.prepareRestore(repository, point.id(), LIMITS, stage);
                require(Files.mismatch(retained, restored.resolve("region/retained.mca")) == -1, "inherited file changed");
                require(Files.readString(restored.resolve("region/edit.mca")).equals(point == first ? "BBBB" : "CCCC"),
                        "same-length file change was missed");
                require(Files.notExists(restored.resolve("region/removed.mca")), "removed entry returned");
                var container = repositoryPath.resolve("snapshots").resolve(ZstdRepository.directoryName(point));
                require(!Files.readString(container.resolve("manifest.jsonl")).contains("retained.mca"),
                        "unchanged file was added to delta payload");
            }
            expectFailure(() -> repository.deleteIndependentSnapshot(full.id(), () -> {}));
            expectFailure(() -> repository.deleteIndependentSnapshot(first.id(), () -> {}));
            var rebuilt = new Snapshot(UUID.randomUUID(), differential.createdAt().plusSeconds(2), full.source());
            repository.rebuild(second.id(), rebuilt, UUID.randomUUID(), new io.github.zct_studio.barusikozako.backend.Repository.Preparation(
                    LIMITS.contentBytes(), LIMITS.archiveBytes(), LIMITS.entries(), () -> {}), () -> {});
            repository.deleteIndependentSnapshot(second.id(), () -> {});
            repository.deleteIndependentSnapshot(first.id(), () -> {});
            repository.collectUnreferencedBlocks(100, 1 << 20, () -> {});
            require(engine.verify(repository, differential.id(), LIMITS).entries() == 3, "differential lost an independent point");
            var standalone = engine.prepareRestore(repository, rebuilt.id(), LIMITS, stage);
            require(Files.readString(standalone.resolve("region/edit.mca")).equals("CCCC"), "rebuilt point depended on deleted delta");
        }
        exerciseDeltaPublicationCrash(repositoryPath, source, stage, full);
        var reference = repositoryPath.resolve("snapshots").resolve(ZstdRepository.directoryName(differential)).resolve("inherited.jsonl");
        byte[] validReference = Files.readAllBytes(reference);
        Files.writeString(reference, "\n", StandardOpenOption.APPEND);
        try (var repository = ZstdRepository.open(repositoryPath)) {
            expectFailure(() -> engine.verify(repository, differential.id(), LIMITS));
            expectFailure(() -> repository.collectUnreferencedBlocks(100, 1 << 20, () -> {}));
            expectFailure(() -> repository.deleteSnapshotFamilies(java.util.List.of(full.id()), true, ignored -> {}, () -> {}, () -> {}));
            Files.write(reference, validReference);
            var oldest = repository.oldestFullBackups(1, true, 1 << 20);
            require(oldest.equals(java.util.List.of(full.id())), "retention selected the wrong full backup");
            expectFailure(() -> repository.deleteSnapshotFamilies(oldest, true, id -> {
                if (id.equals(differential.id())) throw new IOException("queued rollback");
            }, () -> {}, () -> {}));
            engine.verify(repository, full.id(), LIMITS);
            engine.verify(repository, differential.id(), LIMITS);
            require(repository.deleteSnapshotFamilies(oldest, true, ignored -> {}, () -> {}, () -> {}) == 3,
                "cleanup did not remove the full backup, differential and committed crash-fixture increment");
            var remaining = repository.snapshots(Optional.empty(), 8, 1 << 20).entries();
            require(remaining.size() == 1, "cleanup affected an unrelated backup");
            require(engine.verify(repository, remaining.get(0).id(), LIMITS).entries() == 3,
                "remaining full backup no longer verifies");
        }
        System.out.println("File delta, differential, same-length changes, removals and protected lineage passed.");
    }

    private static void exerciseChunks(Path work) throws IOException {
        Path repositoryPath = Files.createDirectory(work.resolve("chunk-repository"));
        Path source = Files.createDirectory(work.resolve("chunk-source"));
        Path staging = Files.createDirectory(work.resolve("chunk-staging"));
        byte[] original = new byte[192 * 1024 + 31];
        new Random(263).nextBytes(original);
        Path file = Files.write(source.resolve("region.mca"), original);
        Files.write(source.resolve("duplicate.mca"), original);
        Files.createFile(source.resolve("empty-file"));
        var first = new Snapshot(UUID.randomUUID(), Instant.now(), "chunk-fixture");
        var second = new Snapshot(UUID.randomUUID(), first.createdAt().plusSeconds(1), first.source());
        var full = new Snapshot(UUID.randomUUID(), first.createdAt().minusSeconds(1), first.source());
        var engine = new BackupEngine();
        var budget = new StagedDirectoryView.CopyBudget(8L << 20, 100, 32);
        var compression = new ZstdRepository.Compression(3, 1);
        var mode = ZstdRepository.WriteMode.EXPERIMENTAL_FIXED_CHUNKS;
        try (var repository = ZstdRepository.open(repositoryPath)) {
            engine.backup(StagedDirectoryView.copy(source, staging, budget, () -> {}), repository, full, UUID.randomUUID(), LIMITS);
        }
        try (var repository = ZstdRepository.open(repositoryPath, ignored -> {}, compression, mode)) {
            engine.backup(captureForBackup(source, staging, budget), repository, first, UUID.randomUUID(), LIMITS);
            require(blocks(repositoryPath).size() == 4, "equal files did not reuse their four chunks");
            byte[] changed = original.clone();
            changed[100] ^= 1;
            Files.write(file, changed);
            Files.delete(source.resolve("duplicate.mca"));
            engine.backup(StagedDirectoryView.copy(source, staging, budget, () -> {}), repository, second, UUID.randomUUID(), LIMITS);
            require(blocks(repositoryPath).size() == 5, "changed file stored more than one new chunk");
            require(repository.snapshots(Optional.empty(), 4, 1 << 20).entries().size() == 3, "mixed snapshots not listed");
            require(engine.verify(repository, first.id(), LIMITS).entries() == 3, "base verification failed");
            require(engine.verify(repository, second.id(), LIMITS).entries() == 2, "latest verification failed");
            Path restored = engine.prepareRestore(repository, second.id(), LIMITS, staging);
            require(Files.mismatch(file, restored.resolve("region.mca")) == -1, "chunk restore did not preserve bytes");
            require(Files.notExists(restored.resolve("duplicate.mca")), "removed file returned");

            var refused = new Snapshot(UUID.randomUUID(), second.createdAt().plusSeconds(1), first.source());
            changed[70_000] ^= 1;
            Files.write(file, changed);
            expectFailure(() -> engine.backup(StagedDirectoryView.copy(source, staging, budget, () -> {}), repository,
                    refused, UUID.randomUUID(), LIMITS, () -> {}, () -> { throw new IOException("commit denied"); }));
            require(blocks(repositoryPath).size() == 6, "failure injection did not leave a collectible orphan");
            expectFailure(() -> engine.verify(repository, refused.id(), LIMITS));
            Path index = repositoryPath.resolve("snapshots").resolve(ZstdRepository.directoryName(second)).resolve("chunks.idx");
            byte[] validIndex = Files.readAllBytes(index);
            byte[] invalidIndex = validIndex.clone();
            invalidIndex[0] ^= 1;
            Files.write(index, invalidIndex);
            expectFailure(() -> repository.collectUnreferencedBlocks(100, 1 << 20, () -> {}));
            require(blocks(repositoryPath).size() == 6, "invalid mark phase reclaimed blocks");
            Files.write(index, validIndex);
            require(repository.collectUnreferencedBlocks(1, 1 << 20, () -> {}) == 0,
                "legacy collection must skip an exhausted unique block budget");
            require(blocks(repositoryPath).size() == 6, "incomplete mark phase reclaimed blocks");
            repository.deleteIndependentSnapshot(first.id(), () -> {});
            expectFailure(() -> repository.collectUnreferencedBlocks(100, 1 << 20, () -> {
                if (blocks(repositoryPath).size() < 6) throw new InterruptedIOException("interrupt after first orphan unlink");
            }));
            require(blocks(repositoryPath).size() == 5, "GC interruption did not leave one orphan for later cleanup");
            require(engine.verify(repository, second.id(), LIMITS).bytes() == original.length, "interrupted GC damaged a live point");
            require(repository.collectUnreferencedBlocks(100, 1 << 20, () -> {}) > 0, "remaining orphan not reclaimed");
            require(blocks(repositoryPath).size() == 4, "reclaim did not preserve exactly the live chunks");
        }
        // 默认打开仍然读取分块点并保持其正常写入器格式 1
        try (var repository = ZstdRepository.open(repositoryPath)) {
            require(engine.verify(repository, second.id(), LIMITS).bytes() == original.length, "delete damaged surviving snapshot");
            require(engine.verify(repository, full.id(), LIMITS).bytes() == original.length * 2L, "chunk activity damaged full TAR");
            expectFailure(() -> engine.verify(repository, first.id(), LIMITS));
            Path target = blocks(repositoryPath).get(0);
            byte[] block = Files.readAllBytes(target);
            Files.write(target, new byte[] {1, 2, 3});
            expectFailure(() -> engine.verify(repository, second.id(), LIMITS));
            Files.write(target, block);
            require(engine.verify(repository, second.id(), LIMITS).bytes() == original.length, "repair did not re-enable verification");
        }
        boolean[] entered = {false};
        try (var repository = ZstdRepository.open(repositoryPath, directory -> {
            if (entered[0] && directory.getFileName().toString().equals("snapshots"))
                throw new IOException("injected directory force failure after removal");
        })) {
            try {
                repository.deleteIndependentSnapshot(full.id(), () -> entered[0] = true);
                throw new AssertionError("removal durability failure was reported as success");
            } catch (ZstdRepository.DeletionUncertain expected) {
                // 维护人员必须在回收之前解决发布持久性问题
            }
        }
        Path tombstone = repositoryPath.resolve(".deleted-" + full.id());
        try (var repository = ZstdRepository.open(repositoryPath)) {
            require(Files.isRegularFile(tombstone.resolve("data.tar.zst")), "query open destroyed an uncertain removal");
            expectFailure(() -> repository.prepare(full, UUID.randomUUID()));
            require(engine.verify(repository, second.id(), LIMITS).bytes() == original.length, "removal failure damaged another point");
        }
        try (var repository = ZstdRepository.open(repositoryPath, ignored -> {})) {
            repository.collectUnreferencedBlocks(100, 1 << 20, () -> {});
            require(Files.notExists(tombstone), "maintenance did not clean the reconciled removal");
            require(engine.verify(repository, second.id(), LIMITS).bytes() == original.length, "reconciled removal lost live blocks");
        }
        System.out.println("Experimental chunk sharing, complete verification, restore, cancellation and collection checks passed.");
    }

    private static java.util.List<Path> blocks(Path repository) throws IOException {
        try (var files = Files.walk(repository.resolve("blocks-v2"))) {
            return files.filter(Files::isRegularFile).toList();
        }
    }

    private static void exerciseTarMetadataGuard() throws IOException {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var archive = new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(bytes, "UTF-8")) {
            var entry = new org.apache.commons.compress.archivers.tar.TarArchiveEntry("regular.txt");
            entry.addPaxHeader("comment", "field outside the snapshot TAR profile");
            archive.putArchiveEntry(entry);
            archive.closeArchiveEntry();
        }
        try (var guarded = new GuardedTarInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
            expectFailure(guarded::getNextEntry);
        }
    }

    private static void exercise(Path work) throws IOException {
        var source = Files.createDirectory(work.resolve("source"));
        var directory = Files.createDirectory(source.resolve("世界"));
        Files.createDirectory(source.resolve("empty-directory"));
        Files.createFile(source.resolve("empty-file"));
        var file = directory.resolve("区".repeat(42) + ".bin");
        var content = new byte[(1 << 20) + 31];
        new Random(42).nextBytes(content);
        Files.write(file, content);
        var snapshots = Files.createDirectory(work.resolve("repository"));
        var restoreParent = Files.createDirectory(work.resolve("restore"));
        var deadCapture = Files.createDirectory(restoreParent.resolve(".barusikozako-view-1"));
        Files.writeString(deadCapture.resolve("partial"), "abandoned capture");
        StagedDirectoryView.cleanupAbandoned(restoreParent);
        require(countChildren(restoreParent) == 0, "exclusive staging recovery did not remove the abandoned capture");
        interruptStagedCopy(source, restoreParent, file, content);
        var snapshot = new Snapshot(UUID.randomUUID(), Instant.parse("2026-01-01T00:00:00Z"), "static-fixture",
                Optional.of(new Snapshot.Trigger("test-integration", "before edit", java.util.Map.of("area", "overworld"))));
        var operation = UUID.randomUUID();
        var engine = new BackupEngine();
        try (var repository = ZstdRepository.open(snapshots)) {
            expectFailure(() -> {
                try (var second = ZstdRepository.open(snapshots)) {
                    throw new AssertionError("a second repository lock was acquired");
                }
            });
            Files.writeString(source.resolve("session.lock"), "fixture world lock");
            var staged = StagedDirectoryView.copy(source, restoreParent,
                    new StagedDirectoryView.CopyBudget(8L << 20, 100, 32), () -> {});
            Files.writeString(file, "live source changed after copy");
            engine.backup(staged, repository, snapshot, operation, LIMITS);
            Files.write(file, content);
            Files.delete(source.resolve("session.lock"));
            require(countChildren(restoreParent) == 0, "staged view leaked after backup");
            expectFailure(() -> engine.backup(new FixtureView(source, false), repository, snapshot,
                    UUID.randomUUID(), LIMITS));
            var interrupted = new Snapshot(UUID.randomUUID(), snapshot.createdAt(), snapshot.source());
            var interruptedOperation = UUID.randomUUID();
            expectFailure(() -> engine.backup(new FixtureView(source, true), repository, interrupted,
                    interruptedOperation, LIMITS));
            require(!repository.isCommitted(interrupted.id(), interruptedOperation), "partial write was committed");
            require(countChildren(snapshots) == 2, "partial write leaked a staging directory");
            var denied = new Snapshot(UUID.randomUUID(), snapshot.createdAt(), snapshot.source());
            var deniedOperation = UUID.randomUUID();
            expectFailure(() -> engine.backup(new FixtureView(source, false), repository, denied, deniedOperation,
                    LIMITS, () -> {}, () -> { throw new IOException("commit forbidden"); }));
            require(!repository.isCommitted(denied.id(), deniedOperation), "denied operation published a snapshot");
            require(countChildren(snapshots) == 2, "denied operation leaked staging");
            var older = new Snapshot(UUID.randomUUID(), snapshot.createdAt().minusSeconds(60), snapshot.source());
            engine.backup(new FixtureView(source, false), repository, older, UUID.randomUUID(), LIMITS);
            var firstPage = repository.snapshots(Optional.empty(), 1, 1 << 20);
            var secondPage = repository.snapshots(firstPage.next(), 1, 1 << 20);
            require(firstPage.entries().size() == 1 && firstPage.next().isPresent() &&
                    secondPage.entries().size() == 1 && secondPage.next().isEmpty() &&
                    !firstPage.entries().equals(secondPage.entries()), "committed snapshot pages are inconsistent");
            require(firstPage.entries().stream().anyMatch(entry -> entry.id().equals(snapshot.id())) ||
                    secondPage.entries().stream().anyMatch(entry -> entry.id().equals(snapshot.id())),
                    "history lost original snapshot metadata");
        }
        exerciseUncertainPublication(work, source);
        var published = snapshots.resolve("snapshots").resolve(ZstdRepository.directoryName(snapshot));
        var abandoned = Files.createDirectory(snapshots.resolve(".pending-" + UUID.randomUUID() + "-1"));
        Files.writeString(abandoned.resolve("manifest.jsonl"), "interrupted stage");
        try (var repository = ZstdRepository.open(snapshots)) {
            require(!Files.exists(abandoned), "exclusive reopen did not clear an abandoned pending backup");
            require(repository.isCommitted(snapshot.id(), operation), "published commit was not found on reopen");
            var verified = engine.verify(repository, snapshot.id(), LIMITS);
            require(verified.entries() == 4 && verified.bytes() == content.length, "unexpected verification counts");
            var output = engine.prepareRestore(repository, snapshot.id(), LIMITS, restoreParent);
            require(Files.mismatch(file, output.resolve(source.relativize(file))) == -1, "restored content differs");
            require(Files.isDirectory(output.resolve("empty-directory")), "empty directory was lost");
            require(Files.size(output.resolve("empty-file")) == 0, "empty file was lost");
            exerciseSwitch(engine, repository, snapshot, work, file, source.relativize(file));

            expectFailure(() -> engine.prepareRestore(repository, snapshot.id(),
                    new BackupEngine.Limits(32, LIMITS.archiveBytes(), LIMITS.entries()), restoreParent));
            require(countChildren(restoreParent) == 1, "failed budget check leaked a stage");
            var manifest = published.resolve("manifest.jsonl");
            var original = Files.readAllBytes(manifest);
            byte[] changed = new byte[original.length + 1];
            changed[0] = ' ';
            System.arraycopy(original, 0, changed, 1, original.length);
            Files.write(manifest, changed);
            expectFailure(() -> engine.prepareRestore(repository, snapshot.id(), LIMITS, restoreParent));
            require(countChildren(restoreParent) == 1, "failed manifest check leaked a stage");
            Files.write(manifest, original);

            Files.write(published.resolve("data.tar.zst"), new byte[] {42}, StandardOpenOption.APPEND);
            expectFailure(() -> engine.verify(repository, snapshot.id(), LIMITS));
            require(Files.mismatch(file, output.resolve(source.relativize(file))) == -1,
                    "failed verification altered an earlier output");
        }
    }

    private static void interruptStagedCopy(Path source, Path staging, Path file, byte[] content) throws IOException {
        try (var unexpected = StagedDirectoryView.copy(source, staging, new StagedDirectoryView.CopyBudget(8L << 20, 100, 32),
                () -> {
                    try (var candidates = Files.newDirectoryStream(staging)) {
                        for (var stage : candidates) {
                            var target = stage.resolve(source.relativize(file));
                            if (Files.isRegularFile(target)) {
                                long written = Files.size(target);
                                if (written > 0 && written < content.length) throw new InterruptedIOException("fixture cancelled a partial copy");
                            }
                        }
                    }
                })) {
            throw new AssertionError("the checkpoint did not stop a partial staged copy");
        } catch (InterruptedIOException stopped) {
            require(countChildren(staging) == 0, "partial copy remained after cancellation");
            require(java.util.Arrays.equals(content, Files.readAllBytes(file)), "partial stage cleanup modified the source");
        }
    }

    private static void exerciseUncertainPublication(Path work, Path source) throws IOException {
        var path = Files.createDirectory(work.resolve("publication-durability"));
        var snapshot = new Snapshot(UUID.randomUUID(), Instant.now(), "durability-fixture");
        var operation = UUID.randomUUID();
        try (var repository = ZstdRepository.open(path, directory -> {
            if (directory.getFileName().toString().equals("snapshots")) throw new IOException("directory flush failed");
        })) {
            var engine = new BackupEngine();
            try {
                engine.backup(new FixtureView(source, false), repository, snapshot, operation, LIMITS);
                throw new AssertionError("post-move flush failure was reported as a confirmed commit");
            } catch (ZstdRepository.PublicationUncertain expected) {
                require(repository.isCommitted(snapshot.id(), operation), "the visible record could not be reconciled");
                require(engine.verify(repository, snapshot.id(), LIMITS).entries() == 4,
                        "post-move flush failure altered the published data");
            }
        }
    }

    private static void exerciseSwitch(BackupEngine engine, ZstdRepository repository, Snapshot snapshot, Path work,
                                       Path sourceFile, Path relativeFile) throws IOException {
        var exclusiveTestRoot = Files.createDirectory(work.resolve("controlled-world-parent")).toRealPath();
        var world = Files.createDirectory(exclusiveTestRoot.resolve("world"));
        Files.writeString(world.resolve("old-marker"), "original");
        try (var window = new RestoreWindow() {
            @Override
            public Path target() {
                return world;
            }

            @Override
            public void requireExclusiveAccess() {
                // 该装置拥有临时父级并且没有竞争的世界加载器
            }

            @Override
            public void close() {}
        }) {
            RestoreResult outcome;
            try {
                outcome = engine.restore(repository, snapshot.id(), UUID.randomUUID(), LIMITS, window);
            } catch (IOException unavailable) {
                if (!unavailable.getMessage().startsWith("filesystem cannot confirm directory persistence: " +
                        exclusiveTestRoot)) throw unavailable;
                require(Files.readString(world.resolve("old-marker")).equals("original"),
                        "unsupported filesystem changed the original world");
                require(countChildren(exclusiveTestRoot) == 1, "unsupported filesystem opened a restore transaction");
                System.out.println("Static Zstd switch refused before any modification: directory persistence unavailable.");
                return;
            }
            require(outcome.status() == RestoreResult.Status.RESTORED, "verified world was not installed");
            require(Files.mismatch(sourceFile, world.resolve(relativeFile)) == -1, "installed world bytes differ");
            require(Files.readString(outcome.previousWorld().orElseThrow().resolve("old-marker")).equals("original"),
                    "restore discarded the original world");
            require(engine.recoverRestore(window).status() == RestoreResult.Status.NO_PENDING_RESTORE,
                    "completed restore remains pending");
            System.out.println("Static Zstd archive verified and installed; previous world retained.");
        }
    }

    private static long countChildren(Path root) throws IOException {
        try (var paths = Files.list(root)) {
            return paths.count();
        }
    }

    private static void expectFailure(Checked operation) throws IOException {
        try {
            operation.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("operation unexpectedly succeeded");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface Checked {
        void run() throws IOException;
    }

    private record FixtureView(Path root, boolean wrongLength) implements ReadView {
        @Override
        public Session openSession() throws IOException {
            try (var paths = Files.walk(root)) {
                var files = paths.filter(path -> !path.equals(root)).sorted().toList().iterator();
                return new Session() {
                    private Path current;

                    @Override
                    public Item next() throws IOException {
                        if (!files.hasNext()) return null;
                        current = files.next();
                        boolean directory = Files.isDirectory(current);
                        var names = new java.util.ArrayList<String>();
                        for (var part : root.relativize(current)) names.add(part.toString());
                        return new Item(names, directory, directory ? 0 : Files.size(current) + (wrongLength ? 1 : 0),
                                Files.getLastModifiedTime(current).toInstant());
                    }

                    @Override
                    public InputStream openContent() throws IOException {
                        return Files.newInputStream(current);
                    }

                    @Override
                    public void close() {}
                };
            }
        }

        @Override
        public void close() {}
    }

    private static void exerciseModularConfigAndDedup(Path work) throws IOException {
        // 1. 验证 schema 2 默认值与 schema 1 -> 2 自动迁移
        var provider = new ZstdProvider();
        var defaults = provider.defaults();
        require("2".equals(defaults.get("schema")), "expected schema 2");
        require("incremental".equals(defaults.get("writeMode")), "default writeMode must be incremental");
        require("80".equals(defaults.get("traditional.differential.fullThresholdPercent")), "differential threshold default must be 80");
        require("6h".equals(defaults.get("gcIntervalSeconds")), "default gcIntervalSeconds must be 6h");
        require("0".equals(defaults.get("retention.maxAgeSeconds")), "default retention.maxAgeSeconds must be 0");
        require("false".equals(defaults.get("retention.strictAgeDeletion")), "default retention.strictAgeDeletion must be false");
        require("true".equals(defaults.get("dedup.verifyExistingOnWrite")), "default dedup.verifyExistingOnWrite must be true");
        require(ZstdMode.DedupPolicy.DEFAULT_FIXED.verifyExistingOnWrite(), "DEFAULT_FIXED.verifyExistingOnWrite must be true");
        require(ZstdMode.DedupPolicy.DEFAULT_CDC.verifyExistingOnWrite(), "DEFAULT_CDC.verifyExistingOnWrite must be true");
        require("256KB".equals(defaults.get("dedup.fixed-chunks.chunkSize")), "fixed-chunks default size must be 256KB");
        require("SHA-256".equals(defaults.get("dedup.fixed-chunks.hashAlgorithm")), "fixed-chunks hash default must be SHA-256");
        require("true".equals(defaults.get("dedup.fixed-chunks.deduplication")), "dedup default must be true");
        require("true".equals(defaults.get("dedup.fixed-chunks.independentManifest")), "independentManifest default must be true");
        require("true".equals(defaults.get("dedup.fixed-chunks.cleanUnreferenced")), "cleanUnreferenced default must be true");
        require("64KB".equals(defaults.get("dedup.cdc.minChunkSize")), "cdc minChunkSize default must be 64KB");
        require("256KB".equals(defaults.get("dedup.cdc.avgChunkSize")), "cdc avgChunkSize default must be 256KB");
        require("1MB".equals(defaults.get("dedup.cdc.maxChunkSize")), "cdc maxChunkSize default must be 1MB");
        var legacy = java.util.Map.of(
            "schema", "1", "writeMode", "fixed-chunks-preview", "maxFullBackups", "5",
            "maxIncrementals", "12", "fullThresholdPercent", "60", "fullIntervalSeconds", "3600");
        var migrated = provider.migrate(legacy);
        require("2".equals(migrated.get("schema")), "migrated schema must be 2");
        require("fixed-chunks".equals(migrated.get("writeMode")), "legacy preview mode must migrate to fixed-chunks");
        require("5".equals(migrated.get("traditional.full.maxFullBackups")), "legacy maxFullBackups not migrated");
        require("12".equals(migrated.get("traditional.incremental.maxIncrementals")), "legacy maxIncrementals not migrated");
        require("60".equals(migrated.get("traditional.incremental.fullThresholdPercent")), "legacy fullThresholdPercent not migrated");
        require("3600".equals(migrated.get("dedup.cdc.fullIntervalSeconds")), "legacy fullIntervalSeconds not migrated");
        var configured = provider.configure(migrated);
        require(configured.maxFullBackups("FULL_FIXED_CHUNKS") == 5, "maxFullBackups(FULL_FIXED_CHUNKS) mismatch");
        require(configured.supports("CDC") && configured.supports("FULL_FIXED_CHUNKS")
            && configured.supports("INCREMENTAL_CDC") && configured.supports("DIFFERENTIAL_FIXED_CHUNKS"),
            "missing combined/cdc operation support");

        // 2. 验证 full_fixed-chunks、incremental_fixed-chunks（独立清单与覆盖清单）、differential_fixed-chunks 与 SHA-512
        var repoPath = Files.createDirectory(work.resolve("modular-dedup-repo"));
        var source = Files.createDirectory(work.resolve("modular-dedup-source"));
        var stage = Files.createDirectory(work.resolve("modular-dedup-stage"));
        byte[] data = new byte[120 * 1024];
        new Random(777).nextBytes(data);
        Files.write(source.resolve("world.dat"), data);
        Files.writeString(source.resolve("note.txt"), "v1");
        var engine = new BackupEngine();
        var budget = new StagedDirectoryView.CopyBudget(8L << 20, 100, 32);

        var cfg = new java.util.LinkedHashMap<>(defaults);
        cfg.put("dedup.fixed-chunks.chunkSize", "16KiB");
        cfg.put("dedup.fixed-chunks.hashAlgorithm", "SHA-512");
        cfg.put("traditional.incremental.maxIncrementals", "2");
        var settings = provider.configure(cfg);

        var s1 = new Snapshot(UUID.randomUUID(), Instant.now(), "modular-world");
        long s1Archive;
        try (var repo = settings.open(repoPath, ignored -> {}, "FULL_FIXED_CHUNKS", null)) {
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repo, s1, UUID.randomUUID(), LIMITS);
            s1Archive = repo.archiveBytes(s1.id()).orElseThrow();
            require(s1Archive > 10_000, "full_fixed-chunks archiveBytes should reflect newly written chunks");
            repo.recordStats(s1.id(), java.time.Duration.ofMillis(42), data.length + 2L);
            require(repo.archiveBytes(s1.id()).orElseThrow() == s1Archive, "recordStats must preserve dedup archiveBytes");
            require(engine.verify(repo, s1.id(), LIMITS).entries() == 2, "full_fixed-chunks verify failed");
            var listed = repo.snapshots(Optional.empty(), 10, 1 << 20).entries();
            require(listed.size() == 1 && listed.get(0).stats().orElseThrow().layout() == Snapshot.Layout.FULL_FIXED_CHUNKS
                && listed.get(0).stats().orElseThrow().archiveBytes().orElse(-1) == s1Archive,
                "full_fixed-chunks layout and archiveBytes not recorded");
        }

        // incremental_fixed-chunks (independentManifest = true)
        Files.writeString(source.resolve("note.txt"), "v2-updated");
        var s2 = new Snapshot(UUID.randomUUID(), s1.createdAt().plusSeconds(1), "modular-world");
        try (var repo = settings.open(repoPath, ignored -> {}, "INCREMENTAL_FIXED_CHUNKS", null)) {
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repo, s2, UUID.randomUUID(), LIMITS);
            long s2Archive = repo.archiveBytes(s2.id()).orElseThrow();
            require(s2Archive > 0 && s2Archive < s1Archive / 2,
                "incremental_fixed-chunks archiveBytes should only count newly written bytes");
            require(engine.verify(repo, s2.id(), LIMITS).entries() == 2, "incremental_fixed-chunks independent verify failed");
            var restored = engine.prepareRestore(repo, s2.id(), LIMITS, stage);
            require("v2-updated".equals(Files.readString(restored.resolve("note.txt"))), "incremental_fixed-chunks restore mismatch");
            require(Files.mismatch(source.resolve("world.dat"), restored.resolve("world.dat")) == -1, "world.dat mismatch");
        }

        // incremental_fixed-chunks (independentManifest = false -> overlay sidecars)
        var overlayCfg = new java.util.LinkedHashMap<>(cfg);
        overlayCfg.put("dedup.fixed-chunks.independentManifest", "false");
        var overlaySettings = provider.configure(overlayCfg);
        Files.writeString(source.resolve("note.txt"), "v3-overlay");
        var s3 = new Snapshot(UUID.randomUUID(), s2.createdAt().plusSeconds(1), "modular-world");
        try (var repo = overlaySettings.open(repoPath, ignored -> {}, "INCREMENTAL_FIXED_CHUNKS", null)) {
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repo, s3, UUID.randomUUID(), LIMITS);
            require(Files.exists(repoPath.resolve("snapshots").resolve(ZstdRepository.directoryName(s3))
                .resolve(ZstdOverlay.INHERITED)), "overlay independentManifest=false should write inherited.jsonl");
            require(engine.verify(repo, s3.id(), LIMITS).entries() == 2, "incremental_fixed-chunks overlay verify failed");
            var restored = engine.prepareRestore(repo, s3.id(), LIMITS, stage);
            require("v3-overlay".equals(Files.readString(restored.resolve("note.txt"))), "overlay restore mismatch");
        }

        // 3. 验证 FastCDC 与插入前缀偏移后的去重复用、SHA3-256、以及非去重本地块
        var cdcRepo = Files.createDirectory(work.resolve("cdc-repo"));
        var cdcSource = Files.createDirectory(work.resolve("cdc-source"));
        var cdcStage = Files.createDirectory(work.resolve("cdc-stage"));
        byte[] payload = new byte[200 * 1024];
        new Random(999).nextBytes(payload);
        Files.write(cdcSource.resolve("chunked.bin"), payload);
        var cdcCfg = new java.util.LinkedHashMap<>(defaults);
        cdcCfg.put("dedup.cdc.minChunkSize", "4KiB");
        cdcCfg.put("dedup.cdc.avgChunkSize", "16KiB");
        cdcCfg.put("dedup.cdc.maxChunkSize", "64KiB");
        cdcCfg.put("dedup.cdc.hashAlgorithm", "SHA3-256");
        var cdcSettings = provider.configure(cdcCfg);

        var c1 = new Snapshot(UUID.randomUUID(), Instant.now(), "cdc-world");
        long blocksAfterFirst;
        try (var repo = cdcSettings.open(cdcRepo, ignored -> {}, "CDC", null)) {
            engine.backup(StagedDirectoryView.copy(cdcSource, cdcStage, budget, () -> {}), repo, c1, UUID.randomUUID(), LIMITS);
            require(engine.verify(repo, c1.id(), LIMITS).bytes() == payload.length, "CDC verify failed");
            try (var walk = Files.walk(cdcRepo.resolve("blocks-v4"))) {
                blocksAfterFirst = walk.filter(Files::isRegularFile).count();
            }
            require(blocksAfterFirst >= 3, "CDC did not split payload into multiple chunks");
        }
        // 在文件开头插入 123 字节（固定分块会全部失配，FastCDC 应复用绝大部分后续块）
        byte[] shifted = new byte[123 + payload.length];
        byte[] prefix = new byte[123];
        new Random(123).nextBytes(prefix);
        System.arraycopy(prefix, 0, shifted, 0, prefix.length);
        System.arraycopy(payload, 0, shifted, 123, payload.length);
        Files.write(cdcSource.resolve("chunked.bin"), shifted);
        var c2 = new Snapshot(UUID.randomUUID(), c1.createdAt().plusSeconds(1), "cdc-world");
        try (var repo = cdcSettings.open(cdcRepo, ignored -> {}, "FULL_CDC", null)) {
            engine.backup(StagedDirectoryView.copy(cdcSource, cdcStage, budget, () -> {}), repo, c2, UUID.randomUUID(), LIMITS);
            require(engine.verify(repo, c2.id(), LIMITS).bytes() == shifted.length, "CDC shifted verify failed");
            long blocksAfterSecond;
            try (var walk = Files.walk(cdcRepo.resolve("blocks-v4"))) {
                blocksAfterSecond = walk.filter(Files::isRegularFile).count();
            }
            require(blocksAfterSecond < blocksAfterFirst * 2, "FastCDC did not deduplicate shifted content");
            var restored = engine.prepareRestore(repo, c2.id(), LIMITS, cdcStage);
            require(Files.mismatch(cdcSource.resolve("chunked.bin"), restored.resolve("chunked.bin")) == -1,
                "CDC restore mismatch");
        }

        // 非去重模式（deduplication=false）与存储空间上限（storageLimitBytes）
        var noDedupCfg = new java.util.LinkedHashMap<>(cdcCfg);
        noDedupCfg.put("dedup.cdc.deduplication", "false");
        var noDedupSettings = provider.configure(noDedupCfg);
        var c3 = new Snapshot(UUID.randomUUID(), c2.createdAt().plusSeconds(1), "cdc-world");
        try (var repo = noDedupSettings.open(cdcRepo, ignored -> {}, "CDC", null)) {
            engine.backup(StagedDirectoryView.copy(cdcSource, cdcStage, budget, () -> {}), repo, c3, UUID.randomUUID(), LIMITS);
            require(Files.isDirectory(cdcRepo.resolve("snapshots").resolve(ZstdRepository.directoryName(c3))
                .resolve("blocks")), "deduplication=false must write snapshot-local blocks");
            require(engine.verify(repo, c3.id(), LIMITS).bytes() == shifted.length, "non-dedup verify failed");
        }
        var tinyLimitCfg = new java.util.LinkedHashMap<>(cdcCfg);
        tinyLimitCfg.put("dedup.cdc.storageLimitBytes", "1KB");
        var tinySettings = provider.configure(tinyLimitCfg);
        var c4 = new Snapshot(UUID.randomUUID(), c3.createdAt().plusSeconds(1), "cdc-world");
        var extraSource = Files.createDirectories(cdcSource.getParent().resolve("cdc-overlimit"));
        byte[] uniqueData = new byte[128 * 1024];
        new java.util.Random(42L).nextBytes(uniqueData);
        Files.write(extraSource.resolve("unique.bin"), uniqueData);
        long blocksBeforeReject;
        try (var stream = Files.walk(cdcRepo.resolve("blocks-v4"))) {
            blocksBeforeReject = stream.filter(Files::isRegularFile).count();
        }
        try (var repo = tinySettings.open(cdcRepo, ignored -> {}, "CDC", null)) {
            expectFailure(() -> engine.backup(StagedDirectoryView.copy(extraSource, cdcStage, budget, () -> {}),
                repo, c4, UUID.randomUUID(), LIMITS));
        }
        long blocksAfterReject;
        try (var stream = Files.walk(cdcRepo.resolve("blocks-v4"))) {
            blocksAfterReject = stream.filter(Files::isRegularFile).count();
        }
        require(blocksAfterReject == blocksBeforeReject,
            "rejected storageLimitBytes backup must roll back newly created blocks");

        // 验证 blockRetentionSeconds 阻止刚删除快照的块被立即回收
        var retainCfg = new java.util.LinkedHashMap<>(cdcCfg);
        retainCfg.put("dedup.cdc.blockRetentionSeconds", "3600");
        var retainSettings = provider.configure(retainCfg);
        try (var repo = retainSettings.open(cdcRepo, ignored -> {}, "CDC", null)) {
            try (var files = Files.walk(cdcRepo.resolve("blocks-v4"))) {
                for (var block : files.filter(Files::isRegularFile).toList())
                    Files.setLastModifiedTime(block, java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(7200)));
            }
            repo.deleteIndependentSnapshot(c1.id(), () -> {}, () -> {});
            require(repo.collectUnreferencedBlocks(1, 1 << 20, () -> {}) == 0,
                "block collection must yield on a low unique block budget");
            for (var result : java.util.List.of(
                    repo.collectUnreferencedBlocksResult(1, 1 << 20, true, () -> {}),
                    repo.collectUnreferencedBlocksResult(100_000, 1, true, () -> {}))) {
                require(result.status() == io.github.zct_studio.barusikozako.backend.ManagedRepository
                    .BlockCollectionStatus.SKIPPED_MARK_BUDGET && result.reclaimedBytes() == 0,
                    "budget exhaustion must be distinct from an empty sweep");
            }
            require(repo.collectUnreferencedBlocks(100_000, 1, () -> {}) == 0,
                "block collection must yield on a low metadata byte budget");
            require(engine.verify(repo, c2.id(), LIMITS).bytes() == shifted.length, "GC budget damaged a live snapshot");
            long reclaimed = repo.collectUnreferencedBlocks(100_000, 1 << 20, () -> {});
            require(reclaimed == 0, "blockRetentionSeconds should retain recently unreferenced blocks");
        }
        try (var repo = cdcSettings.open(cdcRepo, ignored -> {}, "CDC", null)) {
            long reclaimed = repo.collectUnreferencedBlocks(100_000, 1 << 20, () -> {});
            require(reclaimed > 0, "GC with blockRetentionSeconds=0 should reclaim unreferenced v4 blocks");
            repo.deleteIndependentSnapshot(c2.id(), () -> {}, () -> {});
            require(Files.exists(cdcRepo.resolve("blocks-v4")), "blocks-v4 should remain while c3 still exists");
        }
        try (var repo = retainSettings.open(cdcRepo, ignored -> {}, "CDC", null)) {
            repo.deleteIndependentSnapshot(c3.id(), () -> {}, () -> {});
            var markerSuffix = ".zst.unreferenced";
            java.util.List<Path> markers;
            try (var walk = Files.walk(cdcRepo.resolve("blocks-v4"))) {
                markers = walk.filter(path -> path.toString().endsWith(markerSuffix)).toList();
            }
            require(!markers.isEmpty(), "deleting the last snapshot must retain orphan blocks");
            for (var marker : markers) {
                Files.setLastModifiedTime(marker, java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(7200)));
            }
            var reused = new Snapshot(UUID.randomUUID(), c3.createdAt().plusSeconds(1), "cdc-world");
            engine.backup(StagedDirectoryView.copy(cdcSource, cdcStage, budget, () -> {}),
                repo, reused, UUID.randomUUID(), LIMITS);
            require(markers.stream().allMatch(Files::notExists), "committing a new reference must reset old orphan timers");
            repo.deleteIndependentSnapshot(reused.id(), () -> {}, () -> {});
            require(repo.collectUnreferencedBlocks(100_000, 1 << 20, () -> {}) == 0,
                "blocks must complete another retention period after being referenced again");
        }
        try (var repo = cdcSettings.open(cdcRepo, ignored -> {}, "CDC", null)) {
            require(repo.collectUnreferencedBlocks(100_000, 1 << 20, () -> {}) > 0,
                "zero retention must reclaim blocks left after the final snapshot was deleted");
        }

        // 验证 dedup.isolatePools=true 将 fixed-chunks 与 cdc 隔离至各自子目录且可正常校验和 GC
        var isoCfg = new java.util.LinkedHashMap<>(cdcCfg);
        isoCfg.put("dedup.isolatePools", "true");
        isoCfg.put("dedup.fixed-chunks.chunkSize", "16KiB");
        var isoSettings = provider.configure(isoCfg);
        var isoRepo = Files.createDirectory(work.resolve("iso-dedup-repo"));
        var iso1 = new Snapshot(UUID.randomUUID(), Instant.now(), "iso-world");
        var iso2 = new Snapshot(UUID.randomUUID(), iso1.createdAt().plusSeconds(1), "iso-world");
        try (var repo = isoSettings.open(isoRepo, ignored -> {}, "FIXED_CHUNKS", null)) {
            engine.backup(StagedDirectoryView.copy(cdcSource, cdcStage, budget, () -> {}), repo, iso1, UUID.randomUUID(), LIMITS);
            require(Files.isDirectory(isoRepo.resolve("blocks-v4/fixed-chunks")), "isolated fixed-chunks pool missing");
            require(engine.verify(repo, iso1.id(), LIMITS).bytes() == shifted.length, "isolated fixed-chunks verify failed");
        }
        try (var repo = isoSettings.open(isoRepo, ignored -> {}, "CDC", null)) {
            engine.backup(StagedDirectoryView.copy(cdcSource, cdcStage, budget, () -> {}), repo, iso2, UUID.randomUUID(), LIMITS);
            require(Files.isDirectory(isoRepo.resolve("blocks-v4/cdc")), "isolated cdc pool missing");
            require(engine.verify(repo, iso2.id(), LIMITS).bytes() == shifted.length, "isolated cdc verify failed");
            repo.deleteIndependentSnapshot(iso1.id(), () -> {}, () -> {});
            require(repo.collectUnreferencedBlocks(100_000, 1 << 20, () -> {}) > 0, "isolated pool GC failed");
            require(engine.verify(repo, iso2.id(), LIMITS).bytes() == shifted.length, "isolated pool GC damaged cdc snapshot");
        }
        // 验证按池粒度 cleanUnreferenced=false 与手动 forceSweep=true
        var noAutoCleanCfg = new java.util.LinkedHashMap<>(isoCfg);
        noAutoCleanCfg.put("dedup.fixed-chunks.cleanUnreferenced", "false");
        var noAutoCleanSettings = provider.configure(noAutoCleanCfg);
        var iso3 = new Snapshot(UUID.randomUUID(), iso2.createdAt().plusSeconds(1), "iso-world");
        try (var repo = noAutoCleanSettings.open(isoRepo, ignored -> {}, "FIXED_CHUNKS", null)) {
            engine.backup(StagedDirectoryView.copy(cdcSource, cdcStage, budget, () -> {}), repo, iso3, UUID.randomUUID(), LIMITS);
            repo.deleteIndependentSnapshot(iso3.id(), () -> {}, () -> {});
            require(repo.collectUnreferencedBlocks(100_000, 1 << 20, false, () -> {}) == 0,
                "auto GC must respect fixed-chunks.cleanUnreferenced=false");
            require(repo.collectUnreferencedBlocks(100_000, 1 << 20, true, () -> {}) > 0,
                "manual forceSweep GC must reclaim unreferenced blocks even when cleanUnreferenced=false");
        }
        // 验证 storageLimitBytes 超限时触发 GC 回收旧未引用块且不会误删当前暂存快照的新块
        var limitGcRepo = Files.createDirectory(work.resolve("limit-gc-repo"));
        var limitGcSource = Files.createDirectory(work.resolve("limit-gc-source"));
        var limitGcStage = Files.createDirectory(work.resolve("limit-gc-stage"));
        byte[] partA = new byte[128 * 1024];
        byte[] partB = new byte[128 * 1024];
        new Random(101).nextBytes(partA);
        new Random(202).nextBytes(partB);
        var limitGcCfg = new java.util.LinkedHashMap<>(cdcCfg);
        limitGcCfg.put("dedup.cdc.storageLimitBytes", "200KB");
        limitGcCfg.put("dedup.cdc.cleanUnreferenced", "true");
        limitGcCfg.put("dedup.cdc.blockRetentionSeconds", "0");
        var limitGcSettings = provider.configure(limitGcCfg);
        try (var repo = limitGcSettings.open(limitGcRepo, ignored -> {}, "CDC", null)) {
            Files.write(limitGcSource.resolve("blob.bin"), partA);
            var sA = new Snapshot(UUID.randomUUID(), Instant.now(), "limit-world");
            engine.backup(StagedDirectoryView.copy(limitGcSource, limitGcStage, budget, () -> {}), repo, sA, UUID.randomUUID(), LIMITS);
            repo.deleteIndependentSnapshot(sA.id(), () -> {}, () -> {});
            // 删除 sOld 后让 sAnchor 保持存活，以便下一次写入触发存储限额 GC。
            Files.write(limitGcSource.resolve("blob.bin"), partA);
            var sOld = new Snapshot(UUID.randomUUID(), sA.createdAt().plusSeconds(1), "limit-world");
            engine.backup(StagedDirectoryView.copy(limitGcSource, limitGcStage, budget, () -> {}), repo, sOld, UUID.randomUUID(), LIMITS);
            Files.writeString(limitGcSource.resolve("tiny.txt"), "keep");
            var sAnchor = new Snapshot(UUID.randomUUID(), sA.createdAt().plusSeconds(2), "limit-world");
            Files.delete(limitGcSource.resolve("blob.bin"));
            engine.backup(StagedDirectoryView.copy(limitGcSource, limitGcStage, budget, () -> {}), repo, sAnchor, UUID.randomUUID(), LIMITS);
            repo.deleteIndependentSnapshot(sOld.id(), () -> {}, () -> {}); // sAnchor 仍在，sOld 的 ~128KB 块成为未引用块
            Files.write(limitGcSource.resolve("blob.bin"), partB);
            var sNew = new Snapshot(UUID.randomUUID(), sA.createdAt().plusSeconds(3), "limit-world");
            engine.backup(StagedDirectoryView.copy(limitGcSource, limitGcStage, budget, () -> {}), repo, sNew, UUID.randomUUID(), LIMITS);
            require(engine.verify(repo, sNew.id(), LIMITS).bytes() == partB.length + 4L,
                "storageLimitBytes GC must reclaim old unreferenced blocks without deleting newly staged blocks");
        }
        System.out.println("Modular config, migration, FastCDC, dedup v4, and combined modes passed.");
    }

    private static void exerciseBlockRetentionPools(Path work) throws IOException {
        var root = Files.createDirectory(work.resolve("pool-retention"));
        var v4 = Files.createDirectory(root.resolve("blocks-v4"));
        var fixed = Files.createDirectories(v4.resolve("fixed-chunks/sha256/00"));
        var cdc = Files.createDirectories(v4.resolve("cdc/sha256/00"));
        var shared = Files.createDirectories(v4.resolve("sha256/00"));
        var v2 = Files.createDirectories(root.resolve("blocks-v2/00"));
        var file = "0".repeat(64) + ".zst";
        for (var pool : java.util.List.of(fixed, cdc, shared, v2)) Files.writeString(pool.resolve(file), "test");
        Files.createDirectory(v4.resolve("misc"));
        Files.createDirectory(cdc.getParent().resolve("stray-shard"));

        var provider = new ZstdProvider();
        var config = new java.util.LinkedHashMap<>(provider.defaults());
        config.put("dedup.fixed-chunks.blockRetentionSeconds", "7d");
        config.put("dedup.cdc.blockRetentionSeconds", "30d");
        try (var repository = provider.configure(config).open(root, ignored -> {}, "FIXED_CHUNKS", null)) {
            var initial = repository.collectUnreferencedBlocksResult(10, 1024, false, () -> {});
            require(initial.status() == io.github.zct_studio.barusikozako.backend.ManagedRepository
                .BlockCollectionStatus.NOTHING_RECLAIMED && initial.reclaimedBytes() == 0,
                "every pool should initially retain newly discovered orphans");
            var old = java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(8L * 86_400));
            for (var pool : java.util.List.of(fixed, cdc, shared, v2)) {
                Files.setLastModifiedTime(pool.resolve(file + ".unreferenced"), old);
            }
            var swept = repository.collectUnreferencedBlocksResult(10, 1024, false, () -> {});
            require(swept.status() == io.github.zct_studio.barusikozako.backend.ManagedRepository
                .BlockCollectionStatus.RECLAIMED && swept.reclaimedBytes() == 8,
                "only fixed and legacy pools should reclaim eight-day-old orphans");
            require(Files.exists(cdc.resolve(file)) && Files.exists(shared.resolve(file)),
                "CDC and shared pools must retain blocks for the longer period");
        }
    }

    private static void exerciseDifferentialRollover(Path work) throws IOException {
        var provider = new ZstdProvider();
        var cfg = new java.util.LinkedHashMap<>(provider.defaults());
        cfg.put("writeMode", "differential");
        cfg.put("traditional.differential.maxDifferentials", "2");
        cfg.put("traditional.differential.fullThresholdPercent", "0");
        var settings = provider.configure(cfg);

        var repoPath = Files.createDirectory(work.resolve("diff-rollover-repo"));
        var source = Files.createDirectory(work.resolve("diff-rollover-source"));
        var stage = Files.createDirectory(work.resolve("diff-rollover-stage"));
        var engine = new BackupEngine();
        var budget = new StagedDirectoryView.CopyBudget(8L << 20, 100, 32);
        var baseTime = Instant.now();

        var snapIds = new java.util.ArrayList<UUID>();
        try (var repo = settings.open(repoPath, ignored -> {}, "CONFIGURED", null)) {
            for (int i = 0; i < 4; i++) {
                Files.writeString(source.resolve("state.txt"), "rev-" + i);
                var snap = new Snapshot(UUID.randomUUID(), baseTime.plusSeconds(i), "diff-world");
                snapIds.add(snap.id());
                engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repo, snap, UUID.randomUUID(), LIMITS);
                boolean expectDelta = (i == 1 || i == 2);
                boolean hasSidecar = Files.exists(repoPath.resolve("snapshots")
                    .resolve(ZstdRepository.directoryName(snap)).resolve(ZstdOverlay.INHERITED));
                require(hasSidecar == expectDelta, "differential auto-rollover mismatch at step " + i);
                require(engine.verify(repo, snap.id(), LIMITS).entries() == 1, "differential verify failed at " + i);
            }
            // 验证乱序传入 [child, parent] 时删除预览仍保持后代在前、基线在后
            var ordered = repo.previewSnapshotFamilies(java.util.List.of(snapIds.get(1), snapIds.get(0)), false, ignored -> {});
            require(ordered.indexOf(snapIds.get(1)) < ordered.indexOf(snapIds.get(0))
                && ordered.indexOf(snapIds.get(2)) < ordered.indexOf(snapIds.get(0)),
                "snapshotRemovalOrder must place all children before their parent baseline");
            // 验证时间保留策略：非严格模式下仅当整条依赖链全部早于 cutoff 才过期；严格模式下基线早于 cutoff 即过期
            // 此时第 1 条链包含 t+0 (full), t+1 (diff), t+2 (diff)；第 2 条链包含 t+3 (full)
            var midCutoff = baseTime.plusSeconds(1); // 仅 t+0 早于 cutoff，t+1/t+2 未过期
            require(repo.expiredFullBackups(midCutoff, false, 1 << 20).isEmpty(),
                "non-strict age retention must wait for all dependants to expire");
            require(repo.expiredFullBackups(midCutoff, true, 1 << 20).size() == 1,
                "strict age retention should expire baseline as soon as baseline passes cutoff");
            var chainCutoff = baseTime.plusSeconds(3); // t+0, t+1, t+2 全部早于 cutoff，t+3 未过期
            require(repo.expiredFullBackups(chainCutoff, false, 1 << 20).size() == 1,
                "non-strict age retention should expire full family once all dependants expire");
            var otherSource = new Snapshot(UUID.randomUUID(), baseTime.minusSeconds(10), "other-world");
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}),
                repo, otherSource, UUID.randomUUID(), LIMITS);
            require(repo.oldestFullBackups(1, true, 1 << 20, "diff-world").equals(java.util.List.of(snapIds.get(0))),
                "count retention must exclude other sources");
            var farCutoff = baseTime.plusSeconds(1000); // 所有备份均早于 cutoff 时，仍必须保留最新的一个全量家族
            require(repo.expiredFullBackups(farCutoff, true, 1 << 20).equals(java.util.List.of(snapIds.get(0))),
                "age retention must always retain the latest full backup family of each source");
        }

        // 验证 differential_cdc 在开启 fullThresholdPercent=80 与 independentManifest=true 时按实际新增块字节判阈值，且 dedup.cdc.fullIntervalSeconds 生效
        var diffCdcCfg = new java.util.LinkedHashMap<>(provider.defaults());
        diffCdcCfg.put("writeMode", "differential_cdc");
        diffCdcCfg.put("dedup.cdc.minChunkSize", "4KiB");
        diffCdcCfg.put("dedup.cdc.avgChunkSize", "8KiB");
        diffCdcCfg.put("dedup.cdc.maxChunkSize", "16KiB");
        diffCdcCfg.put("dedup.cdc.fullIntervalSeconds", "30");
        var diffCdcSettings = provider.configure(diffCdcCfg);
        var diffCdcRepo = Files.createDirectory(work.resolve("diff-cdc-rollover-repo"));
        byte[] payload = new byte[128 * 1024];
        new Random(909).nextBytes(payload);
        Files.write(source.resolve("big.bin"), payload);
        try (var repo = diffCdcSettings.open(diffCdcRepo, ignored -> {}, "CONFIGURED", null)) {
            var d0 = new Snapshot(UUID.randomUUID(), baseTime, "diff-world");
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repo, d0, UUID.randomUUID(), LIMITS);
            Files.writeString(source.resolve("state.txt"), "tiny-1");
            var d1 = new Snapshot(UUID.randomUUID(), baseTime.plusSeconds(5), "diff-world");
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repo, d1, UUID.randomUUID(), LIMITS);
            Files.writeString(source.resolve("state.txt"), "tiny-2");
            var d2 = new Snapshot(UUID.randomUUID(), baseTime.plusSeconds(10), "diff-world");
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repo, d2, UUID.randomUUID(), LIMITS);
            var d3 = new Snapshot(UUID.randomUUID(), baseTime.plusSeconds(35), "diff-world");
            engine.backup(StagedDirectoryView.copy(source, stage, budget, () -> {}), repo, d3, UUID.randomUUID(), LIMITS);
            var layouts = new java.util.HashMap<UUID, Snapshot.Layout>();
            for (var s : repo.snapshots(Optional.empty(), 16, 1 << 20).entries())
                layouts.put(s.id(), s.stats().orElseThrow().layout());
            require(layouts.get(d0.id()) == Snapshot.Layout.FULL_CDC, "d0 must roll over to FULL_CDC");
            require(layouts.get(d1.id()) == Snapshot.Layout.DIFFERENTIAL_CDC, "d1 must be DIFFERENTIAL_CDC");
            require(layouts.get(d2.id()) == Snapshot.Layout.DIFFERENTIAL_CDC,
                "d2 must stay DIFFERENTIAL_CDC instead of false threshold rollover on manifest size");
            require(layouts.get(d3.id()) == Snapshot.Layout.FULL_CDC,
                "d3 must roll over to FULL_CDC when dedup.cdc.fullIntervalSeconds expires");

            var commit = diffCdcRepo.resolve("snapshots").resolve(ZstdRepository.directoryName(d1)).resolve("commit");
            var original = Files.readString(commit);
            Files.writeString(commit, String.join("\n", original.lines().limit(5).toList()) + "\n");
            expectFailure(() -> repo.isCommitted(d1.id(), UUID.randomUUID()));
            expectFailure(() -> repo.collectUnreferencedBlocks(1_000, 1 << 20, () -> {}));
            Files.writeString(commit, original);
            require(engine.verify(repo, d1.id(), LIMITS).bytes() == payload.length + 6,
                "truncated v4 commit check must preserve the linked snapshot");
        }
        System.out.println("Differential auto-baseline, rollover, and age retention passed.");
    }
}
