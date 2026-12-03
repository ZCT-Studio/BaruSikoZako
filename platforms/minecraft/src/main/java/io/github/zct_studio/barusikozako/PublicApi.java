// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import io.github.zct_studio.barusikozako.api.BackupIntegration;
import io.github.zct_studio.barusikozako.api.BackupEvent;
import io.github.zct_studio.barusikozako.runtime.host.BackupApiHost;
import io.github.zct_studio.barusikozako.runtime.host.BackupObservations;
import io.github.zct_studio.barusikozako.api.BackupLifecycleHook;
import io.github.zct_studio.barusikozako.api.BackupRequest;
import io.github.zct_studio.barusikozako.api.BackupService;
import io.github.zct_studio.barusikozako.api.GameContext;
import io.github.zct_studio.barusikozako.api.ServerEventListener;
import io.github.zct_studio.barusikozako.api.SnapshotRef;
import io.github.zct_studio.barusikozako.api.TaskEvent;
import io.github.zct_studio.barusikozako.api.TaskId;
import io.github.zct_studio.barusikozako.api.TaskResult;
import io.github.zct_studio.barusikozako.api.TaskState;
import io.github.zct_studio.barusikozako.api.TaskSubscription;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** Adapts callbacks after the loader confirms the separately installed API is present. */
public final class PublicApi {
    private PublicApi() {}

    static List<LoaderBridge.Entry<io.github.zct_studio.barusikozako.runtime.BackupLifecycleHook>> directoryLifecycleHooks(
            io.github.zct_studio.barusikozako.platform.DirectoryComponents directory) {
        return directory.instances(BackupLifecycleHook.class).stream().map(hook ->
            new LoaderBridge.Entry<>(hook.getClass().getName().toLowerCase(java.util.Locale.ROOT), () -> lifecycle(hook))).toList();
    }

    public static io.github.zct_studio.barusikozako.runtime.BackupIntegration integration(BackupIntegration callback) {
        return new io.github.zct_studio.barusikozako.runtime.BackupIntegration() {
            private Service exposed;

            @Override public void onBackupService(io.github.zct_studio.barusikozako.runtime.BackupService service) {
                exposed = new Service(service);
                callback.onBackupService(exposed);
            }

            @Override public void onGameContext(io.github.zct_studio.barusikozako.runtime.GameContext context) {
                callback.onGameContext(new Context(context, exposed));
            }
        };
    }

    /**
     * 把内部状态视图适配成公共 API 视图。
     *
     * <p>监听器双向适配：扩展注册的 {@link ServerEventListener} 被包装成内部类型再交给宿主，
     * 解除订阅的句柄原样返回，关闭路径与宿主实现保持一致。
     */
    private static final class Context implements GameContext {
        private final io.github.zct_studio.barusikozako.runtime.GameContext runtime;

        private final Service service;

        private Context(io.github.zct_studio.barusikozako.runtime.GameContext runtime, Service service) {
            this.service = service;
            this.runtime = runtime;
        }

        @Override public int getOnlinePlayerCount() {
            service.observe("getOnlinePlayerCount");
            return runtime.getOnlinePlayerCount();
        }

        @Override public boolean isDedicatedServer() {
            service.observe("isDedicatedServer");
            return runtime.isDedicatedServer();
        }

        @Override public boolean isWorldLoaded() {
            service.observe("isWorldLoaded");
            return runtime.isWorldLoaded();
        }

        @Override public void sendMessageToAdmins(String message) {
            service.observe("sendMessageToAdmins");
            runtime.sendMessageToAdmins(message);
        }

        @Override public void sendMessageToPlayers(String message) {
            service.observe("sendMessageToPlayers");
            runtime.sendMessageToPlayers(message);
        }

        @Override public AutoCloseable subscribeServerEvents(ServerEventListener listener) {
            java.util.Objects.requireNonNull(listener, "listener");
            return runtime.subscribeServerEvents(new io.github.zct_studio.barusikozako.runtime.ServerEventListener() {
                @Override public void onServerStarted() { BackupObservations.callback(listener::onServerStarted); }
                @Override public void onServerEmpty() { BackupObservations.callback(listener::onServerEmpty); }
                @Override public void onServerOccupied() { BackupObservations.callback(listener::onServerOccupied); }
            });
        }
    }

