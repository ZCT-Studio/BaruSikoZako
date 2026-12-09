// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import io.github.zct_studio.barusikozako.backend.ConfigUnits;
import io.github.zct_studio.barusikozako.backend.ManagedRepository.BlockCollectionStatus;
import io.github.zct_studio.barusikozako.core.BackupExclusions;
import io.github.zct_studio.barusikozako.runtime.BackupIntegration;
import io.github.zct_studio.barusikozako.runtime.BackupEvent;
import io.github.zct_studio.barusikozako.runtime.BackupRequest;
import io.github.zct_studio.barusikozako.runtime.BackupService;
import io.github.zct_studio.barusikozako.runtime.BackupService.PageRequest;
import io.github.zct_studio.barusikozako.runtime.SnapshotRef;
import io.github.zct_studio.barusikozako.runtime.TaskId;
import io.github.zct_studio.barusikozako.runtime.TaskResult;
import io.github.zct_studio.barusikozako.runtime.TaskState;
import io.github.zct_studio.barusikozako.runtime.host.BackupApiHost;
import io.github.zct_studio.barusikozako.runtime.host.BackupApiHost.TimedTask;
import io.github.zct_studio.barusikozako.runtime.host.ServerEventBus;
import io.github.zct_studio.barusikozako.runtime.host.BoundAccess.Grant;
import io.github.zct_studio.barusikozako.runtime.host.BoundAccess.Right;
//? if mc >= 26.4
import static net.minecraft.commands.arguments.IntegerArgument.getInteger;
import static net.minecraft.commands.arguments.IntegerArgument.integer;
import static net.minecraft.commands.arguments.StringArgument.getString;
import static net.minecraft.commands.arguments.StringArgument.greedyString;
import static net.minecraft.commands.arguments.StringArgument.word;
//? else
//?~ import static com.mojang.brigadier.arguments.IntegerArgumentType.getInteger;
//?~ import static com.mojang.brigadier.arguments.IntegerArgumentType.integer;
//?~ import static com.mojang.brigadier.arguments.StringArgumentType.getString;
//?~ import static com.mojang.brigadier.arguments.StringArgumentType.greedyString;
//?~ import static com.mojang.brigadier.arguments.StringArgumentType.word;
//? end
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntBiFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

public final class BaruSikoZakoServer {
    private static final System.Logger LOG = System.getLogger("BaruSikoZako");
    private static final int PAGE_SIZE = 4;
    private static final int SUGGESTION_LIMIT = 20;
    private static final int SNAPSHOT_LOOKUP_PAGE_SIZE = 256;
    /** 快照列表使用的 UTC 时间格式 */
    private static final DateTimeFormatter SNAPSHOT_TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final String REPOSITORY = FabricOperations.REPOSITORY_ID;
    private static final String SOURCE = FabricOperations.SOURCE_ID;

    /** 一条集成的激活结果，供 version 与 list version 指令展示 */
    record IntegrationNote(String id, String version, State state, String detail) {
        enum State { ACTIVATED, REJECTED, FAILED, DUPLICATE }
    }
    private static final class WorldWorkers {
        volatile boolean startupFinished;
        boolean unavailableNoticeSent;
        final WorldStartupGate.RestoreNotice restoreNotice;
        final java.util.concurrent.atomic.AtomicBoolean cleanCommandPending = new java.util.concurrent.atomic.AtomicBoolean();
        final Map<CommandActor, CleanPlan> cleanPlans = new java.util.HashMap<>();
        final Map<CommandActor, DeletePlan> deletePlans = new java.util.HashMap<>();
        final Map<CommandActor, RollbackNowPlan> rollbackNowPlans = new java.util.HashMap<>();
        volatile FabricOperations operations;
        final Set<UUID> restoreNoticeRecipients;
        /** 服务器事件分发：在独立线程回调集成，不占用游戏主线程 */
        final ServerEventBus events = new ServerEventBus("BaruSikoZako server events");
        /** 交付给集成的状态视图；会话结束即失效 */
        final ServerGameContext context;

        WorldWorkers(WorldStartupGate.RestoreNotice restoreNotice, MinecraftServer server) {
            this.restoreNotice = restoreNotice;
            restoreNoticeRecipients = restoreNotice == null ? null : new java.util.HashSet<>();
            this.context = new ServerGameContext(server, events);
        }

        final java.util.concurrent.ExecutorService integrations = Executors.newSingleThreadExecutor(action ->
            worker(action, "integrations", Thread.NORM_PRIORITY));
        final java.util.concurrent.ScheduledExecutorService schedules = Executors.newSingleThreadScheduledExecutor(action ->
            worker(action, "schedules", Thread.NORM_PRIORITY));
        final java.util.concurrent.ScheduledExecutorService maintenance = Executors.newSingleThreadScheduledExecutor(action ->
            worker(action, "maintenance", Thread.MIN_PRIORITY));

        private static Thread worker(Runnable action, String name, int priority) {
            var thread = new Thread(action, "BaruSikoZako " + name);
            thread.setDaemon(true);
            thread.setPriority(priority);
            return thread;
        }

        void close() {
            // 先让状态查询失效，再停止事件分发：关闭过程中的变化不产生虚假事件
            context.stopping();
            context.close();
            events.close();
            integrations.shutdownNow();
            schedules.shutdownNow();
            maintenance.shutdownNow();
        }
    }
    private record CommandActor(String name, Optional<UUID> player) {
        static CommandActor of(CommandSourceStack source) {
            return new CommandActor(source.getTextName(), operator(source).flatMap(BackupService.BackupOperator::id));
        }
    }

    private record CleanPlan(UUID token, FabricOperations.CleanSelection selection, Instant expiresAt) {}
    private record DeletePlan(UUID token, SnapshotRef snapshot, Set<String> expectedSnapshots, int dependants, Instant expiresAt) {}
    private record RollbackNowPlan(UUID token, BackupService.SnapshotInfo snapshot, Instant expiresAt) {}

    private volatile WorldWorkers workers;
    private static volatile BaruSikoZakoServer activeInstance;
    private volatile BackupService operator;
    private volatile BackupProgressDisplay progressDisplay;
    private volatile RollbackRestartController restartController;
    private volatile BackupApiHost.Binding commandBinding;
    private static volatile WorldCapture capture;
    private static volatile boolean empty;
    private WorldCapture stoppingCapture;
    private volatile BackupApiHost host;
    private volatile String activeBackend = "";
    private volatile BackupService scheduler;
    private volatile MinecraftServer server;
    private volatile Path repositoryPath;
    private volatile long backupIntervalSeconds;
    private volatile List<IntegrationNote> integrationNotes = List.of();
    private volatile boolean integrationAuthorization;
    private volatile Instant lastBackupTime;
    private volatile TaskResult lastBackupResult;
    private boolean startupNoticeSent;
    private boolean firstPlayerNoticeSent;

    public void registerCommands(com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher) {
        for (var provider : BackendRegistry.registered().values()) {
            var names = provider.keyword().equals("barusikozako_backendzstd")
                ? List.of(provider.keyword(), "zakobak_zstd", "zakobackup_zstd")
                : List.of(provider.keyword());
            for (var name : names) {
                var backend = Commands.literal(name)
//? if mc >= 26.4
                    .requires(GameCommandAccess.MANAGE_BACKUPS_CHECK)
//? else
//?~                     .requires(GameCommandAccess::canManageBackupsConfigs)
//? end
                    .then(configCommand(provider.keyword(), provider.defaults(), provider::configure, provider::migrate));
                if (provider.keyword().equals(BackendRegistry.ZSTD)) {
                    backend.then(Commands.literal("help").executes(observeCommand(context -> cleanHelp(context.getSource()))))
                        .then(Commands.literal("gc").executes(observeCommand(context -> runGc(context.getSource()))))
                        .then(Commands.literal("clean")
                            .then(Commands.argument("count", integer(1))
                                .executes(observeCommand(context -> planClean(context.getSource(),
                                    getInteger(context, "count")))))
                            .then(Commands.argument("confirmation", word())
                                .executes(observeCommand(context -> confirmClean(context.getSource(),
                                    getString(context, "confirmation"))))));
                }
                dispatcher.register(backend);
            }
        }
        var selected = configuredBackend();
        for (String name : List.of("barusikozako", "zakobak", "zakobackup")) {
            dispatcher.register(root(name, selected));
        }
    }

    private static int cleanHelp(CommandSourceStack source) {
        Chat.lines(source, Chat.Tone.INFO, "ZakoBak Zstd", List.of(
            Translations.text(source, "help.zstd_config"), Translations.text(source, "help.zstd_clean"),
            Translations.text(source, "help.zstd_confirmation"), Translations.text(source, "help.zstd_gc")));
        return 1;
    }

    private int runGc(CommandSourceStack source) {
        var session = workers;
        var running = host;
        if (running == null || session == null || session.operations == null || !BackendRegistry.ZSTD.equals(activeBackend))
            return cleanUnavailable(source);
        return runCleanCommand(source, session, () -> {
            if (!running.maintainIfIdle(allowed -> {
                var result = session.operations.collectReclaimed(allowed, true);
                if (result.blocks().status() == BlockCollectionStatus.SKIPPED_MARK_BUDGET) {
                    var message = result.removedSnapshots() > 0
                        ? Translations.format(source, "gc.skipped_budget_snapshots", result.removedSnapshots())
                        : Translations.text(source, "gc.skipped_budget");
                    Chat.line(source, Chat.Tone.WARNING, message);
                } else if (result.removedSnapshots() > 0 && result.reclaimedBytes() > 0) {
                    var formatted = io.github.zct_studio.barusikozako.backend.ConfigUnits.formatBytes(
                        result.reclaimedBytes(), io.github.zct_studio.barusikozako.backend.ConfigUnits.SizeUnit.BINARY, 2);
                    Chat.line(source, Chat.Tone.SUCCESS,
                        Translations.format(source, "gc.complete_both", result.removedSnapshots(), formatted));
                } else if (result.removedSnapshots() > 0) {
                    Chat.line(source, Chat.Tone.SUCCESS,
                        Translations.format(source, "gc.complete_snapshots", result.removedSnapshots()));
                } else if (result.reclaimedBytes() > 0) {
                    var formatted = io.github.zct_studio.barusikozako.backend.ConfigUnits.formatBytes(
                        result.reclaimedBytes(), io.github.zct_studio.barusikozako.backend.ConfigUnits.SizeUnit.BINARY, 2);
                    Chat.line(source, Chat.Tone.SUCCESS, Translations.format(source, "gc.complete", formatted));
                } else {
                    Chat.line(source, Chat.Tone.INFO, Translations.text(source, "gc.empty"));
                }
            })) cleanUnavailable(source);
        });
    }

    private int planClean(CommandSourceStack source, int count) {
        var session = workers;
        var actor = CommandActor.of(source);
        if (session == null || session.operations == null || !BackendRegistry.ZSTD.equals(activeBackend))
            return cleanUnavailable(source);
        return runCleanCommand(source, session, () -> {
            var selection = session.operations.planClean(count);
            if (selection.full().isEmpty()) {
                session.cleanPlans.remove(actor);
                Chat.line(source, Chat.Tone.INFO, Translations.text(source, "clean.empty"));
                return;
            }
            var now = Instant.now();
            session.cleanPlans.values().removeIf(plan -> !plan.expiresAt().isAfter(now));
            if (!session.cleanPlans.containsKey(actor) && session.cleanPlans.size() >= 64) {
                cleanUnavailable(source);
                return;
            }
            var token = UUID.randomUUID();
            session.cleanPlans.put(actor, new CleanPlan(token, selection, now.plusSeconds(300)));
            Chat.line(source, Chat.Tone.WARNING, Chat.text(Translations.format(source, "clean.preview", selection.full().size(), selection.dependants())),
                Chat.copy(token.toString(), token.toString()));
        });
    }

