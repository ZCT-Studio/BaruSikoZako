// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.standalone;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class StagingConcurrencyChecks {
    private StagingConcurrencyChecks() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 4 && "--child-backup".equals(args[0])) {
            var world = Path.of(args[1]);
            var gameRoot = Path.of(args[2]);
            var mode = Workstation.BackupMode.valueOf(args[3]);
            var station = new Workstation(world, gameRoot);
            var snapshot = station.backup(mode, "child-" + mode, null, Workstation.Progress.NONE);
            var verification = station.verify(snapshot.id(), Workstation.Progress.NONE);
            if (verification.bytes() <= 0) {
                throw new AssertionError("Child backup verified 0 bytes");
            }
            return;
        }

        var root = Files.createTempDirectory("barusikozako-standalone-staging-");
        try {
            overlappingDifferentWorlds(Files.createDirectory(root.resolve("two-worlds-full")), Workstation.BackupMode.FULL);
            overlappingDifferentWorlds(Files.createDirectory(root.resolve("two-worlds-cdc")), Workstation.BackupMode.CDC);
            concurrentSameWorldRejected(Files.createDirectory(root.resolve("same-world")));
            abandonedDirectoryCleaned(Files.createDirectory(root.resolve("abandoned")));
        } finally {
            deleteTree(root);
        }
        System.out.println("Standalone staging isolation and lock concurrency checks passed.");
    }

    private static void overlappingDifferentWorlds(Path gameRoot, Workstation.BackupMode mode) throws Exception {
        var saves = Files.createDirectories(gameRoot.resolve("saves"));
        var worldA = createWorld(saves.resolve("world-a"), 11L);
        var worldB = createWorld(saves.resolve("world-b"), 22L);

        var stationA = new Workstation(worldA, gameRoot);
        var stagedA = new CountDownLatch(1);
        var releaseA = new CountDownLatch(1);
        var snapshotA = new AtomicReference<Workstation.SnapshotView>();
        var failureA = new AtomicReference<Throwable>();

        var workerA = new Thread(() -> {
            try {
                snapshotA.set(stationA.backup(mode, "world-a-" + mode, null, new Workstation.Progress() {
                    @Override
                    public void message(String line) {
                        if (line.startsWith("Backing up ")) {
                            stagedA.countDown();
                            try {
                                if (!releaseA.await(60, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("Timed out waiting to resume world-a");
                                }
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException("Interrupted while waiting to resume world-a", interrupted);
                            }
                        }
                    }

                    @Override
                    public void progress(long processed, long total) { }
                }));
            } catch (Throwable failure) {
                failureA.set(failure);
                stagedA.countDown();
            }
        }, "world-a-backup-" + mode);

        workerA.start();
        require(stagedA.await(30, TimeUnit.SECONDS), "world-a did not reach staged state for " + mode);
        require(failureA.get() == null, "world-a failed before pause: " + failureA.get());

        // 在独立子进程中并发备份同一 gameRoot 下的 world-b
        var childResult = runChildBackup(worldB, gameRoot, mode);
        require(childResult.exitCode == 0,
            "world-b child backup failed for " + mode + ": " + childResult.output);

        releaseA.countDown();
        workerA.join(60_000);
        require(!workerA.isAlive(), "world-a backup thread did not finish");
        if (failureA.get() != null) {
            throw new AssertionError("world-a backup failed after world-b completed (" + mode + ")", failureA.get());
        }
        require(snapshotA.get() != null, "world-a produced no snapshot");
        var verifiedA = stationA.verify(snapshotA.get().id(), Workstation.Progress.NONE);
        require(verifiedA.bytes() > 0, "world-a verification reported 0 bytes");
        requireNoViewsLeft(stationA.stagingPath());
        requireNoViewsLeft(new Workstation(worldB, gameRoot).stagingPath());
    }

    private static void concurrentSameWorldRejected(Path gameRoot) throws Exception {
        var saves = Files.createDirectories(gameRoot.resolve("saves"));
        var worldA = createWorld(saves.resolve("world-a"), 33L);

        var stationA = new Workstation(worldA, gameRoot);
        var stagedA = new CountDownLatch(1);
        var releaseA = new CountDownLatch(1);
        var snapshotA = new AtomicReference<Workstation.SnapshotView>();
        var failureA = new AtomicReference<Throwable>();

        var workerA = new Thread(() -> {
            try {
                snapshotA.set(stationA.backup(Workstation.BackupMode.FULL, "holder", null, new Workstation.Progress() {
                    @Override
                    public void message(String line) {
                        if (line.startsWith("Backing up ")) {
                            stagedA.countDown();
                            try {
                                if (!releaseA.await(60, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("Timed out waiting to resume holder");
                                }
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                        }
                    }

                    @Override
                    public void progress(long processed, long total) { }
                }));
            } catch (Throwable failure) {
                failureA.set(failure);
                stagedA.countDown();
            }
        }, "same-world-holder");

        workerA.start();
        require(stagedA.await(30, TimeUnit.SECONDS), "holder did not reach staged state");
        require(failureA.get() == null, "holder failed before pause: " + failureA.get());

        try {
            // 同 JVM 并发备份同一存档必须被拒绝
            boolean sameJvmRejected = false;
            try {
                new Workstation(worldA, gameRoot).backup(Workstation.BackupMode.FULL, "same-jvm", null,
                    Workstation.Progress.NONE);
            } catch (IOException expected) {
                sameJvmRejected = expected.getMessage() != null
                    && expected.getMessage().contains("Staging directory is already in use");
            }
            require(sameJvmRejected, "same-JVM concurrent backup of the same world was not rejected with lock error");

            // 跨进程并发备份同一存档必须被拒绝
            var childResult = runChildBackup(worldA, gameRoot, Workstation.BackupMode.FULL);
            require(childResult.exitCode != 0 && childResult.output.contains("Staging directory is already in use"),
                "cross-process concurrent backup of the same world was not rejected: exit="
                    + childResult.exitCode + " output=" + childResult.output);
        } finally {
            releaseA.countDown();
            workerA.join(60_000);
        }

        if (failureA.get() != null) {
            throw new AssertionError("holder backup failed after concurrent rejection", failureA.get());
        }
        require(snapshotA.get() != null, "holder produced no snapshot");
        var verified = stationA.verify(snapshotA.get().id(), Workstation.Progress.NONE);
        require(verified.bytes() > 0, "holder verification reported 0 bytes");
        requireNoViewsLeft(stationA.stagingPath());
    }

    private static void abandonedDirectoryCleaned(Path gameRoot) throws Exception {
        var saves = Files.createDirectories(gameRoot.resolve("saves"));
        var worldA = createWorld(saves.resolve("world-a"), 44L);
        var station = new Workstation(worldA, gameRoot);
        var abandoned = station.stagingPath().resolve(".barusikozako-view-999999");
        Files.createDirectories(abandoned);
        Files.writeString(abandoned.resolve("stale.dat"), "stale");

        var snapshot = station.backup(Workstation.BackupMode.FULL, "cleanup", null, Workstation.Progress.NONE);
        require(!Files.exists(abandoned), "abandoned staging directory was not cleaned up");
        require(station.verify(snapshot.id(), Workstation.Progress.NONE).bytes() > 0,
            "cleanup backup verification failed");
        requireNoViewsLeft(station.stagingPath());
    }

    private static Path createWorld(Path world, long seed) throws IOException {
        Files.createDirectories(world.resolve("region"));
        Files.writeString(world.resolve("level.dat"), "marker-" + world.getFileName());
        var payload = new byte[1024 * 1024];
        new Random(seed).nextBytes(payload);
        Files.write(world.resolve("region").resolve("r.0.0.mca"), payload);
        return world;
    }

    private record ChildResult(int exitCode, String output) {}

    private static ChildResult runChildBackup(Path world, Path gameRoot, Workstation.BackupMode mode) throws Exception {
        var javaExe = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
        var command = new ArrayList<String>();
        command.add(javaExe.toString());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(StagingConcurrencyChecks.class.getName());
        command.add("--child-backup");
        command.add(world.toString());
        command.add(gameRoot.toString());
        command.add(mode.name());

        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        boolean finished = process.waitFor(60, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new AssertionError("Child backup timed out: " + output);
        }
        return new ChildResult(process.exitValue(), output);
    }

    private static void requireNoViewsLeft(Path staging) throws IOException {
        if (!Files.exists(staging)) return;
        try (var entries = Files.newDirectoryStream(staging, ".barusikozako-view-*")) {
            List<Path> leftovers = new ArrayList<>();
            for (var entry : entries) leftovers.add(entry);
            require(leftovers.isEmpty(), "Leftover staging view directories found: " + leftovers);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var files = Files.walk(root)) {
            for (var path : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