    public static io.github.zct_studio.barusikozako.runtime.BackupLifecycleHook lifecycle(BackupLifecycleHook callback) {
        return new io.github.zct_studio.barusikozako.runtime.BackupLifecycleHook() {
            @Override public void before(Context context) {
                var mapped = context(context);
                if (mapped != null) BackupObservations.callback(() -> callback.before(mapped));
            }

            @Override public void after(Context context, io.github.zct_studio.barusikozako.runtime.TaskResult outcome) {
                var mapped = context(context);
                if (mapped != null) BackupObservations.callback(() -> callback.after(mapped, result(outcome)));
            }

            private BackupLifecycleHook.Context context(Context context) {
                BackupLifecycleHook.Operation operation;
                try {
                    operation = BackupLifecycleHook.Operation.valueOf(context.operation().name());
                } catch (IllegalArgumentException unavailable) {
                    return null;
                }
                if (context.recovery().isEmpty())
                    return new BackupLifecycleHook.Context(operation, context.repositoryId(),
                        context.snapshot().map(PublicApi::snapshot));
                return recoveryContext(context, operation);
            }

            private BackupLifecycleHook.Context recoveryContext(Context context, BackupLifecycleHook.Operation operation) {
                return new BackupLifecycleHook.Context(operation, context.repositoryId(),
                    context.snapshot().map(PublicApi::snapshot),
                    context.recovery().map(ref -> new BackupLifecycleHook.RecoveryRef(ref.sourceWorld(), ref.recoveryName())));
            }
        };
    }

    private record Service(io.github.zct_studio.barusikozako.runtime.BackupService runtime) implements BackupService {
        @Override public Submission submit(BackupRequest request) {
            return submit(request, Optional.empty());
        }

        @Override public Submission submit(BackupRequest request, Optional<BackupService.BackupOperator> operator) {
            observe("submit");
            var submission = runtime.submit(request(request), operator.map(PublicApi::operator));
            if (submission instanceof io.github.zct_studio.barusikozako.runtime.BackupService.Submission.Accepted accepted) {
                return new Submission.Accepted(new TaskId(accepted.id().value()), accepted.completion().thenApply(PublicApi::result));
            }
            if (submission instanceof io.github.zct_studio.barusikozako.runtime.BackupService.Submission.Rejected rejected) {
                return new Submission.Rejected(Rejection.valueOf(rejected.reason().name()));
            }
            throw new IllegalArgumentException("Unknown submission type: " + submission);
        }

        @Override public Cancellation cancel(TaskId id) {
            observe("cancel");
            return Cancellation.valueOf(runtime.cancel(internalId(id)).name());
        }

        @Override public Optional<TaskState> task(TaskId id) {
            observe("task");
            return runtime.task(internalId(id)).map(PublicApi::state);
        }

        @Override public CompletionStage<Page<TaskInfo>> tasks(PageRequest page) {
            observe("tasks");
            return runtime.tasks(page(page)).thenApply(result -> new Page<>(result.items().stream()
                .map(info -> new TaskInfo(info.submittedAt(), state(info.state()))).toList(), result.next()));
        }

        @Override public CompletionStage<Page<RepositoryInfo>> repositories(PageRequest page) {
            observe("repositories");
            return runtime.repositories(page(page)).thenApply(result -> new Page<>(result.items().stream()
                .map(info -> new RepositoryInfo(info.id(), info.displayName())).toList(), result.next()));
        }

        @Override public CompletionStage<Page<SnapshotInfo>> snapshots(String repositoryId, PageRequest page) {
            observe("snapshots");
            return runtime.snapshots(repositoryId, page(page)).thenApply(result -> new Page<>(result.items().stream()
                .map(PublicApi::snapshotInfo).toList(), result.next()));
        }

        @Override public CompletionStage<Optional<SnapshotInfo>> snapshot(SnapshotRef snapshot) {
            observe("snapshot");
            return runtime.snapshot(internalSnapshot(snapshot))
                .thenApply(found -> found.map(PublicApi::snapshotInfo));
        }

        @Override public CompletionStage<Optional<Path>> snapshotDirectory(SnapshotRef snapshot) {
            observe("snapshotDirectory");
            return runtime.snapshotDirectory(internalSnapshot(snapshot));
        }

