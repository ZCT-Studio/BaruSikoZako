// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import io.github.zct_studio.barusikozako.runtime.BackupRequest;
import io.github.zct_studio.barusikozako.runtime.BackupService;
import io.github.zct_studio.barusikozako.runtime.SnapshotRef;
import io.github.zct_studio.barusikozako.runtime.TaskResult;
import io.github.zct_studio.barusikozako.runtime.host.BackupApiHost;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.concurrent.Executor;
import io.github.zct_studio.barusikozako.core.StagedDirectoryView;
import io.github.zct_studio.barusikozako.platform.CaptureSource;
import io.github.zct_studio.barusikozako.platform.ReadView;
import io.github.zct_studio.barusikozako.runtime.host.BoundAccess;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import net.minecraft.server.MinecraftServer;

/** 单人游戏原生 GUI 的在线与离线备份服务。 */
public final class SingleplayerBackupBridge {
    private static final String REPOSITORY = FabricOperations.REPOSITORY_ID;
    private static final String SOURCE = FabricOperations.SOURCE_ID;

    private final BaruSikoZakoServer host;
    private final String worldName;
    private final Path offlineWorld;
    private final BackupApiHost offlineHost;
    private final BackupApiHost.Binding binding;
    private final FabricOperations operations;
    private final Executor executor;

    private SingleplayerBackupBridge(BaruSikoZakoServer host, String worldName, Path offlineWorld,
                                     BackupApiHost offlineHost, BackupApiHost.Binding binding,
                                     FabricOperations operations, Executor executor) {
        this.host = host;
        this.worldName = worldName;
        this.offlineWorld = offlineWorld;
        this.offlineHost = offlineHost;
        this.binding = binding;
        this.operations = operations;
        this.executor = executor;
    }

    public static SingleplayerBackupBridge offline(String worldId, String worldName) throws IOException {
        var world = WorldStartupGate.offlineClientWorld(worldId);
        var config = ServerConfig.load(false);
        var backend = BackendRegistry.configure(config.backendKeyword(), false);
        var staging = ServerRepository.defaultPath().resolveSibling("offline-capture");
        Files.createDirectories(staging);
        var stagingRoot = ServerRepository.checkPath(staging, world);
        WorldCapture.ownStagingParent(stagingRoot);
        var capture = new CaptureSource() {
            @Override public boolean available() { return true; }
            @Override public ReadView acquire(java.util.function.BooleanSupplier mayContinue) throws IOException {
                var limits = config.readLimits();
                return StagedDirectoryView.copy(world, stagingRoot,
                    new StagedDirectoryView.CopyBudget(limits.contentBytes(), limits.entries(), 64), () -> {
                        if (!mayContinue.getAsBoolean()) throw new java.io.InterruptedIOException("Offline backup cancelled");
                    });
            }
        };
        var operations = new FabricOperations(config, ApiConfig.loadForIntegrations(), world, capture,
            backend, true, null, null);
        var host = new BackupApiHost(operations);
        var binding = host.bind("singleplayer-offline", new BoundAccess.Grant(
            Map.of(REPOSITORY, EnumSet.allOf(BoundAccess.Right.class)), Set.of(SOURCE), Set.of(SOURCE)));
        return new SingleplayerBackupBridge(null, worldName, world, host, binding, operations,
            java.util.concurrent.ForkJoinPool.commonPool());
    }

    public boolean isCapturing() {
        return host != null && host.isCapturing();
    }

    public boolean isOffline() {
        return offlineWorld != null;
    }

    public void close() {
        if (offlineHost != null) offlineHost.close();
    }

    public boolean reopenOfflineWorld() {
        return isOffline() && ClientWorldReopener.openOfflineWorld(offlineWorld.getFileName().toString());
    }

    public static Optional<SingleplayerBackupBridge> active() {
        var instance = BaruSikoZakoServer.activeInstance();
        if (instance == null) return Optional.empty();
        var server = instance.currentServer();
        if (server == null || server.isDedicatedServer() || !server.isRunning()) return Optional.empty();
        var binding = instance.operatorBinding();
        var operations = instance.currentOperations();
        var executor = instance.backgroundExecutor();
        if (binding == null || operations == null || executor == null) return Optional.empty();
        return Optional.of(new SingleplayerBackupBridge(instance, server.getWorldData().getLevelName(),
            null, null, binding, operations, executor));
    }

    public String worldName() {
        return worldName;
    }

    public CompletionStage<List<BackupService.SnapshotInfo>> listSnapshots() {
        var collected = new ArrayList<BackupService.SnapshotInfo>();
        return fetchPage(binding.service(), Optional.empty(), collected).thenApply(items -> {
            items.sort(Comparator.comparing(BackupService.SnapshotInfo::createdAt).reversed());
            return List.copyOf(items);
        });
    }