    private int confirmClean(CommandSourceStack source, String confirmation) {
        var session = workers;
        var running = host;
        var actor = CommandActor.of(source);
        if (running == null || session == null || session.operations == null || !BackendRegistry.ZSTD.equals(activeBackend))
            return cleanUnavailable(source);
        return runCleanCommand(source, session, () -> {
            var plan = session.cleanPlans.get(actor);
            if (plan == null || !plan.expiresAt().isAfter(Instant.now())
                || !(confirmation.equals("y-" + plan.token()) || confirmation.equals("n-" + plan.token()))) {
                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "clean.invalid"));
                return;
            }
            if (confirmation.startsWith("n-")) {
                session.cleanPlans.remove(actor);
                Chat.line(source, Chat.Tone.INFO, Translations.text(source, "clean.cancelled"));
                return;
            }
            if (!running.maintainIfIdle(allowed -> {
                session.cleanPlans.remove(actor);
                int removed = session.operations.clean(plan.selection(), allowed);
                Chat.line(source, Chat.Tone.SUCCESS, Translations.format(source, "clean.complete", removed));
            })) cleanUnavailable(source);
        });
    }

    private int runCleanCommand(CommandSourceStack source, WorldWorkers session,
                                io.github.zct_studio.barusikozako.backend.Repository.CommitGate action) {
        if (!session.cleanCommandPending.compareAndSet(false, true)) return cleanUnavailable(source);
        try {
            session.maintenance.execute(() -> {
                try {
                    if (workers == session) action.enter();
                } catch (IOException | RuntimeException failure) {
                    LOG.log(System.Logger.Level.WARNING, "Zstd cleanup command failed", failure);
                    Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "clean.failed"));
                } finally {
                    session.cleanCommandPending.set(false);
                }
            });
            return 1;
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            session.cleanCommandPending.set(false);
            return cleanUnavailable(source);
        }
    }

    private static int cleanUnavailable(CommandSourceStack source) {
        Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "clean.unavailable"));
        return 0;
    }

    private static com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack> serverSuggestion(
            java.util.function.Function<com.mojang.brigadier.suggestion.SuggestionsBuilder,
                CompletableFuture<com.mojang.brigadier.suggestion.Suggestions>> suggest) {
//? if mc >= 26.4
        return net.minecraft.commands.suggestions.SuggestionProviders.serverOnly((active, context, builder) ->
            GameCommandAccess.MANAGE_BACKUPS_CHECK.cast().test(context.getSource())
                ? suggest.apply(builder) : builder.buildFuture());
//? else
//?~         return (context, builder) -> suggest.apply(builder);
//? end
    }

    private com.mojang.brigadier.Command<CommandSourceStack> observeCommand(
            com.mojang.brigadier.Command<CommandSourceStack> command) {
        return context -> {
//? if mc >= 26.4
            // Recheck the source before running a backup command.
            if (!GameCommandAccess.canManageBackups(context.getSource())) return 0;
//? end
            var running = host;
            if (running != null && running.observations().listening()) {
                var source = context.getSource();
                var input = context.getInput();
                // 配置值可能包含凭据，只保留命令路径和键名
                if (context.getNodes().stream().anyMatch(node -> node.getNode().getName().equals("value"))) {
                    var value = context.getNodes().get(context.getNodes().size() - 1).getRange();
                    input = input.substring(0, value.getStart()) + "<redacted>";
                }
                var player = source.getEntity() instanceof net.minecraft.server.level.ServerPlayer;
                var playerId = player ? Optional.of(source.getEntity().getUUID()) : Optional.<UUID>empty();
                running.observations().publish(new BackupEvent.Command(
                    input, source.getTextName(), playerId));
            }
            return command.run(context);
        };
    }

    private LiteralArgumentBuilder<CommandSourceStack> root(String name, String selected) {
        var root = Commands.literal(name)
//? if mc >= 26.4
            .requires(GameCommandAccess.MANAGE_BACKUPS_CHECK)
//? else
//?~             .requires(GameCommandAccess::canManageBackups)
//? end
            .then(Commands.literal("status").executes(observeCommand(context -> status(context.getSource()))))
            .then(Commands.literal("version").executes(observeCommand(context -> version(context.getSource()))))
            .then(Commands.literal("help").executes(observeCommand(context -> help(context.getSource()))))
            .then(configCommand("server", ServerConfig.defaults(), values -> {
                var config = ServerConfig.parse(values);
                if (!BackendRegistry.registered().containsKey(config.backendKeyword()) &&
                    !config.backendKeyword().equals(configuredBackend()))
                    throw new IllegalArgumentException("Backend is not installed: " + config.backendKeyword());
            }, ServerConfig::stripLegacyAuthorization)
                .then(configTree(Commands.literal("api"), "api", ApiConfig.defaults(),
                    values -> ApiConfig.parse(values), Function.identity())))
            .then(Commands.literal("list")
                .executes(observeCommand(context -> list(context.getSource(), 1)))
                .then(Commands.literal("page").then(Commands.argument("page",
                        integer(1))
                    .executes(observeCommand(context -> list(context.getSource(),
                        getInteger(context, "page"))))))
                .then(Commands.literal("version")
                    .then(Commands.literal("backends")
                        .executes(observeCommand(context -> listVersionBackends(context.getSource()))))
                    .then(Commands.literal("mod")
                        .executes(observeCommand(context -> listVersionMod(context.getSource()))))
                    .then(Commands.literal("extensions")
                        .executes(observeCommand(context -> listVersionExtensions(context.getSource()))))))
            .then(snapshotSelection("detail", BaruSikoZakoServer::detail))
            .then(snapshotCommand("verify",
                snapshot -> new BackupRequest.Verify(snapshot, BackupRequest.VerificationLevel.FULL)))
            .then(deleteCommand())
            .then(rollbackCommand())
            .then(taskCommand("cancel", true))
            .then(Commands.literal("recovery")
                .then(recoverySelector(false, false))
                .then(Commands.literal("force").then(recoverySelector(true, false)))
                .then(Commands.literal("clean").then(recoverySelector(false, true))
                    .then(Commands.literal("other").then(recoverySelector(true, true)))))
            .then(Commands.literal("clean").then(Commands.literal("recovery")
                .then(recoverySelector(false, true))
                .then(Commands.literal("other").then(recoverySelector(true, true)))))
            .then(taskCommand("task", false)
                .executes(observeCommand(context -> listTasks(context.getSource(), 1)))
                .then(Commands.literal("page").then(Commands.argument("page",
                        integer(1))
                    .executes(observeCommand(context -> listTasks(context.getSource(),
                        getInteger(context, "page")))))));
        var backup = Commands.literal("backup")
            .executes(observeCommand(context -> submitBackup(context.getSource(), BackupRequest.BackupMode.CONFIGURED,
                Optional.empty(), Optional.empty())))
            .then(Commands.literal("note")
                .then(Commands.argument("note", greedyString())
                    .executes(observeCommand(context -> submitBackup(context.getSource(), BackupRequest.BackupMode.CONFIGURED,
                        Optional.empty(),
                        Optional.of(getString(context, "note")))))));
        for (var provider : BackendRegistry.registered().values()) {
            if (!provider.keyword().equals(selected)) continue;
            for (var command : provider.commands()) {
                var mode = BackupRequest.BackupMode.valueOf(command.operation());
                var node = Commands.literal(command.keyword());
                if (command.needsBaseline()) {
                    node = snapshotSelection(command.keyword(), (source, baseline) ->
                        backendBackup(source, provider.keyword(), mode, Optional.of(baseline.snapshot())));
                } else if (command.optionalBaseline()) {
                    node = snapshotSelection(command.keyword(), (source, baseline) ->
                        backendBackup(source, provider.keyword(), mode, Optional.of(baseline.snapshot())))
                        .executes(observeCommand(context -> backendBackup(context.getSource(), provider.keyword(), mode, Optional.empty())));
                } else {
                    node.executes(observeCommand(context -> backendBackup(context.getSource(), provider.keyword(), mode, Optional.empty())));
                }
                backup.then(node);
            }
        }
        root.then(backup);
        return root;
    }

    private static int help(CommandSourceStack source) {
        Chat.lines(source, Chat.Tone.INFO, Translations.text(source, "help.header"), List.of(
            Translations.text(source, "help.status"),
            Translations.text(source, "help.version"),
            Translations.text(source, "help.backup"),
            Translations.text(source, "help.list"),
            Translations.text(source, "help.list_version"),
            Translations.text(source, "help.detail"),
            Translations.text(source, "help.verify"),
            Translations.text(source, "help.delete"),
            Translations.text(source, "help.rollback"),
            Translations.text(source, "help.cancel"),
            Translations.text(source, "help.cancel_restore"),
            Translations.text(source, "help.recovery"),
            Translations.text(source, "help.recovery_clean"),
            Translations.text(source, "help.task"),
            Translations.text(source, "help.config"),
            Translations.text(source, "help.help"),
            Translations.text(source, "help.backend"),
            Translations.text(source, "help.zstd_clean"),
            Translations.text(source, "help.footer")));
        return 1;
    }

    private LiteralArgumentBuilder<CommandSourceStack> snapshotCommand(
            String name, Function<SnapshotRef, BackupRequest> request) {
        return snapshotSelection(name, (source, snapshot) -> submit(source, request.apply(snapshot.snapshot())));
    }

    private LiteralArgumentBuilder<CommandSourceStack> deleteCommand() {
        return Commands.literal("delete")
            .then(snapshotUuid(this::requestDelete))
            .then(Commands.literal("fullname").then(Commands.argument("folder", word())
                .executes(observeCommand(context -> withSnapshotFolder(context.getSource(),
                    getString(context, "folder"), this::requestDelete)))))
            .then(Commands.argument("time", greedyString())
                .suggests(serverSuggestion(builder -> suggestSnapshots(builder, item -> item.createdAt().toString())))
                .executes(observeCommand(context -> {
                    var arg = getString(context, "time").strip();
                    if (arg.startsWith("y-") || arg.startsWith("n-")) return confirmDelete(context.getSource(), arg);
                    return withSnapshotTime(context.getSource(), arg, this::requestDelete);
                })));
    }

    private int requestDelete(CommandSourceStack source, BackupService.SnapshotInfo snapshot) {
        var session = workers;
        var runningServer = source.getServer();
        if (session == null || session.operations == null || runningServer == null) {
            return submit(source, new BackupRequest.Delete(snapshot.snapshot()));
        }
        final UUID id;
        try {
            id = FabricOperations.parseId(snapshot.snapshot().snapshotId());
        } catch (IllegalArgumentException invalid) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.invalid_snapshot"));
            return 0;
        }
        var actor = CommandActor.of(source);
        try {
            session.integrations.execute(() -> {
                if (workers != session) return;
                try {
                    var family = session.operations.previewDeleteFamily(id);
                    runningServer.executeIfPossible(() -> {
                        if (workers != session) return;
                        if (family.size() <= 1) {
                            submit(source, new BackupRequest.Delete(snapshot.snapshot()));
                            return;
                        }
                        int dependants = family.size() - 1;
                        var expected = family.stream().map(UUID::toString)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                        var now = Instant.now();
                        final UUID token;
                        synchronized (session.deletePlans) {
                            session.deletePlans.values().removeIf(plan -> !plan.expiresAt().isAfter(now));
                            if (!session.deletePlans.containsKey(actor) && session.deletePlans.size() >= 64) {
                                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "delete.unavailable"));
                                return;
                            }
                            token = UUID.randomUUID();
                            session.deletePlans.put(actor, new DeletePlan(token, snapshot.snapshot(), expected,
                                dependants, now.plusSeconds(300)));
                        }
                        Chat.line(source, Chat.Tone.WARNING,
                            Chat.text(Translations.format(source, "delete.preview", dependants)),
                            Chat.copy(token.toString(), token.toString()));
                    });
                } catch (io.github.zct_studio.barusikozako.backend.SnapshotInUseException inUse) {
                    runningServer.executeIfPossible(() -> {
                        if (workers == session) submit(source, new BackupRequest.Delete(snapshot.snapshot()));
                    });
                } catch (IOException | RuntimeException failure) {
                    if (failure instanceof IOException && "repository is already locked".equals(failure.getMessage())) {
                        runningServer.executeIfPossible(() -> {
                            if (workers == session) submit(source, new BackupRequest.Delete(snapshot.snapshot()));
                        });
                        return;
                    }
                    LOG.log(System.Logger.Level.WARNING, "Could not preview dependent snapshots before deletion", failure);
                    runningServer.executeIfPossible(() ->
                        Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "delete.unavailable")));
                }
            });
            return 1;
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "delete.unavailable"));
            return 0;
        }
    }

    private int confirmDelete(CommandSourceStack source, String confirmation) {
        var session = workers;
        if (session == null) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "delete.unavailable"));
            return 0;
        }
        var actor = CommandActor.of(source);
        final DeletePlan plan;
        synchronized (session.deletePlans) {
            plan = session.deletePlans.get(actor);
            if (plan == null || !plan.expiresAt().isAfter(Instant.now())
                || !(confirmation.equals("y-" + plan.token()) || confirmation.equals("n-" + plan.token()))) {
                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "delete.invalid"));
                return 0;
            }
            session.deletePlans.remove(actor);
        }
        if (confirmation.startsWith("n-")) {
            Chat.line(source, Chat.Tone.INFO, Translations.text(source, "delete.cancelled"));
            return 1;
        }
        return submit(source, new BackupRequest.Delete(plan.snapshot()), plan.expectedSnapshots());
    }

    private LiteralArgumentBuilder<CommandSourceStack> rollbackCommand() {
        return Commands.literal("rollback")
            .then(Commands.literal("fromuuid").then(Commands.argument("uuid", word())
                .executes(observeCommand(context -> withId(context.getSource(),
                    getString(context, "uuid"),
                    (source, snapshot) -> executeRollback(source, snapshot, false))))
                .then(Commands.literal("now").executes(observeCommand(context -> withId(context.getSource(),
                    getString(context, "uuid"), this::requestImmediateRollback))))))
            .then(Commands.literal("fullname").then(Commands.argument("folder", word())
                .executes(observeCommand(context -> withSnapshotFolder(context.getSource(),
                    getString(context, "folder"),
                    (source, snapshot) -> executeRollback(source, snapshot, false))))
                .then(Commands.literal("now").executes(observeCommand(context -> withSnapshotFolder(context.getSource(),
                    getString(context, "folder"), this::requestImmediateRollback))))))
            .then(Commands.argument("time", greedyString())
                .suggests(serverSuggestion(builder -> suggestSnapshots(builder, item -> item.createdAt().toString())))
                .executes(observeCommand(context -> {
                    var arg = getString(context, "time").strip();
                    if (arg.startsWith("y-") || arg.startsWith("n-")) return confirmImmediateRollback(context.getSource(), arg);
                    if (arg.endsWith(" now")) {
                        var timePart = arg.substring(0, arg.length() - 4).strip();
                        return withSnapshotTime(context.getSource(), timePart, this::requestImmediateRollback);
                    }
                    return withSnapshotTime(context.getSource(), arg,
                        (source, snapshot) -> executeRollback(source, snapshot, false));
                })));
    }

    private int requestImmediateRollback(CommandSourceStack source, BackupService.SnapshotInfo snapshot) {
        var session = workers;
        if (session == null) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "rollback.now.unavailable"));
            return 0;
        }
        var actor = CommandActor.of(source);
        var now = Instant.now();
        final UUID token;
        synchronized (session.rollbackNowPlans) {
            session.rollbackNowPlans.values().removeIf(plan -> !plan.expiresAt().isAfter(now));
            if (!session.rollbackNowPlans.containsKey(actor) && session.rollbackNowPlans.size() >= 64) {
                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "rollback.now.unavailable"));
                return 0;
            }
            token = UUID.randomUUID();
            session.rollbackNowPlans.put(actor, new RollbackNowPlan(token, snapshot, now.plusSeconds(300)));
        }
        Chat.line(source, Chat.Tone.WARNING,
            Chat.text(Translations.text(source, "rollback.now.preview")),
            Chat.copy(token.toString(), token.toString()));
        return 1;
    }

    private int confirmImmediateRollback(CommandSourceStack source, String confirmation) {
        var session = workers;
        if (session == null) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "rollback.now.unavailable"));
            return 0;
        }
        var actor = CommandActor.of(source);
        final RollbackNowPlan plan;
        synchronized (session.rollbackNowPlans) {
            plan = session.rollbackNowPlans.get(actor);
            if (plan == null || !plan.expiresAt().isAfter(Instant.now())
                || !(confirmation.equals("y-" + plan.token()) || confirmation.equals("n-" + plan.token()))) {
                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "rollback.now.invalid"));
                return 0;
            }
            session.rollbackNowPlans.remove(actor);
        }
        if (confirmation.startsWith("n-")) {
            Chat.line(source, Chat.Tone.INFO, Translations.text(source, "rollback.now.cancelled"));
            return 1;
        }
        return executeRollback(source, plan.snapshot(), true);
    }

    private int executeRollback(CommandSourceStack source, BackupService.SnapshotInfo snapshot, boolean immediateRestart) {
        if (snapshot.consistency() == BackupService.Consistency.RELAXED)
            Chat.line(source, Chat.Tone.WARNING, Translations.text(source, "notice.relaxed_restore"));
        return submit(source, new BackupRequest.Restore(snapshot.snapshot(), SOURCE), Set.of(), immediateRestart);
    }

    private LiteralArgumentBuilder<CommandSourceStack> snapshotSelection(
            String name, ToIntBiFunction<CommandSourceStack, BackupService.SnapshotInfo> action) {
        return Commands.literal(name)
            .then(snapshotUuid(action))
            .then(Commands.literal("fullname").then(Commands.argument("folder", word())
                .executes(observeCommand(context -> withSnapshotFolder(context.getSource(), getString(context, "folder"), action)))))
            .then(Commands.argument("time", greedyString())
                .suggests(serverSuggestion(builder -> suggestSnapshots(builder, item -> item.createdAt().toString())))
                .executes(observeCommand(context -> withSnapshotTime(context.getSource(), getString(context, "time"), action))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> snapshotUuid(
            ToIntBiFunction<CommandSourceStack, BackupService.SnapshotInfo> action) {
        return Commands.literal("fromuuid").then(Commands.argument("uuid", word())
            .executes(observeCommand(context -> withId(context.getSource(), getString(context, "uuid"), action))));
    }

    private CompletableFuture<Suggestions> suggestSnapshots(
            SuggestionsBuilder builder, Function<BackupService.SnapshotInfo, String> value) {
        var service = operator;
        if (service == null) return builder.buildFuture();
        var prefix = builder.getRemainingLowerCase();
        var matches = new LinkedHashSet<String>();
        return scanSnapshots(service, Optional.empty(), snapshot -> {
            var candidate = value.apply(snapshot);
            if (candidate.regionMatches(true, 0, prefix, 0, prefix.length())) matches.add(candidate);
            return matches.size() >= SUGGESTION_LIMIT;
        }).handle((result, failure) -> {
            if (failure == null && operator == service) matches.forEach(builder::suggest);
            return builder.build();
        }).toCompletableFuture();
    }

    private int withSnapshotTime(CommandSourceStack source, String text,
            ToIntBiFunction<CommandSourceStack, BackupService.SnapshotInfo> action) {
        final Instant time;
        try {
            time = Instant.parse(text);
        } catch (DateTimeParseException invalid) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.invalid_snapshot_time"));
            return 0;
        }
        return resolveSnapshot(source, snapshot -> time.equals(snapshot.createdAt()),
            "command.snapshot_time_not_found", action);
    }

    private static String snapshotFolderName(BackupService.SnapshotInfo snapshot) {
        // 与 Zstd 快照目录的命名规则一致
        return snapshot.createdAt().toString().replace(':', '-') + "--" + snapshot.snapshot().snapshotId();
    }

    private int withSnapshotFolder(CommandSourceStack source, String name,
            ToIntBiFunction<CommandSourceStack, BackupService.SnapshotInfo> action) {
        int separator = name.lastIndexOf("--");
        int time = name.indexOf('T') + 1;
        if (time > 0 && separator > time) {
            try {
                FabricOperations.parseId(name.substring(separator + 2));
                var instant = Instant.parse(name.substring(0, time) + name.substring(time, separator).replace('-', ':'));
                if ((instant.toString().replace(':', '-') + name.substring(separator)).equals(name)) {
                    return resolveSnapshot(source, snapshot -> snapshotFolderName(snapshot).equals(name),
                        "command.snapshot_folder_not_found", action);
                }
            } catch (IllegalArgumentException | DateTimeParseException invalid) {
                // 格式错误统一在下面报告
            }
        }
        Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.invalid_snapshot_folder"));
        return 0;
    }

    private int resolveSnapshot(CommandSourceStack source, Predicate<BackupService.SnapshotInfo> match,
            String notFound, ToIntBiFunction<CommandSourceStack, BackupService.SnapshotInfo> action) {
        var service = service(source);
        if (service == null) return 0;
        var matches = new ArrayList<BackupService.SnapshotInfo>(2);
        scanSnapshots(service, Optional.empty(), snapshot -> {
            if (match.test(snapshot)) matches.add(snapshot);
            return matches.size() == 2;
        }).whenComplete((result, failure) -> source.getServer().executeIfPossible(() -> {
            if (operator != service) return;
            if (failure != null || matches.size() != 1) {
                String key = failure != null ? "command.query_failed" : matches.isEmpty()
                    ? notFound : "command.snapshot_time_ambiguous";
                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, key));
                return;
            }
            action.applyAsInt(source, matches.get(0));
        }));
        Chat.line(source, Chat.Tone.INFO, Translations.text(source, "command.repository_accepted"));
        return 1;
    }

    private CompletionStage<Void> scanSnapshots(BackupService service, Optional<String> after,
            Predicate<BackupService.SnapshotInfo> stop) {
        return service.snapshots(REPOSITORY, new PageRequest(SNAPSHOT_LOOKUP_PAGE_SIZE, after)).thenCompose(page -> {
            for (var snapshot : page.items()) {
                if (stop.test(snapshot)) return CompletableFuture.completedFuture(null);
            }
            return page.next().isEmpty() || operator != service ? CompletableFuture.completedFuture(null) :
                scanSnapshots(service, page.next(), stop);
        });
    }

    /** 全量收集快照，供列表按创建时间排序展示；沿用 scanSnapshots 的分页遍历。 */
    private CompletionStage<List<BackupService.SnapshotInfo>> collectSnapshots(BackupService service,
            Optional<String> after, List<BackupService.SnapshotInfo> accumulated) {
        return service.snapshots(REPOSITORY, new PageRequest(SNAPSHOT_LOOKUP_PAGE_SIZE, after)).thenCompose(page -> {
            accumulated.addAll(page.items());
            return page.next().isEmpty() || operator != service ? CompletableFuture.completedFuture(accumulated) :
                collectSnapshots(service, page.next(), accumulated);
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> taskCommand(String name, boolean cancel) {
        var command = Commands.literal(name)
            .then(Commands.literal("fromid").then(Commands.argument("id", greedyString())
                .executes(observeCommand(context -> executeTaskCommand(context.getSource(), getString(context, "id"), cancel)))))
            .then(Commands.argument("time", greedyString())
                .suggests(serverSuggestion(builder -> suggestTasks(builder, cancel, task -> task.submittedAt().toString())))
                .executes(observeCommand(context -> taskByTime(context.getSource(), getString(context, "time"), cancel))));
        if (cancel) command
            .then(Commands.literal("rollback").executes(observeCommand(context -> cancelRollback(context.getSource(), false))))
            .then(Commands.literal("recovery").executes(observeCommand(context -> cancelRollback(context.getSource(), true))));
        return command;
    }

    private com.mojang.brigadier.builder.RequiredArgumentBuilder<CommandSourceStack, String> recoverySelector(
            boolean other, boolean clean) {
        return Commands.argument("point", greedyString())
            .suggests(serverSuggestion(builder -> {
                var active = server;
                if (active == null) return builder.buildFuture();
                var world = active.getWorldPath(LevelResource.ROOT);
                return CompletableFuture.supplyAsync(() -> {
                    try {
                        RecoveryPoints.suggestions(world.toRealPath(), other, builder.getRemaining()).forEach(builder::suggest);
                    } catch (IOException unavailable) {
                        LOG.log(System.Logger.Level.DEBUG, "Recovery completion unavailable", unavailable);
                    }
                    return builder.build();
                });
            })).executes(observeCommand(context -> recoveryCommand(context.getSource(), getString(context, "point"), other, clean)));
    }

    private int recoveryCommand(CommandSourceStack source, String selector, boolean other, boolean clean) {
        var active = server;
        if (active == null) return 0;
        var eventHost = host;
        var actor = source.getTextName();
        var path = active.getWorldPath(LevelResource.ROOT);
        CompletableFuture.runAsync(() -> {
            try {
                var world = path.toRealPath();
                boolean different = false;
                if (clean) {
                    RecoveryPoints.locked(() -> {
                        RecoveryPoints.clean(world, selector, other);
                        return null;
                    });
                } else {
                    different = WorldStartupGate.queueRecovery(world, selector, other);
                }
                String message = clean ? "recovery.cleaned" : different ? "recovery.forced" : "recovery.queued";
                reportOperation(eventHost, clean ? BackupEvent.Kind.RECOVERY_CLEANED : BackupEvent.Kind.RECOVERY_QUEUED,
                    actor);
                active.execute(() -> Chat.line(source, Chat.Tone.SUCCESS, Translations.text(source, message)));
            } catch (IOException | IllegalArgumentException failure) {
                LOG.log(System.Logger.Level.WARNING, "Recovery command failed", failure);
                active.execute(() -> Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "recovery.failed")));
            }
        });
        return 1;
    }

    private int cancelRollback(CommandSourceStack source, boolean recovery) {
        var running = server;
        if (running == null) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.service_unavailable"));
            return 0;
        }
        var world = running.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        var eventHost = host;
        var controller = restartController;
        var actor = source.getTextName();
        CompletableFuture.runAsync(() -> {
            try {
                boolean cancelled = controller != null
                    ? controller.cancelQueuedAndCountdown(recovery, eventHost, actor)
                    : WorldStartupGate.cancelQueuedRestore(world.toRealPath(), recovery);
                if (cancelled) reportOperation(eventHost,
                    recovery ? BackupEvent.Kind.CANCEL_RECOVERY : BackupEvent.Kind.CANCEL_ROLLBACK, actor);
                running.execute(() -> {
                    Chat.line(source, cancelled ? Chat.Tone.SUCCESS : Chat.Tone.FAILURE,
                        Translations.text(source, recovery
                            ? (cancelled ? "recovery.cancelled" : "recovery.missing")
                            : (cancelled ? "cancel.rollback_done" : "cancel.rollback_missing")));
                });
            } catch (IOException failure) {
                System.getLogger("BaruSikoZako").log(System.Logger.Level.WARNING, "Could not cancel queued rollback", failure);
                running.execute(() -> Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "cancel.rollback_failed")));
            }
        });
        return 1;
    }

    private static void reportOperation(BackupApiHost host, BackupEvent.Kind kind, String actor) {
        if (host != null && host.observations().listening())
            host.observations().publish(new BackupEvent.Operation(kind, actor, Optional.empty(), Optional.empty()));
    }

    private CompletableFuture<Suggestions> suggestTasks(SuggestionsBuilder builder, boolean cancel,
            Function<TimedTask, String> value) {
        var prefix = builder.getRemainingLowerCase();
        visibleTasks().stream()
            .filter(task -> !cancel || (task.state().phase() != TaskState.Phase.TERMINAL &&
                task.state().phase() != TaskState.Phase.COMMITTING))
            .map(value).filter(candidate -> candidate.regionMatches(true, 0, prefix, 0, prefix.length()))
            .distinct().limit(PAGE_SIZE).forEach(builder::suggest);
        return builder.buildFuture();
    }

    boolean isCapturing() {
        var current = capture;
        return current != null && current.isCapturing();
    }

    static BaruSikoZakoServer activeInstance() { return activeInstance; }
    MinecraftServer currentServer() { return server; }
    BackupApiHost.Binding operatorBinding() { return commandBinding; }
    BackupApiHost apiHost() { return host; }
    RollbackRestartController restartControl() { return restartController; }
    FabricOperations currentOperations() {
        var session = workers;
        return session == null ? null : session.operations;
    }
    java.util.concurrent.Executor backgroundExecutor() {
        var session = workers;
        return session == null ? null : session.integrations;
    }
    List<TimedTask> currentVisibleTasks() { return visibleTasks(); }

    private List<TimedTask> visibleTasks() {
        var binding = commandBinding;
        return binding == null ? List.of() : binding.tasks().stream()
            .sorted(Comparator.comparing(TimedTask::submittedAt).reversed()).toList();
    }

    private int listTasks(CommandSourceStack source, int page) {
        if (service(source) == null) return 0;
        var tasks = visibleTasks();
        if (tasks.isEmpty()) {
            Chat.line(source, Chat.Tone.INFO, Translations.text(source, "command.tasks_empty"));
            return 1;
        }
        int requested = Math.min(Math.max(1, page), 1024);
        int from = (requested - 1) * PAGE_SIZE;
        if (from >= tasks.size()) {
            Chat.line(source, Chat.Tone.INFO, Translations.text(source, "command.tasks_empty"));
            return 1;
        }
        int to = Math.min(tasks.size(), from + PAGE_SIZE);
        var blocks = new ArrayList<List<List<Chat.Piece>>>();
        for (var task : tasks.subList(from, to)) blocks.add(taskBlock(source, task));
        var navigation = new ArrayList<Chat.Piece>();
        if (requested > 1) navigation.add(Chat.suggest(Translations.text(source, "action.previous_page"),
            "/barusikozako task page " + (requested - 1)));
        if (tasks.size() > to) {
            if (!navigation.isEmpty()) navigation.add(Chat.text(" "));
            navigation.add(Chat.suggest(Translations.text(source, "action.next_page"),
                "/barusikozako task page " + (requested + 1)));
        }
        if (!navigation.isEmpty()) blocks.add(List.of(navigation));
        Chat.blocks(source, Chat.Tone.INFO, Translations.format(source, "command.tasks_page", requested), blocks);
        return 1;
    }

    /** 任务条目三行：时间/ID/操作人，状态与结果，操作按钮 */
    private static List<List<Chat.Piece>> taskBlock(CommandSourceStack source, TimedTask task) {
        var state = task.state();
        var first = new ArrayList<Chat.Piece>();
        first.add(Chat.copy(SNAPSHOT_TIME.format(task.submittedAt()), task.submittedAt().toString()));
        first.add(Chat.text(" · "));
        first.add(taskId(state.id().value()));
        first.add(Chat.text(" · "));
        first.addAll(operatorPieces(source, state.operator()));

        var second = new ArrayList<Chat.Piece>();
        second.add(Chat.text(taskLabel(source, state)));
        second.add(Chat.text(" · "));
        second.add(Chat.text(progressText(state)));
        state.result().ifPresent(result -> {
            second.add(Chat.text(" · "));
            second.addAll(summaryPieces(source, result));
        });

        var third = new ArrayList<Chat.Piece>();
        if (cancellable(state)) {
            third.add(Chat.suggest(Translations.text(source, "action.cancel"),
                "/barusikozako cancel fromid " + state.id().value()));
            third.add(Chat.text(" "));
        }
        third.add(Chat.suggest(Translations.text(source, "action.inspect"),
            "/barusikozako task fromid " + state.id().value()));
        return List.<List<Chat.Piece>>of(first, second, third);
    }

    private static boolean cancellable(TaskState state) {
        return state.phase() != TaskState.Phase.TERMINAL && state.phase() != TaskState.Phase.COMMITTING;
    }

    /** 任务 ID 以短格式显示，点击复制完整值 */
    private static Chat.Piece taskId(String id) {
        return Chat.copy(Chat.shortId(id), id);
    }

    private int taskByTime(CommandSourceStack source, String text, boolean cancel) {
        final Instant time;
        try {
            time = Instant.parse(text);
        } catch (DateTimeParseException invalid) {
            // 旧版允许直接输入带引号的任务 ID
            if (taskIdText(text).matches("[a-fA-F0-9-]{36}:[0-9]+")) return executeTaskCommand(source, text, cancel);
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.invalid_task_time"));
            return 0;
        }
        if (service(source) == null) return 0;
        var matches = visibleTasks().stream().filter(task -> time.equals(task.submittedAt())).limit(2).toList();
        if (matches.size() != 1) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source,
                matches.isEmpty() ? "command.task_unavailable" : "command.task_time_ambiguous"));
            return 0;
        }
        return executeTaskCommand(source, matches.get(0).state().id().value(), cancel);
    }

    private int executeTaskCommand(CommandSourceStack source, String text, boolean cancel) {
        String id = taskIdText(text);
        return cancel ? cancel(source, id) : task(source, id);
    }

    private static String taskIdText(String text) {
        return text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"") ?
            text.substring(1, text.length() - 1) : text;
    }

    private static String taskLabel(CommandSourceStack source, TaskState state) {
        return Translations.text(source, "task.operation." + state.operation().name().toLowerCase(Locale.ROOT)) + " · " +
            Translations.text(source, "task.phase." + state.phase().name().toLowerCase(Locale.ROOT));
    }

    /** 在模组初始化阶段创建默认配置，无需等待服务器启动完成。 */
    public static void bootstrapConfig() {
        try {
            ServerConfig.load(true);
        } catch (IOException | RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not create server configuration", failure);
        }
        try {
            ApiConfig.load(true);
        } catch (IOException | RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not create API configuration", failure);
        }
        try {
            BackupExclusions.ensureConfig(LoaderBridge.configDirectory().resolve("barusikozako"));
        } catch (IOException | RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not create backup ignore configuration", failure);
        }
        ProgressConfig.load(LoaderBridge.configDirectory().resolve("barusikozako"));
    }

    public synchronized void onServerStarted(MinecraftServer server) {
        if (workers != null) return;
        if (server.isDedicatedServer()) RollbackRestartController.cleanupConsumedRelaunchArguments();
        this.server = server;
        activeInstance = this;
        loadStartupInfo(server);
        var next = new WorldWorkers(WorldStartupGate.takeRestoreNotice(server.getWorldPath(LevelResource.ROOT)), server);
        workers = next;
        empty = false;
        // 启动时的初始人数只作为基线：初始空服不会产生 server.empty
        next.context.started(server.getPlayerList().getPlayerCount());
        next.integrations.execute(() -> start(server, next));
        notifyStartup();
    }

    private void loadStartupInfo(MinecraftServer server) {
        try {
            var config = ServerConfig.load(false);
            backupIntervalSeconds = config.backupIntervalSeconds();
            repositoryPath = ServerRepository.forBackend(config.backendKeyword(), server.getWorldPath(LevelResource.ROOT));
        } catch (IOException | RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not read startup configuration", failure);
        }
    }

    private void notifyStartup() {
        if (startupNoticeSent) return;
        startupNoticeSent = true;
        LOG.log(System.Logger.Level.INFO, startupNotice(null));
    }

    private String startupNotice(String language) {
        var config = LoaderBridge.configDirectory().resolve("barusikozako");
        var repository = repositoryPath == null
            ? Translations.languageText(language, "status.unknown")
            : displayPath(repositoryPath);
        return String.join("\n",
            String.format(Locale.ROOT, Translations.languageText(language, "notice.startup_config"), displayPath(config)),
            String.format(Locale.ROOT, Translations.languageText(language, "notice.startup_repository"), repository),
            Translations.languageText(language, "notice.startup_schedule"));
    }

    /** 向玩家播报启动信息表格，内容与服务器日志保持一致 */
    private void sendStartupNotice(CommandSourceStack source) {
        var config = LoaderBridge.configDirectory().resolve("barusikozako").toAbsolutePath().normalize();
        var rows = new ArrayList<Chat.Row>();
        rows.add(Chat.row(Translations.text(source, "label.config"), displayPath(config)));
        rows.add(Chat.row(Translations.text(source, "label.repository"), repositoryPath == null
            ? Translations.text(source, "status.unknown")
            : displayPath(repositoryPath)));
        rows.add(Chat.row(Translations.text(source, "label.schedule"),
            Translations.text(source, "notice.startup_schedule")));
        Chat.send(source, Chat.Tone.INFO, "BaruSikoZako " + LoaderBridge.productVersion(), rows);
    }

    /** 仅在版本标记缺失或与当前模组版本不一致时向首个上线管理员发送启动提示 */
    private boolean startupPromptDue() {
        var repository = repositoryPath;
        if (repository == null) return true;
        var marker = repository.resolve(".cache").resolve("admin_prompted_version");
        try {
            if (Files.notExists(marker)) return true;
            return !LoaderBridge.productVersion().equals(Files.readString(marker).strip());
        } catch (IOException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not read the startup notice version marker", failure);
            return true;
        }
    }

    /** 记录已提示的模组版本；失败只影响下次是否重复提示 */
    private void markStartupPrompted() {
        var repository = repositoryPath;
        if (repository == null) return;
        var cache = repository.resolve(".cache");
        var marker = cache.resolve("admin_prompted_version");
        try {
            Files.createDirectories(cache);
            Files.writeString(marker, LoaderBridge.productVersion(),
                java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                try {
                    Files.setAttribute(cache, "dos:hidden", true);
                } catch (IOException | UnsupportedOperationException ignored) {
                    // 无法设置隐藏属性时仍保留点号前缀目录
                }
            }
        } catch (IOException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not record the startup notice version", failure);
        }
    }

    public void onServerStopping() { stop(); }

    public void onServerStopped() {
        var previous = stoppingCapture;
        stoppingCapture = null;
        if (previous != null) previous.awaitCleanup();
    }

    public void tickStart(MinecraftServer server) { captureTick(server, WorldCapture.Edge.TICK_START); }

    public void tickEnd(MinecraftServer server) {
        captureTick(server, WorldCapture.Edge.TICK_END);
        var session = workers;
        // 每 tick 采样一次：人数只会在 tick 中变化，因此边沿不会漏检
        if (session != null) session.context.updatePlayers(server.getPlayerList().getPlayerCount());
        var display = progressDisplay;
        if (display != null) display.tick(server);
        var restart = restartController;
        if (restart != null) restart.tick(server);
        if (!firstPlayerNoticeSent) {
            for (var player : server.getPlayerList().getPlayers()) {
                var source = player.createCommandSourceStack();
                if (!GameCommandAccess.isAdministrator(source)) continue;
                // 客户端语言要等首个客户端信息包才有值，否则首条提示会用默认英文发送
                if (PlayerLanguage.get(player) == null) continue;
                firstPlayerNoticeSent = true;
                if (startupPromptDue()) {
                    sendStartupNotice(source);
                    markStartupPrompted();
                    LOG.log(System.Logger.Level.INFO, startupNotice(null));
                }
                break;
            }
        }
        if (session != null && session.startupFinished && operator == null
            && !server.isDedicatedServer() && !session.unavailableNoticeSent) {
            for (var player : server.getPlayerList().getPlayers()) {
                if (PlayerLanguage.get(player) == null) continue;
                var source = player.createCommandSourceStack();
                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "gui.backup.unavailable"));
                session.unavailableNoticeSent = true;
                break;
            }
        }
        if (session == null || session.restoreNotice == null) return;
        for (var player : server.getPlayerList().getPlayers()) {
            var language = PlayerLanguage.get(player);
            if (language == null || !session.restoreNoticeRecipients.add(player.getUUID())) continue;
            var source = player.createCommandSourceStack();
            var time = session.restoreNotice.snapshotTime();
            var timeRow = time.isPresent()
                ? Chat.row(Translations.text(source, "label.time"),
                    Chat.copy(time.orElseThrow().toString(), time.orElseThrow().toString()))
                : Chat.row(Translations.text(source, "label.time"),
                    Translations.text(source, "notice.snapshot_time_unavailable"));
            Chat.send(source, Chat.Tone.SUCCESS,
                Translations.format(source, session.restoreNotice.recovery() ? "notice.world_recovered" : "notice.world_restored",
                    server.getWorldData().getLevelName()),
                List.of(timeRow));
        }
    }

    private LiteralArgumentBuilder<CommandSourceStack> configCommand(
        String filename, Map<String, String> defaults, YamlSettings.Validator validator) {
        return configCommand(filename, defaults, validator, Function.identity());
    }

    private LiteralArgumentBuilder<CommandSourceStack> configCommand(
        String filename, Map<String, String> defaults, YamlSettings.Validator validator,
        Function<Map<String, String>, Map<String, String>> migrator) {
        return configTree(Commands.literal("config"), filename, defaults, validator, migrator);
    }

    private LiteralArgumentBuilder<CommandSourceStack> configTree(
        LiteralArgumentBuilder<CommandSourceStack> node, String filename, Map<String, String> defaults,
        YamlSettings.Validator validator, Function<Map<String, String>, Map<String, String>> migrator) {
        return node.executes(observeCommand(context -> configPath(context.getSource(), filename)))
            .then(Commands.literal("get").then(Commands.argument("key", word())
                .suggests(serverSuggestion(builder -> suggestConfigKeys(defaults, builder)))
                .executes(observeCommand(context -> configGet(context.getSource(), filename, defaults,
                    getString(context, "key"), migrator)))))
            .then(Commands.literal("set").then(Commands.argument("key", word())
                .suggests(serverSuggestion(builder -> suggestConfigKeys(defaults, builder)))
                .then(Commands.argument("value", greedyString()).executes(observeCommand(context -> {
                    var source = context.getSource();
                    var key = getString(context, "key");
                    var value = getString(context, "value");
                    try {
                        var active = workers;
                        if (active == null) return 0;
                        var eventHost = host;
                        var actor = source.getTextName();
                        active.integrations.execute(() -> {
                            try {
                                var file = LoaderBridge.configDirectory().resolve("barusikozako").resolve(filename + ".yml");
                                YamlSettings.change(file, defaults, key, value, validator, migrator);
                                reportOperation(eventHost, filename.equals("server") || filename.equals("api")
                                    ? BackupEvent.Kind.UPDATE_CONFIGURATION : BackupEvent.Kind.UPDATE_BACKEND_CONFIGURATION,
                                    actor);
                                Chat.line(source, Chat.Tone.SUCCESS, Translations.text(source, "command.config_saved"));
                            } catch (IOException | IllegalArgumentException failure) {
                                LOG.log(System.Logger.Level.WARNING, "Configuration rejected", failure);
                                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.config_rejected"));
                            }
                        });
                        return 1;
                    } catch (java.util.concurrent.RejectedExecutionException unavailable) {
                        return 0;
                    }
                })))));
    }

    private static java.util.concurrent.CompletableFuture<Suggestions> suggestConfigKeys(
            Map<String, String> defaults, SuggestionsBuilder builder) {
        defaults.keySet().stream().sorted().filter(key -> !YamlSettings.SCHEMA.equals(key))
            .filter(key -> key.startsWith(builder.getRemaining()))
            .forEach(builder::suggest);
        return builder.buildFuture();
    }

    private int configGet(CommandSourceStack source, String filename, Map<String, String> defaults, String key,
                          Function<Map<String, String>, Map<String, String>> migrator) {
        if (!defaults.containsKey(key)) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.format(source, "command.config_unknown", key));
            return 0;
        }
        var active = workers;
        if (active == null) return 0;
        try {
            active.integrations.execute(() -> {
                try {
                    var file = LoaderBridge.configDirectory().resolve("barusikozako").resolve(filename + ".yml");
                    var settings = migrator.apply(YamlSettings.load(file, defaults, false, () -> Map.of()));
                    Chat.line(source, Chat.Tone.INFO,
                        Translations.format(source, "command.config_value", key, settings.getOrDefault(key, defaults.get(key))));
                } catch (IOException | RuntimeException failure) {
                    LOG.log(System.Logger.Level.WARNING, "Could not read configuration", failure);
                    Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.config_read_failed"));
                }
            });
            return 1;
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            return 0;
        }
    }

    private static int configPath(CommandSourceStack source, String filename) {
        Chat.line(source, Chat.Tone.INFO, Translations.format(source, "command.config_path", filename));
        return 1;
    }

    private static String configuredBackend() {
        try {
            return ServerConfig.load(false).backendKeyword();
        } catch (IOException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not read selected backend", failure);
            return "";
        }
    }

    private int backendBackup(CommandSourceStack source, String backend, BackupRequest.BackupMode mode,
                              Optional<SnapshotRef> baseline) {
        if (!backend.equals(activeBackend)) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.format(source, "command.backend_inactive", backend));
            return 0;
        }
        return submitBackup(source, mode, baseline, Optional.empty());
    }

    private int submitBackup(CommandSourceStack source, BackupRequest.BackupMode mode, Optional<SnapshotRef> baseline,
                             Optional<String> note) {
        return submit(source, new BackupRequest.Backup(REPOSITORY, SOURCE,
            new BackupRequest.Trigger("command", "manual", snapshotMetadata(source, note)), mode, baseline));
    }

    /** 快照附加元信息：操作人、游戏版本、模组版本、后端版本与可选备注 */
    private Map<String, String> snapshotMetadata(CommandSourceStack source, Optional<String> note) {
        var metadata = new java.util.LinkedHashMap<>(runtimeMetadata());
        metadata.putAll(operatorMetadata(source));
        note.map(text -> text.strip())
            .filter(text -> !text.isEmpty())
            .ifPresent(text -> metadata.put("note", text.length() > 256 ? text.substring(0, 256) : text));
        return metadata;
    }

    private Map<String, String> runtimeMetadata() {
        var metadata = new java.util.LinkedHashMap<String, String>();
        var running = server;
        metadata.put("gameVersion", running == null ? "unknown" : running.getServerVersion());
        metadata.put("modVersion", LoaderBridge.productVersion());
        metadata.put("backendVersion", activeBackend.isEmpty() ? "unknown"
            : BackendRegistry.versions().getOrDefault(activeBackend, "unknown"));
        return metadata;
    }

    /** 记录备份操作人；控制台与命令方块没有玩家时由界面显示为 Server */
    private static Map<String, String> operatorMetadata(CommandSourceStack source) {
        return operator(source)
            .<Map<String, String>>map(value -> Map.of("operator", value.name(),
                "operatorUuid", value.id().map(java.util.UUID::toString).orElse("")))
            .orElse(Map.of());
    }

    /** 当前命令执行者；没有玩家实体时为空，界面按 Server 展示 */
    private static Optional<BackupService.BackupOperator> operator(CommandSourceStack source) {
        if (source.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)
            return Optional.of(new BackupService.BackupOperator(player.getScoreboardName(),
                Optional.of(player.getUUID())));
        return Optional.empty();
    }

    private void start(MinecraftServer server, WorldWorkers session) {
        try {
            var config = ServerConfig.load(true);
            var api = ApiConfig.loadForIntegrations();
            if (!BackendRegistry.registered().containsKey(config.backendKeyword())) {
                LOG.log(System.Logger.Level.INFO, "No selected backup backend installed: {0}", config.backendKeyword());
                return;
            }
            var backend = BackendRegistry.configure(config.backendKeyword(), true);
            var world = server.getWorldPath(LevelResource.ROOT).toRealPath();
            BackupApiHost running;
            synchronized (this) {
                if (workers != session) return;
                if (config.captureEnabled()) {
                    var staging = ServerRepository.defaultPath().resolveSibling("capture");
                    Files.createDirectories(staging);
                    capture = new WorldCapture(world, ServerRepository.checkPath(staging, world), config);
                }
                var progressCfg = ProgressConfig.load(LoaderBridge.configDirectory().resolve("barusikozako"));
                var restart = new RollbackRestartController(world, () -> server, progressCfg.rollback());
                restartController = restart;
                var operations = new FabricOperations(config, api, world, capture, backend,
                    server.isDedicatedServer() || WorldStartupGate.canRestoreClientWorld(world),
                    () -> server, restart);
                session.operations = operations;
                activeBackend = config.backendKeyword();
                backupIntervalSeconds = config.backupIntervalSeconds();
                repositoryPath = operations.repositoryPath();
                running = new BackupApiHost(operations);
                host = running;
                commandBinding = running.bind("server-operator", new Grant(Map.of(REPOSITORY, EnumSet.allOf(Right.class)),
                    Set.of(SOURCE), Set.of(SOURCE)));
                operator = commandBinding.service();
                progressDisplay = new BackupProgressDisplay(progressCfg,
                    this::visibleTasks, operations::relaxedCapture);
                if (config.backupIntervalSeconds() > 0) {
                    var scheduled = running.bind("server-scheduler", new Grant(Map.of(REPOSITORY, EnumSet.of(Right.BACKUP)),
                        Set.of(SOURCE), Set.of())).service();
                    scheduler = scheduled;
                    session.schedules.scheduleWithFixedDelay(() -> scheduledBackup(scheduled), config.backupIntervalSeconds(),
                        config.backupIntervalSeconds(), TimeUnit.SECONDS);
                }
                if (backend.maintenanceIntervalSeconds() > 0) {
                    session.maintenance.scheduleWithFixedDelay(() -> collect(running, operations), backend.maintenanceIntervalSeconds(),
                        backend.maintenanceIntervalSeconds(), TimeUnit.SECONDS);
                }
            }
            LOG.log(System.Logger.Level.INFO, "BaruSikoZako services ready");
            if (capture != null) LOG.log(System.Logger.Level.WARNING,
                "Online backups capture files while the server runs; cross-file state is not atomic");
            integrationAuthorization = api.authorization();
            integrationNotes = activateIntegrations(running, api, session);
        } catch (IOException | RuntimeException failure) {
            LOG.log(System.Logger.Level.ERROR, "BaruSikoZako unavailable: failed to load server configuration", failure);
        } finally {
            session.startupFinished = true;
        }
    }

    public static void captureWhileEmptyPaused(MinecraftServer server) {
        captureTick(server, WorldCapture.Edge.EMPTY_PAUSE);
    }

    private static void captureTick(MinecraftServer server, WorldCapture.Edge edge) {
        boolean noPlayers = server.getPlayerList().getPlayerCount() == 0;
        if (empty != noPlayers) empty = noPlayers;
        var current = capture;
        if (current != null) current.tick(server, edge);
    }

    private static void collect(BackupApiHost running, FabricOperations operations) {
        if (!empty) return;
        try {
            running.maintainIfIdle(allowed -> operations.collect(() -> empty && allowed.getAsBoolean()));
        } catch (java.io.InterruptedIOException yielded) {
            // 播放器活动、关闭或前台提交会抢占维护
        } catch (IOException | RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Repository maintenance did not complete", failure);
        }
    }

    /**
     * 激活所有被发现的集成。授权关闭时不做任何名单检查，并授予全部权限；
     * 开启时按 api.yml 的三份名单判定，未列名的集成只记录不激活。
     */
    private List<IntegrationNote> activateIntegrations(BackupApiHost host, ApiConfig api, WorldWorkers session) {
        var notes = new ArrayList<IntegrationNote>();
        var accepted = new java.util.HashSet<String>();
        boolean authorized = api.authorization();
        for (var entry : LoaderBridge.entries("barusikozako:backup_api", BackupIntegration.class)) {
            if (Thread.currentThread().isInterrupted()) break;
            String id = entry.owner();
            String version = entry.version();
            if (!accepted.add(id)) {
                LOG.log(System.Logger.Level.INFO, "Integration {0} is declared more than once; keeping the first", id);
                notes.add(new IntegrationNote(id, version, IntegrationNote.State.DUPLICATE, null));
                continue;
            }
            if (authorized && !api.integrations().contains(id)) {
                LOG.log(System.Logger.Level.WARNING,
                    "Integration {0} skipped: not listed in api.yml authorization.integrations", id);
                notes.add(new IntegrationNote(id, version, IntegrationNote.State.REJECTED, "authorization"));
                continue;
            }
            boolean maintenance = !authorized || api.maintenanceIntegrations().contains(id);
            var rights = EnumSet.of(Right.BACKUP, Right.VERIFY, Right.VIEW, Right.SUBSCRIBE, Right.CANCEL);
            if (maintenance) rights.addAll(EnumSet.of(Right.RESTORE, Right.DELETE, Right.OBSERVE_GLOBAL));
            var grant = new Grant(Map.of(REPOSITORY, rights), Set.of(SOURCE), maintenance ? Set.of(SOURCE) : Set.of());
            var binding = host.bind(id, grant);
            try {
                var integration = entry.value().get();
                if (integration == null) {
                    binding.close();
                    LOG.log(System.Logger.Level.WARNING, "Integration {0} did not provide an implementation", id);
                    notes.add(new IntegrationNote(id, version, IntegrationNote.State.FAILED, "no implementation"));
                    continue;
                }
                integration.onBackupService(binding.service());
                // 服务之后交付状态视图；旧扩展使用接口默认实现，二进制兼容
                try {
                    integration.onGameContext(session.context);
                } catch (Throwable failure) {
                    LOG.log(System.Logger.Level.WARNING,
                        "Integration {0} did not accept its game context ({1})", id, failure.getClass().getName());
                }
                LOG.log(System.Logger.Level.INFO, "Integration {0} activated (maintenance={1})", id, maintenance);
                notes.add(new IntegrationNote(id, version, IntegrationNote.State.ACTIVATED, null));
            } catch (Throwable failure) {
                binding.close();
                LOG.log(System.Logger.Level.WARNING, "Integration {0} failed to accept its backup API ({1})",
                    id, failure.getClass().getName());
                notes.add(new IntegrationNote(id, version, IntegrationNote.State.FAILED,
                    failure.getClass().getSimpleName()));
            }
        }
        // 全部集成拿到上下文之后再发布启动事件：注册发生在交付过程中，不会错过事件
        session.events.publishStarted();
        if (session.restoreNotice != null && session.restoreNotice.operation() != null)
            host.observations().publish(session.restoreNotice.operation());
        session.events.publishPlayerCount(session.context.getOnlinePlayerCount());
        return List.copyOf(notes);
    }

    private void stop() {
        BackupApiHost running;
        WorldWorkers session;
        WorldCapture current;
        BackupProgressDisplay display;
        RollbackRestartController restart;
        synchronized (this) {
            session = workers;
            workers = null;
            operator = null;
            commandBinding = null;
            scheduler = null;
            activeBackend = "";
            running = host;
            host = null;
            current = capture;
            capture = null;
            display = progressDisplay;
            progressDisplay = null;
            restart = restartController;
            restartController = null;
            if (activeInstance == this) activeInstance = null;
        }
        if (restart != null) restart.close();
        if (display != null) display.close();
        if (session != null) session.close();
        if (current != null) {
            stoppingCapture = current;
            current.close();
        }
        if (running != null) running.close();
    }

    private int status(CommandSourceStack source) {
        var product = LoaderBridge.productVersion();
        var state = operator == null ? "command.service_unavailable"
            : capture == null || !capture.available() ? "command.capture_unavailable" : "command.capture_enabled";
        var rows = new ArrayList<Chat.Row>();
        rows.add(Chat.row(Translations.text(source, "label.service"), Translations.text(source, state)));
        rows.add(Chat.row(Translations.text(source, "label.backend"), activeBackend.isEmpty()
            ? Translations.text(source, "status.backend_none") : activeBackend));
        rows.add(Chat.row(Translations.text(source, "label.repository"), repositoryPath == null
            ? Translations.text(source, "status.unknown")
            : displayPath(repositoryPath)));
        rows.add(Chat.row(Translations.text(source, "label.schedule"), backupIntervalSeconds > 0
            ? Translations.format(source, "status.schedule_every", backupIntervalSeconds)
            : Translations.text(source, "status.schedule_off")));
        if (lastBackupTime == null || lastBackupResult == null) {
            rows.add(Chat.row(Translations.text(source, "label.last_backup"),
                Translations.text(source, "status.none")));
        } else if (lastBackupResult instanceof TaskResult.BackupCommitted committed) {
            rows.add(Chat.row(Translations.text(source, "label.last_backup"),
                Chat.copy(SNAPSHOT_TIME.format(lastBackupTime), lastBackupTime.toString()),
                Chat.text(" · "), snapshotId(committed.snapshot().snapshotId())));
        } else {
            var value = new ArrayList<Chat.Piece>();
            value.add(Chat.copy(SNAPSHOT_TIME.format(lastBackupTime), lastBackupTime.toString()));
            value.add(Chat.text(" · "));
            value.addAll(summaryPieces(source, lastBackupResult));
            rows.add(Chat.row(Translations.text(source, "label.last_backup"),
                value.toArray(Chat.Piece[]::new)));
        }
        rows.add(Chat.row(Translations.text(source, "label.config"),
            displayPath(LoaderBridge.configDirectory().resolve("barusikozako"))));
        Chat.send(source, Chat.Tone.INFO, "BaruSikoZako " + product, rows);
        return 1;
    }

    /** 打印本体、API、已注册后端与集成激活情况的版本信息 */
    private int version(CommandSourceStack source) {
        var rows = new ArrayList<Chat.Row>();
        rows.add(Chat.row(Translations.text(source, "label.mod_version"), LoaderBridge.productVersion()));
        var api = LoaderBridge.apiVersion();
        if (api != null) rows.add(Chat.row(Translations.text(source, "label.api_version"), api));
        var versions = BackendRegistry.versions();
        var backends = versions.entrySet().stream()
            .map(entry -> entry.getKey() + " " + entry.getValue()).toList();
        rows.add(Chat.row(Translations.text(source, "label.backends"),
            backends.isEmpty() ? Translations.text(source, "status.none") : String.join(" · ", backends)));
        rows.add(Chat.row(Translations.text(source, "label.authorization"),
            Translations.text(source, integrationAuthorization ? "state.enabled" : "state.disabled")));
        var notes = integrationNotes;
        var activated = notes.stream().filter(note -> note.state() == IntegrationNote.State.ACTIVATED)
            .map(BaruSikoZakoServer::integrationLabel).toList();
        rows.add(Chat.row(Translations.text(source, "label.integrations"),
            activated.isEmpty() ? Translations.text(source, "status.none") : String.join(" · ", activated)));
        var rejected = notes.stream().filter(note -> note.state() != IntegrationNote.State.ACTIVATED)
            .map(note -> integrationLabel(note) + " (" + integrationState(source, note) + ")").toList();
        rows.add(Chat.row(Translations.text(source, "label.integrations_rejected"),
            rejected.isEmpty() ? Translations.text(source, "status.none") : String.join(" · ", rejected)));
        Chat.send(source, Chat.Tone.INFO, Translations.text(source, "chat.title.version"), rows);
        return 1;
    }

    private static String integrationLabel(IntegrationNote note) {
        return note.version() == null || note.version().isBlank() ? note.id() : note.id() + " " + note.version();
    }

    private static String integrationState(CommandSourceStack source, IntegrationNote note) {
        return switch (note.state()) {
            case ACTIVATED -> Translations.text(source, "state.activated");
            case REJECTED -> Translations.text(source, "state.rejected");
            case DUPLICATE -> Translations.text(source, "state.duplicate");
            case FAILED -> Translations.format(source, "state.failed_detail",
                note.detail() == null ? "?" : note.detail());
        };
    }

    /** 已注册后端的标识与版本 */
    private static int listVersionBackends(CommandSourceStack source) {
        var lines = new ArrayList<String>();
        BackendRegistry.versions().forEach((name, version) -> lines.add(name + " " +
            (version == null || version.isBlank() ? Translations.text(source, "status.unknown") : version)));
        if (lines.isEmpty()) lines.add(Translations.text(source, "status.none"));
        Chat.lines(source, Chat.Tone.INFO, Translations.text(source, "chat.title.version_backends"), lines);
        return 1;
    }

    /** 本体与公共 API 的版本 */
    private static int listVersionMod(CommandSourceStack source) {
        var lines = new ArrayList<String>();
        lines.add(Translations.text(source, "label.mod_version") + ": " + LoaderBridge.productVersion());
        var api = LoaderBridge.apiVersion();
        if (api != null) lines.add(Translations.text(source, "label.api_version") + ": " + api);
        Chat.lines(source, Chat.Tone.INFO, Translations.text(source, "chat.title.version_mod"), lines);
        return 1;
    }

    /** 所有被发现的拓展及其激活状态 */
    private int listVersionExtensions(CommandSourceStack source) {
        var lines = new ArrayList<String>();
        for (var note : integrationNotes) {
            lines.add(integrationLabel(note) + " · " + integrationState(source, note));
        }
        if (lines.isEmpty()) lines.add(Translations.text(source, "status.none"));
        Chat.lines(source, Chat.Tone.INFO, Translations.text(source, "chat.title.version_extensions"), lines);
        return 1;
    }

    /** 相对于游戏根目录显示路径，无法相对化时回退为绝对路径 */
    private String displayPath(Path path) {
        var absolute = path.toAbsolutePath().normalize();
        var current = server;
        if (current == null) return absolute.toString();
        var root = current.getWorldPath(LevelResource.ROOT).getParent();
        if (root == null) return absolute.toString();
        var base = root.toAbsolutePath().normalize();
        if (!absolute.startsWith(base)) return absolute.toString();
        var relative = base.relativize(absolute).toString().replace('\\', '/');
        return relative.isEmpty() ? "." : relative;
    }

    private void scheduledBackup(BackupService service) {
        if (service != scheduler) return;
        var request = new BackupRequest.Backup(REPOSITORY, SOURCE,
            new BackupRequest.Trigger("schedule", "periodic", runtimeMetadata()));
        var submission = service.submit(request);
        if (submission instanceof BackupService.Submission.Accepted accepted) {
            accepted.completion().whenComplete((result, failure) -> {
                lastBackupTime = Instant.now();
                if (failure != null) {
                    LOG.log(System.Logger.Level.WARNING,
                        "Scheduled backup " + accepted.id().value() + " failed", failure);
                    notifyAdmins("notice.scheduled_failed");
                    return;
                }
                lastBackupResult = result;
                var summary = summarize(null, result);
                if (result instanceof TaskResult.Failed || result instanceof TaskResult.CommitUncertain) {
                    LOG.log(System.Logger.Level.WARNING, "Scheduled backup {0} failed: {1}", accepted.id().value(), summary);
                    notifyAdmins("notice.scheduled_failed");
                } else {
                    LOG.log(System.Logger.Level.INFO, "Scheduled backup {0}: {1}", accepted.id().value(), summary);
                }
            });
        } else {
            LOG.log(System.Logger.Level.WARNING, "Scheduled backup rejected: {0}", rejection(null, submission));
            notifyAdmins("notice.scheduled_rejected");
        }
    }

    private void notifyAdmins(String key) {
        var running = server;
        if (running == null) return;
        for (var player : running.getPlayerList().getPlayers()) {
            var source = player.createCommandSourceStack();
            if (!GameCommandAccess.isAdministrator(source)) continue;
            Chat.line(source, Chat.Tone.WARNING, Translations.playerText(player, key));
        }
    }

    private int list(CommandSourceStack source, int page) {
        var service = service(source);
        if (service == null) return 0;
        int requested = Math.min(Math.max(1, page), 1024);
        collectSnapshots(service, Optional.empty(), new ArrayList<>()).whenComplete((snapshots, failure) -> {
            if (failure != null) {
                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.query_failed"));
                return;
            }
            var items = snapshots.stream()
                .sorted(Comparator.comparing(BackupService.SnapshotInfo::createdAt).reversed())
                .toList();
            int from = (requested - 1) * PAGE_SIZE;
            if (from >= items.size()) {
                Chat.line(source, Chat.Tone.INFO, Translations.text(source, "command.snapshots_empty"));
                return;
            }
            int to = Math.min(items.size(), from + PAGE_SIZE);
            var blocks = new ArrayList<List<List<Chat.Piece>>>();
            for (var entry : items.subList(from, to)) blocks.add(snapshotBlock(source, entry));
            var navigation = new ArrayList<Chat.Piece>();
            if (requested > 1) navigation.add(Chat.suggest(Translations.text(source, "action.previous_page"),
                "/barusikozako list page " + (requested - 1)));
            if (items.size() > to) {
                if (!navigation.isEmpty()) navigation.add(Chat.text(" "));
                navigation.add(Chat.suggest(Translations.text(source, "action.next_page"),
                    "/barusikozako list page " + (requested + 1)));
            }
            if (!navigation.isEmpty()) blocks.add(List.of(navigation));
            Chat.blocks(source, Chat.Tone.INFO,
                Translations.format(source, "command.snapshots_page", requested), blocks);
        });
        Chat.line(source, Chat.Tone.INFO, Translations.text(source, "command.repository_accepted"));
        return 1;
    }

    /** 快照条目三行：时间/UUID/操作人，类型/约束/体积/耗时，操作按钮 */
    private static List<List<Chat.Piece>> snapshotBlock(CommandSourceStack source, BackupService.SnapshotInfo entry) {
        var first = new ArrayList<Chat.Piece>();
        first.add(Chat.copy(SNAPSHOT_TIME.format(entry.createdAt()), entry.createdAt().toString()));
        first.add(Chat.text(" · "));
        first.add(snapshotId(entry.snapshot().snapshotId()));
        first.add(Chat.text(" · "));
        first.addAll(operatorPieces(source, entry.operator()));

        var second = new ArrayList<Chat.Piece>();
        second.add(Chat.text(entry.layout()
            .map(layout -> Translations.text(source, "snapshot.layout." + layout.name().toLowerCase(Locale.ROOT)))
            .orElse("—")));
        boolean relaxed = entry.consistency() == BackupService.Consistency.RELAXED;
        second.add(Chat.colored(Translations.text(source,
            relaxed ? "consistency.short.relaxed" : "consistency.short.strict"), relaxed ? 0xFFFF55 : 0x55FF55));
        var size = entry.archiveBytes().isPresent() ? entry.archiveBytes() : entry.logicalBytes();
        second.add(Chat.text(" · "));
        second.add(Chat.text(size.isPresent() ? bytes(size.getAsLong()) : "—"));
        second.add(Chat.text(" · "));
        second.add(Chat.text(entry.elapsed().map(ConfigUnits::formatDuration).orElse("—")));

        String id = entry.snapshot().snapshotId();
        var third = List.of(
            snapshotAction(source, "action.detail", "detail", id),
            Chat.text(" "),
            snapshotAction(source, "action.rollback", "rollback", id),
            Chat.text(" "),
            snapshotAction(source, "action.verify", "verify", id),
            Chat.text(" "),
            snapshotAction(source, "action.delete", "delete", id));
        return List.<List<Chat.Piece>>of(first, second, third);
    }

    private static Chat.Piece snapshotAction(CommandSourceStack source, String key, String command, String id) {
        return Chat.suggest(Translations.text(source, key), "/barusikozako " + command + " fromuuid " + id);
    }

    /** 快照详细信息：基础展示字段与备份时记录的运行环境 */
    private static int detail(CommandSourceStack source, BackupService.SnapshotInfo entry) {
        var rows = new ArrayList<Chat.Row>();
        rows.add(Chat.row(Translations.text(source, "label.time"),
            Chat.copy(SNAPSHOT_TIME.format(entry.createdAt()), entry.createdAt().toString())));
        rows.add(Chat.row(Translations.text(source, "label.snapshot"),
            snapshotId(entry.snapshot().snapshotId())));
        rows.add(Chat.row(Translations.text(source, "label.operator"),
            operatorPieces(source, entry.operator()).toArray(Chat.Piece[]::new)));
        rows.add(Chat.row(Translations.text(source, "label.layout"), entry.layout()
            .map(layout -> Translations.text(source, "snapshot.layout." + layout.name().toLowerCase(Locale.ROOT)))
            .orElse("—")));
        rows.add(Chat.row(Translations.text(source, "label.consistency"),
            Translations.text(source, "consistency." + entry.consistency().name().toLowerCase(Locale.ROOT))));
        var size = entry.archiveBytes().isPresent() ? entry.archiveBytes() : entry.logicalBytes();
        rows.add(Chat.row(Translations.text(source, "label.size"),
            size.isPresent() ? bytes(size.getAsLong()) : "—"));
        rows.add(Chat.row(Translations.text(source, "label.elapsed"),
            entry.elapsed().map(ConfigUnits::formatDuration).orElse("—")));
        var metadata = entry.trigger().map(BackupRequest.Trigger::metadata).orElse(Map.of());
        rows.add(Chat.row(Translations.text(source, "label.game_version"),
            metadata.getOrDefault("gameVersion", "unknown")));
        rows.add(Chat.row(Translations.text(source, "label.mod_version"),
            metadata.getOrDefault("modVersion", "unknown")));
        rows.add(Chat.row(Translations.text(source, "label.backend_version"),
            metadata.getOrDefault("backendVersion", "unknown")));
        String id = entry.snapshot().snapshotId();
        rows.add(Chat.row(Translations.text(source, "label.action"),
            snapshotAction(source, "action.rollback", "rollback", id),
            Chat.text(" "),
            snapshotAction(source, "action.verify", "verify", id),
            Chat.text(" "),
            snapshotAction(source, "action.delete", "delete", id)));
        Chat.send(source, Chat.Tone.INFO, Translations.text(source, "chat.title.detail"), rows);
        return 1;
    }

    /** 快照 UUID 以短格式显示，点击复制完整值 */
    private static Chat.Piece snapshotId(String id) {
        return Chat.copy(Chat.shortId(id), id);
    }

    /** 忽略规则行：文件来源灰色，规则内容保持默认颜色 */
    private static List<Chat.Piece> rulePieces(String line) {
        int separator = line.indexOf(": ");
        if (separator < 0) return List.of(Chat.text(line));
        return List.of(Chat.colored(line.substring(0, separator + 2), 0xAAAAAA),
            Chat.text(line.substring(separator + 2)));
    }

    /** 操作人显示为「玩家名#截断UUID」，两段分别可复制；缺少记录时显示 Server */
    private static List<Chat.Piece> operatorPieces(CommandSourceStack source,
            Optional<BackupService.BackupOperator> operator) {
        if (operator.isEmpty()) return List.of(Chat.colored(Translations.text(source, "operator.server"), 0xAAAAAA));
        var value = operator.orElseThrow();
        var pieces = new ArrayList<Chat.Piece>(3);
        pieces.add(Chat.copy(value.name(), value.name()));
        value.id().ifPresent(id -> {
            pieces.add(Chat.text("#"));
            pieces.add(Chat.copy(Chat.shortId(id.toString()), id.toString()));
        });
        return pieces;
    }

    /** 从触发器元数据读取操作人；旧快照没有记录时返回空值 */
    private static Optional<BackupService.BackupOperator> operator(BackupRequest.Trigger trigger) {
        var name = trigger.metadata().get("operator");
        if (name == null || name.isBlank()) return Optional.empty();
        java.util.UUID id = null;
        try {
            var value = trigger.metadata().get("operatorUuid");
            if (value != null) id = java.util.UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            // 操作人名仍可展示
        }
        return Optional.of(new BackupService.BackupOperator(name, Optional.ofNullable(id)));
    }

    private int submit(CommandSourceStack source, BackupRequest request) {
        return submit(source, request, Set.of(), false);
    }

    private int submit(CommandSourceStack source, BackupRequest request, Set<String> confirmedDeleteSnapshots) {
        return submit(source, request, confirmedDeleteSnapshots, false);
    }

    private int submit(CommandSourceStack source, BackupRequest request, Set<String> confirmedDeleteSnapshots,
                       boolean immediateRestart) {
        var service = service(source);
        if (service == null) return 0;
        var binding = commandBinding;
        final BackupService.Submission submission;
        if (binding == null) {
            submission = service.submit(request, operator(source));
        } else if (request instanceof BackupRequest.Delete delete && !confirmedDeleteSnapshots.isEmpty()) {
            submission = binding.submitConfirmedDelete(delete, confirmedDeleteSnapshots, operator(source));
        } else {
            submission = binding.submit(request, rules -> {
                if (!(source.getEntity() instanceof net.minecraft.server.level.ServerPlayer)) return;
                var notice = io.github.zct_studio.barusikozako.runtime.host.RuleNotice.forPlayer(rules,
                    Translations.format(source, "command.ignore_rules", rules.size()),
                    Translations.text(source, "command.ignore_rules_more")).split("\n");
                var lines = new ArrayList<List<Chat.Piece>>();
                for (int index = 1; index < notice.length; index++) lines.add(rulePieces(notice[index]));
                Chat.richLines(source, Chat.Tone.INFO, notice[0], lines);
            }, operator(source));
        }
        if (submission instanceof BackupService.Submission.Accepted accepted) {
            var display = progressDisplay;
            if (display != null && (request.kind() == BackupRequest.Kind.BACKUP ||
                request.kind() == BackupRequest.Kind.VERIFY) &&
                source.getEntity() instanceof net.minecraft.server.level.ServerPlayer player) {
                display.track(accepted.id(), player);
            }
            accepted.completion().whenComplete((result, failure) -> {
                if (failure != null) {
                    Chat.line(source, Chat.Tone.FAILURE,
                        Chat.text(Translations.text(source, "command.task_delivery_failed_prefix")),
                        taskId(accepted.id().value()));
                } else {
                    if (request instanceof BackupRequest.Backup) {
                        lastBackupTime = Instant.now();
                        lastBackupResult = result;
                    }
                    sendResult(source, service, accepted.id(), request, result);
                    if (result instanceof TaskResult.RestoreQueued) {
                        var restart = restartController;
                        if (restart != null && (immediateRestart || restart.isAutoRestartEnabled())) {
                            UUID initiatorId = operator(source).flatMap(BackupService.BackupOperator::id).orElse(null);
                            try {
                                var outcome = restart.request(source.getTextName(), initiatorId, immediateRestart);
                                var eventHost = host;
                                if (outcome == BackupService.RestartResult.REQUESTED) {
                                    reportOperation(eventHost, BackupEvent.Kind.ROLLBACK_RESTART_REQUESTED, source.getTextName());
                                } else if (outcome == BackupService.RestartResult.FAILED) {
                                    reportOperation(eventHost, BackupEvent.Kind.ROLLBACK_RESTART_FAILED, source.getTextName());
                                    Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "rollback.restart.failed"));
                                } else if (outcome == BackupService.RestartResult.UNSUPPORTED && immediateRestart) {
                                    Chat.line(source, Chat.Tone.WARNING, Translations.text(source, "rollback.restart.unsupported"));
                                } else if (outcome == BackupService.RestartResult.ALREADY_REQUESTED) {
                                    Chat.line(source, Chat.Tone.WARNING, Translations.text(source, "rollback.restart.already_requested"));
                                }
                            } catch (IOException restartError) {
                                LOG.log(System.Logger.Level.WARNING, "Could not request rollback restart", restartError);
                                Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "rollback.restart.failed"));
                            }
                        }
                    }
                }
            });
            String key = request.kind() == BackupRequest.Kind.BACKUP ? "command.backup_requested_prefix" :
                request.kind() == BackupRequest.Kind.RESTORE ? "command.rollback_requested_prefix" :
                    "command.task_requested_prefix";
            Chat.line(source, Chat.Tone.SUCCESS, Chat.text(Translations.text(source, key)),
                taskId(accepted.id().value()));
            return 1;
        }
        Chat.line(source, Chat.Tone.FAILURE,
            Translations.format(source, "command.request_rejected", rejection(source, submission)));
        return 0;
    }

    /** 以表格形式播报任务结果；聊天中只展示短标识符，完整 UUID 保留给日志与命令 */
    private static void sendResult(CommandSourceStack source, BackupService service, TaskId id,
                                   BackupRequest request, TaskResult result) {
        var rows = new ArrayList<Chat.Row>();
        rows.add(Chat.row(Translations.text(source, "label.task"), taskId(id.value())));
        Chat.Tone tone;
        String title;
        if (result instanceof TaskResult.BackupCommitted committed) {
            boolean relaxed = committed.relaxedFiles() > 0;
            tone = relaxed ? Chat.Tone.WARNING : Chat.Tone.SUCCESS;
            title = Translations.text(source, relaxed ? "chat.result.backup_relaxed" : "completion.backup");
            rows.add(Chat.row(Translations.text(source, "label.snapshot"),
                snapshotId(committed.snapshot().snapshotId())));
            if (request instanceof BackupRequest.Backup backup)
                rows.add(Chat.row(Translations.text(source, "label.operator"),
                    operatorPieces(source, operator(backup.trigger())).toArray(Chat.Piece[]::new)));
            if (relaxed) rows.add(Chat.row(Translations.text(source, "label.differences"),
                Integer.toString(committed.relaxedFiles())));
            committed.logicalBytes().ifPresent(size ->
                rows.add(Chat.row(Translations.text(source, "label.original"), bytes(size))));
            committed.archiveBytes().ifPresent(size ->
                rows.add(Chat.row(Translations.text(source, "label.archive"), bytes(size))));
            if (committed.logicalBytes().isPresent() && committed.archiveBytes().isPresent()) {
                long logical = committed.logicalBytes().getAsLong();
                long archive = committed.archiveBytes().getAsLong();
                if (logical > archive)
                    rows.add(Chat.row(Translations.text(source, "label.saved"), bytes(logical - archive)));
            }
        } else if (result instanceof TaskResult.VerificationComplete verified) {
            tone = Chat.Tone.SUCCESS;
            title = Translations.text(source, "completion.verify");
            if (request instanceof BackupRequest.Verify verify)
                rows.add(Chat.row(Translations.text(source, "label.snapshot"),
                    snapshotId(verify.snapshot().snapshotId())));
            rows.add(Chat.row(Translations.text(source, "label.entries"), Long.toString(verified.entries())));
            rows.add(Chat.row(Translations.text(source, "label.verified"), bytes(verified.bytes())));
        } else if (result instanceof TaskResult.Failed failed) {
            tone = Chat.Tone.FAILURE;
            title = Translations.text(source, "chat.result.failed");
            rows.add(Chat.row(Translations.text(source, "label.reason"), failureText(source, failed.reason())));
        } else if (result instanceof TaskResult.Cancelled) {
            tone = Chat.Tone.WARNING;
            title = Translations.text(source, "chat.result.cancelled");
            rows.add(Chat.row(Translations.text(source, "label.result"),
                Translations.text(source, "result.cancelled")));
        } else if (result instanceof TaskResult.CommitUncertain) {
            tone = Chat.Tone.WARNING;
            title = Translations.text(source, "chat.result.uncertain");
            rows.add(Chat.row(Translations.text(source, "label.result"),
                Translations.text(source, "result.uncertain")));
        } else if (result instanceof TaskResult.RestoreQueued queued) {
            tone = Chat.Tone.SUCCESS;
            title = Translations.text(source, "chat.result.restore_queued");
            rows.add(Chat.row(Translations.text(source, "label.snapshot"),
                snapshotId(queued.snapshot().snapshotId())));
            rows.add(Chat.row(Translations.text(source, "label.result"),
                Translations.text(source, "chat.note.restore")));
        } else if (result instanceof TaskResult.Restored restored) {
            tone = Chat.Tone.SUCCESS;
            title = Translations.text(source, "chat.result.restored");
            rows.add(Chat.row(Translations.text(source, "label.snapshot"),
                snapshotId(restored.snapshot().snapshotId())));
        } else if (result instanceof TaskResult.Deleted deleted) {
            tone = Chat.Tone.SUCCESS;
            title = Translations.text(source, "chat.result.deleted");
            rows.add(Chat.row(Translations.text(source, "label.snapshot"),
                snapshotId(deleted.snapshot().snapshotId())));
        } else {
            tone = Chat.Tone.INFO;
            title = Translations.text(source, "result.completed");
        }
        var elapsed = result instanceof TaskResult.BackupCommitted committed && committed.elapsed().isPresent()
            ? committed.elapsed() : service.task(id).map(TaskState::elapsed);
        elapsed.ifPresent(duration ->
            rows.add(Chat.row(Translations.text(source, "label.elapsed"), ConfigUnits.formatDuration(duration))));
        Chat.send(source, tone, title, rows);
    }

    /** 任务查询使用的简短结果说明；快照标识符显示截断值但点击复制完整值 */
    private static List<Chat.Piece> summaryPieces(CommandSourceStack source, TaskResult result) {
        if (result instanceof TaskResult.BackupCommitted committed) {
            var pieces = new ArrayList<Chat.Piece>();
            pieces.add(Chat.text(Translations.text(source, "summary.backup_prefix")));
            pieces.add(snapshotId(committed.snapshot().snapshotId()));
            if (committed.relaxedFiles() > 0) pieces.add(Chat.text(Translations.format(source,
                "summary.backup_relaxed_suffix", committed.relaxedFiles())));
            return pieces;
        }
        if (result instanceof TaskResult.RestoreQueued queued) return List.of(
            Chat.text(Translations.text(source, "summary.restore_prefix")),
            snapshotId(queued.snapshot().snapshotId()));
        if (result instanceof TaskResult.Deleted deleted) return List.of(
            Chat.text(Translations.text(source, "summary.deleted_prefix")),
            snapshotId(deleted.snapshot().snapshotId()));
        if (result instanceof TaskResult.VerificationComplete verified) return List.of(
            Chat.text(Translations.format(source, "result.verified", verified.entries(), verified.bytes())));
        if (result instanceof TaskResult.Restored) return List.of(
            Chat.text(Translations.text(source, "chat.result.restored")));
        if (result instanceof TaskResult.Failed failed) return List.of(
            Chat.text(failureText(source, failed.reason())));
        if (result instanceof TaskResult.CommitUncertain) return List.of(
            Chat.text(Translations.text(source, "result.uncertain")));
        if (result instanceof TaskResult.Cancelled) return List.of(
            Chat.text(Translations.text(source, "result.cancelled")));
        return List.of(Chat.text(Translations.text(source, "result.completed")));
    }

    /** 失败原因的本地化文本；原生访问与目录刷新失败给出完整处置建议 */
    private static String failureText(CommandSourceStack source, TaskResult.Failure reason) {
        return switch (reason) {
            case NATIVE_ACCESS_DENIED -> Translations.text(source, "failure.native_access_denied");
            case DIRECTORY_SYNC_FAILED -> Translations.text(source, "failure.directory_sync_failed");
            default -> Translations.text(source, "failure." + reason.name().toLowerCase(Locale.ROOT));
        };
    }

    /** 容量按二进制进位格式化，与进度显示保持一致 */
    private static String bytes(long value) {
        return ConfigUnits.formatBytes(value, ConfigUnits.SizeUnit.BINARY, 2);
    }

    /** 任务进度文本；总量未知时只显示已处理容量 */
    private static String progressText(TaskState state) {
        var processed = ConfigUnits.formatBytes(state.processedBytes(), ConfigUnits.SizeUnit.BINARY, 2);
        return state.totalBytes().isPresent()
            ? processed + " / " + ConfigUnits.formatBytes(state.totalBytes().getAsLong(),
                ConfigUnits.SizeUnit.BINARY, 2)
            : processed;
    }

    private static String rejection(CommandSourceStack source, BackupService.Submission submission) {
        var reason = ((BackupService.Submission.Rejected) submission).reason();
        return Translations.text(source, "rejection." + reason.name().toLowerCase(Locale.ROOT));
    }

    private static String summarize(CommandSourceStack source, TaskResult result) {
        if (result instanceof TaskResult.VerificationComplete verified) {
            return Translations.format(source, "result.verified", verified.entries(), verified.bytes());
        }
        if (result instanceof TaskResult.BackupCommitted committed) {
            var elapsed = committed.elapsed().map(value -> " · " + Translations.format(source, "result.elapsed", value.toMillis())).orElse("");
            var size = committed.archiveBytes().isPresent() ?
                " · " + Translations.format(source, "result.archive_bytes", committed.archiveBytes().getAsLong()) :
                committed.logicalBytes().isPresent() ?
                    " · " + Translations.format(source, "result.logical_bytes", committed.logicalBytes().getAsLong()) : "";
            return Translations.format(source, "result.backup_committed", committed.snapshot().snapshotId(), elapsed, size);
        }
        if (result instanceof TaskResult.RestoreQueued value) {
            return Translations.format(source, "result.restore_queued", value.snapshot().snapshotId());
        }
        if (result instanceof TaskResult.Deleted deleted) {
            return Translations.format(source, "result.deleted", deleted.snapshot().snapshotId());
        }
        if (result instanceof TaskResult.Failed failed) {
            return switch (failed.reason()) {
                case NATIVE_ACCESS_DENIED, DIRECTORY_SYNC_FAILED -> failureText(source, failed.reason());
                default -> Translations.format(source, "result.failed", failureText(source, failed.reason()));
            };
        }
        if (result instanceof TaskResult.CommitUncertain) {
            return Translations.text(source, "result.uncertain");
        }
        if (result instanceof TaskResult.Cancelled) {
            return Translations.text(source, "result.cancelled");
        }
        return Translations.text(source, "result.completed");
    }

    private int cancel(CommandSourceStack source, String id) {
        var service = service(source);
        if (service == null) return 0;
        if (id.isBlank() || id.length() > 64) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.invalid_task"));
            return 0;
        }
        var result = service.cancel(new TaskId(id));
        var tone = result == BackupService.Cancellation.REQUESTED ? Chat.Tone.SUCCESS
            : result == BackupService.Cancellation.TOO_LATE ? Chat.Tone.WARNING : Chat.Tone.FAILURE;
        Chat.line(source, tone, Translations.text(source, "cancel." + result.name().toLowerCase(Locale.ROOT)));
        return result == BackupService.Cancellation.REQUESTED ? 1 : 0;
    }

    private int task(CommandSourceStack source, String id) {
        var service = service(source);
        if (service == null) return 0;
        if (id.isBlank() || id.length() > 64) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.invalid_task"));
            return 0;
        }
        var state = service.task(new TaskId(id));
        if (state.isEmpty()) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.task_unavailable"));
            return 0;
        }
        var value = state.orElseThrow();
        var rows = new ArrayList<Chat.Row>();
        rows.add(Chat.row(Translations.text(source, "label.task"), taskId(id)));
        visibleTasks().stream().filter(task -> task.state().id().value().equals(id)).findFirst().ifPresent(task ->
            rows.add(Chat.row(Translations.text(source, "label.time"),
                Chat.copy(SNAPSHOT_TIME.format(task.submittedAt()), task.submittedAt().toString()))));
        rows.add(Chat.row(Translations.text(source, "label.state"), taskLabel(source, value)));
        rows.add(Chat.row(Translations.text(source, "label.operator"),
            operatorPieces(source, value.operator()).toArray(Chat.Piece[]::new)));
        rows.add(Chat.row(Translations.text(source, "label.progress"), progressText(value)));
        rows.add(Chat.row(Translations.text(source, "label.elapsed"), ConfigUnits.formatDuration(value.elapsed())));
        value.result().ifPresent(result -> rows.add(Chat.row(Translations.text(source, "label.result"),
            summaryPieces(source, result).toArray(Chat.Piece[]::new))));
        if (cancellable(value)) {
            rows.add(Chat.row(Translations.text(source, "label.action"),
                Chat.suggest(Translations.text(source, "action.cancel"),
                    "/barusikozako cancel fromid " + id)));
        }
        Chat.send(source, Chat.Tone.INFO, Translations.text(source, "chat.title.task"), rows);
        return 1;
    }

    private BackupService service(CommandSourceStack source) {
        var service = operator;
        if (service == null) Chat.line(source, Chat.Tone.FAILURE,
            Translations.text(source, "command.service_unavailable"));
        return service;
    }

    private int withId(CommandSourceStack source, String text,
            ToIntBiFunction<CommandSourceStack, BackupService.SnapshotInfo> action) {
        try {
            FabricOperations.parseId(text);
        } catch (IllegalArgumentException invalid) {
            Chat.line(source, Chat.Tone.FAILURE, Translations.text(source, "command.invalid_snapshot"));
            return 0;
        }
        return resolveSnapshot(source, snapshot -> snapshot.snapshot().snapshotId().equals(text),
            "command.snapshot_not_found", action);
    }
}