        @Override public CompletionStage<ServiceStatus> status() {
            observe("status");
            return runtime.status().thenApply(PublicApi::status);
        }

        @Override public CompletionStage<VersionInfo> version() {
            observe("version");
            return runtime.version().thenApply(info -> new VersionInfo(info.modVersion(), info.apiVersion(),
                info.backends()));
        }

        @Override public CompletionStage<Optional<PendingRollback>> pendingRollback() {
            observe("pendingRollback");
            return runtime.pendingRollback().thenApply(found -> found.map(item ->
                new PendingRollback(item.snapshot().map(PublicApi::snapshot), item.targetId(), item.recovery())));
        }

        @Override public CompletionStage<RestartResult> requestRollbackRestart(boolean immediate) {
            observe(immediate ? "requestRollbackRestartNow" : "requestRollbackRestart");
            return runtime.requestRollbackRestart(immediate)
                .thenApply(result -> RestartResult.valueOf(result.name()));
        }

        @Override public void log(BackupService.LogLevel level, String message) {
            observe("log");
            runtime.log(io.github.zct_studio.barusikozako.runtime.BackupService.LogLevel.valueOf(level.name()), message);
        }

        @Override public CompletionStage<Integer> sendMessage(BackupService.MessageTarget target, String message) {
            observe("sendMessage");
            return runtime.sendMessage(
                io.github.zct_studio.barusikozako.runtime.BackupService.MessageTarget.valueOf(target.name()), message);
        }

        @Override public CompletionStage<List<CapabilityState>> capabilities() {
            observe("capabilities");
            return runtime.capabilities().thenApply(states -> states.stream()
                .map(state -> new CapabilityState(BackupRequest.Kind.valueOf(state.operation().name()),
                    Availability.valueOf(state.availability().name()))).toList());
        }

        @Override public AutoCloseable registerWorldExclusion(String pattern) {
            observe("registerWorldExclusion");
            return runtime.registerWorldExclusion(pattern);
        }

        @Override public CompletionStage<Map<String, String>> configuration() {
            observe("configuration");
            return runtime.configuration();
        }

        @Override public CompletionStage<Void> updateConfiguration(String key, String value) {
            observe("updateConfiguration");
            return runtime.updateConfiguration(key, value);
        }

        @Override public CompletionStage<Map<String, String>> backendConfiguration(String backend) {
            observe("backendConfiguration");
            return runtime.backendConfiguration(backend);
        }

        @Override public CompletionStage<Void> updateBackendConfiguration(String backend, String key, String value) {
            observe("updateBackendConfiguration");
            return runtime.updateBackendConfiguration(backend, key, value);
        }

        @Override public CompletionStage<TaskSubscription> subscribe(Optional<String> repositoryId, Consumer<TaskEvent> listener) {
            java.util.Objects.requireNonNull(listener);
            return runtime.subscribe(repositoryId, event -> BackupObservations.callback(() -> listener.accept(event(event)))).thenApply(Subscription::new);
        }

        @Override public CompletionStage<Optional<String>> snapshotFolderName(SnapshotRef snapshot) {
            observe("snapshotFolderName");
            return runtime.snapshotDirectory(internalSnapshot(snapshot))
                .thenApply(value -> value.map(Path::getFileName).map(Path::toString));
        }

        @Override public CompletionStage<List<ModInfo>> mods() {
            observe("mods");
            return runtime.mods().thenApply(items -> items.stream()
                .map(item -> new ModInfo(item.id(), item.name(), item.version())).toList());
        }

        @Override public AutoCloseable subscribeEvents(Consumer<BackupEvent> listener) {
            java.util.Objects.requireNonNull(listener, "listener");
            return BackupApiHost.observeEvents(runtime, event -> listener.accept(observation(event)));
        }

        private void observe(String method) { BackupApiHost.observeCall(runtime, method); }

        private static io.github.zct_studio.barusikozako.runtime.BackupService.PageRequest page(PageRequest page) {
            return new io.github.zct_studio.barusikozako.runtime.BackupService.PageRequest(page.limit(), page.continuation());
        }
    }

    private record Subscription(io.github.zct_studio.barusikozako.runtime.TaskSubscription runtime) implements TaskSubscription {
        @Override public List<TaskState> baseline() { return runtime.baseline().stream().map(PublicApi::state).toList(); }
        @Override public Status start() { return status(runtime.start()); }
        @Override public Status status() { return status(runtime.status()); }
        @Override public void close() { runtime.close(); }