    private static CompletionStage<List<BackupService.SnapshotInfo>> fetchPage(
            BackupService service, Optional<String> continuation, List<BackupService.SnapshotInfo> out) {
        return service.snapshots(REPOSITORY, new BackupService.PageRequest(256, continuation)).thenCompose(page -> {
            out.addAll(page.items());
            if (page.next().isEmpty()) return CompletableFuture.completedFuture(out);
            return fetchPage(service, page.next(), out);
        });
    }

    public CompletionStage<Optional<BackupService.PendingRollback>> pendingRollback() {
        return binding.service().pendingRollback();
    }

    public List<BackupApiHost.TimedTask> recentTasks() {
        return host == null ? binding.tasks() : host.currentVisibleTasks();
    }

    public BackupService.Submission createBackup(Optional<BackupService.BackupOperator> operator) {
        var request = new BackupRequest.Backup(REPOSITORY, SOURCE,
            new BackupRequest.Trigger("gui", "Singleplayer GUI backup", Map.of()),
            BackupRequest.BackupMode.CONFIGURED, Optional.empty());
        return binding.submit(request, ignored -> {}, operator);
    }

    public BackupService.Submission verifySnapshot(SnapshotRef ref, Optional<BackupService.BackupOperator> operator) {
        return binding.submit(new BackupRequest.Verify(ref, BackupRequest.VerificationLevel.FULL), ignored -> {}, operator);
    }

    public CompletionStage<List<UUID>> previewDeleteFamily(SnapshotRef ref) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return operations.previewDeleteFamily(FabricOperations.parseId(ref.snapshotId()));
            } catch (IOException failure) {
                throw new java.util.concurrent.CompletionException(failure);
            }
        }, executor);
    }

    public BackupService.Submission deleteSnapshot(SnapshotRef ref, Set<String> confirmedFamily,
                                                   Optional<BackupService.BackupOperator> operator) {
        var request = new BackupRequest.Delete(ref);
        if (confirmedFamily != null && !confirmedFamily.isEmpty()) {
            return binding.submitConfirmedDelete(request, confirmedFamily, operator);
        }
        return binding.submit(request, ignored -> {}, operator);
    }

    public BackupService.Submission queueRollback(SnapshotRef ref, Optional<BackupService.BackupOperator> operator) {
        return binding.submit(new BackupRequest.Restore(ref, SOURCE), ignored -> {}, operator);
    }

    /** 提交回滚并在持久化完成后联动 #21/#22 请求自动退出并重新进入存档。 */
    public CompletionStage<BackupService.RestartResult> rollbackAndReopen(
            SnapshotRef ref, Optional<BackupService.BackupOperator> operator) {
        var controller = host == null ? null : host.restartControl();
        if (controller != null && controller.hasRestartRequest()) {
            return CompletableFuture.completedFuture(BackupService.RestartResult.ALREADY_REQUESTED);
        }
        var submission = queueRollback(ref, operator);
        if (!(submission instanceof BackupService.Submission.Accepted accepted)) {
            return CompletableFuture.completedFuture(BackupService.RestartResult.FAILED);
        }
        return accepted.completion().thenCompose(outcome -> {
            if (!(outcome instanceof TaskResult.RestoreQueued)) {
                return CompletableFuture.completedFuture(BackupService.RestartResult.FAILED);
            }
            if (isOffline()) return CompletableFuture.completedFuture(BackupService.RestartResult.REQUESTED);
            if (controller == null) return CompletableFuture.completedFuture(BackupService.RestartResult.UNSUPPORTED);
            try {
                String actor = operator.map(BackupService.BackupOperator::name).orElse("gui");
                UUID ownerId = operator.flatMap(BackupService.BackupOperator::id).orElse(null);
                return controller.requestImmediateReopen(actor, ownerId);
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        });
    }

    public CompletionStage<Boolean> cancelPendingRollback(String actor, boolean recovery) {
        var controller = host == null ? null : host.restartControl();
        var exec = executor;
        if (controller == null && !isOffline()) return CompletableFuture.completedFuture(false);
        var result = new CompletableFuture<Boolean>();
        exec.execute(() -> {
            try {
                if (isOffline()) {
                    try (var ignored = WorldStartupGate.lockOfflineClientWorld(offlineWorld)) {
                        result.complete(WorldStartupGate.cancelQueuedRestore(offlineWorld, recovery));
                    }
                } else {
                    result.complete(controller.cancelQueuedAndCountdown(recovery, host.apiHost(), actor));
                }
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });
        return result;
    }
}