        private static Status status(io.github.zct_studio.barusikozako.runtime.TaskSubscription.Status status) {
            return new Status(State.valueOf(status.state().name()), status.reason().map(reason -> CloseReason.valueOf(reason.name())),
                status.eventGap());
        }
    }

    private static io.github.zct_studio.barusikozako.runtime.TaskId internalId(TaskId id) {
        return new io.github.zct_studio.barusikozako.runtime.TaskId(id.value());
    }

    private static io.github.zct_studio.barusikozako.runtime.SnapshotRef internalSnapshot(SnapshotRef snapshot) {
        return new io.github.zct_studio.barusikozako.runtime.SnapshotRef(snapshot.repositoryId(), snapshot.snapshotId());
    }

    private static SnapshotRef snapshot(io.github.zct_studio.barusikozako.runtime.SnapshotRef snapshot) {
        return new SnapshotRef(snapshot.repositoryId(), snapshot.snapshotId());
    }

    private static BackupService.SnapshotInfo snapshotInfo(
            io.github.zct_studio.barusikozako.runtime.BackupService.SnapshotInfo info) {
        return new BackupService.SnapshotInfo(snapshot(info.snapshot()), info.createdAt(), info.sourceId(),
            BackupService.Consistency.valueOf(info.consistency().name()),
            info.trigger().map(trigger -> new BackupRequest.Trigger(trigger.source(), trigger.reason(), trigger.metadata())),
            info.archiveBytes(), info.logicalBytes(), info.elapsed(),
            info.layout().map(value -> BackupService.SnapshotLayout.valueOf(value.name())),
            info.operator().map(PublicApi::operator));
    }

    private static BackupService.ServiceStatus status(
            io.github.zct_studio.barusikozako.runtime.BackupService.ServiceStatus status) {
        return new BackupService.ServiceStatus(status.captureAvailable(), status.backend(),
            status.repository().map(info -> new BackupService.RepositoryInfo(info.id(), info.displayName())),
            status.repositoryDirectory(), status.scheduleIntervalSeconds(), status.configurationDirectory());
    }

    private static io.github.zct_studio.barusikozako.runtime.BackupRequest request(BackupRequest request) {
        if (request instanceof BackupRequest.Backup backup) {
            return new io.github.zct_studio.barusikozako.runtime.BackupRequest.Backup(
                    backup.repositoryId(), backup.sourceId(), new io.github.zct_studio.barusikozako.runtime.BackupRequest.Trigger(
                        backup.trigger().source(), backup.trigger().reason(), backup.trigger().metadata()),
                    io.github.zct_studio.barusikozako.runtime.BackupRequest.BackupMode.valueOf(backup.mode().name()),
                    backup.baseline().map(PublicApi::internalSnapshot));
        }
        if (request instanceof BackupRequest.Verify verify) {
            return new io.github.zct_studio.barusikozako.runtime.BackupRequest.Verify(
                    internalSnapshot(verify.snapshot()),
                    io.github.zct_studio.barusikozako.runtime.BackupRequest.VerificationLevel.valueOf(verify.level().name()));
        }
        if (request instanceof BackupRequest.Restore restore) {
            return new io.github.zct_studio.barusikozako.runtime.BackupRequest.Restore(
                    internalSnapshot(restore.snapshot()), restore.targetId());
        }
        if (request instanceof BackupRequest.Delete delete) {
            return new io.github.zct_studio.barusikozako.runtime.BackupRequest.Delete(
                    internalSnapshot(delete.snapshot()));
        }
        throw new IllegalArgumentException("Unknown request type: " + request);
    }

    private static TaskState state(io.github.zct_studio.barusikozako.runtime.TaskState state) {
        return new TaskState(new TaskId(state.id().value()), BackupRequest.Kind.valueOf(state.operation().name()),
            state.repositoryId(), TaskState.Phase.valueOf(state.phase().name()), state.processedBytes(),
            state.totalBytes(), state.result().map(PublicApi::result), state.elapsed(),
            state.operator().map(PublicApi::operator));
    }

    private static BackupService.BackupOperator operator(io.github.zct_studio.barusikozako.runtime.BackupService.BackupOperator operator) {
        return new BackupService.BackupOperator(operator.name(), operator.id());
    }

    private static io.github.zct_studio.barusikozako.runtime.BackupService.BackupOperator operator(BackupService.BackupOperator operator) {
        return new io.github.zct_studio.barusikozako.runtime.BackupService.BackupOperator(operator.name(), operator.id());
    }

    private static TaskEvent event(io.github.zct_studio.barusikozako.runtime.TaskEvent event) {
        if (event instanceof io.github.zct_studio.barusikozako.runtime.TaskEvent.StateChanged changed) {
            return new TaskEvent.StateChanged(state(changed.state()));
        }
        if (event instanceof io.github.zct_studio.barusikozako.runtime.TaskEvent.Progress progress) {
            return new TaskEvent.Progress(state(progress.state()));
        }
        if (event instanceof io.github.zct_studio.barusikozako.runtime.TaskEvent.CancellationRequested cancelled) {
            return new TaskEvent.CancellationRequested(new TaskId(cancelled.id().value()));
        }
        if (event instanceof io.github.zct_studio.barusikozako.runtime.TaskEvent.Evicted evicted) {
            return new TaskEvent.Evicted(new TaskId(evicted.id().value()));
        }
        throw new IllegalArgumentException("Unknown event type: " + event);
    }

    private static BackupEvent observation(io.github.zct_studio.barusikozako.runtime.BackupEvent event) {
        if (event instanceof io.github.zct_studio.barusikozako.runtime.BackupEvent.Command command)
            return new BackupEvent.Command(command.input(), command.executor(), command.playerId());
        if (event instanceof io.github.zct_studio.barusikozako.runtime.BackupEvent.Operation operation)
            return new BackupEvent.Operation(BackupEvent.Kind.valueOf(operation.kind().name()), operation.actor(),
                operation.taskId().map(id -> new TaskId(id.value())), operation.result().map(PublicApi::result));
        var call = (io.github.zct_studio.barusikozako.runtime.BackupEvent.ApiCall) event;
        return new BackupEvent.ApiCall(call.integrationId(), call.method());
    }

    private static TaskResult result(io.github.zct_studio.barusikozako.runtime.TaskResult result) {
        if (result instanceof io.github.zct_studio.barusikozako.runtime.TaskResult.BackupCommitted backup) {
            return new TaskResult.BackupCommitted(snapshot(backup.snapshot()), backup.logicalBytes(), backup.archiveBytes(),
                backup.elapsed(), backup.relaxedFiles());
        }
        if (result instanceof io.github.zct_studio.barusikozako.runtime.TaskResult.VerificationComplete verify) {
            return new TaskResult.VerificationComplete(
                    BackupRequest.VerificationLevel.valueOf(verify.coverage().name()), verify.entries(), verify.bytes());
        }
        if (result instanceof io.github.zct_studio.barusikozako.runtime.TaskResult.RestoreQueued queued) {
            return new TaskResult.RestoreQueued(snapshot(queued.snapshot()), queued.targetId());
        }
        if (result instanceof io.github.zct_studio.barusikozako.runtime.TaskResult.Restored restored) {
            return new TaskResult.Restored(snapshot(restored.snapshot()), restored.targetId());
        }
        if (result instanceof io.github.zct_studio.barusikozako.runtime.TaskResult.RecoveryRestored restored) {
            return new TaskResult.RecoveryRestored(restored.sourceWorld(), restored.recoveryName(), restored.targetId());
        }
        if (result instanceof io.github.zct_studio.barusikozako.runtime.TaskResult.Deleted deleted) {
            return new TaskResult.Deleted(snapshot(deleted.snapshot()));
        }
        if (result instanceof io.github.zct_studio.barusikozako.runtime.TaskResult.Failed failed) {
            return new TaskResult.Failed(TaskResult.Failure.valueOf(failed.reason().name()));
        }
        if (result instanceof io.github.zct_studio.barusikozako.runtime.TaskResult.Cancelled) {
            return new TaskResult.Cancelled();
        }
        if (result instanceof io.github.zct_studio.barusikozako.runtime.TaskResult.CommitUncertain) {
            return new TaskResult.CommitUncertain();
        }
        throw new IllegalArgumentException("Unknown result type: " + result);
    }
}
