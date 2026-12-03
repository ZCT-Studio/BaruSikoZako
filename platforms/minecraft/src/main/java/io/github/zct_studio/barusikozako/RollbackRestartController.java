// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import io.github.zct_studio.barusikozako.runtime.BackupEvent;
import io.github.zct_studio.barusikozako.runtime.BackupService;
import io.github.zct_studio.barusikozako.runtime.host.BackupApiHost;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.BossEvent;

/**
 * 回滚后安全重启 / 单人自动重进存档的统一状态机与倒计时 BossBar 控制器。
 *
 * <p>与 {@link WorldStartupGate} 共享类锁以保证持久化回滚任务、取消回滚、
 * 倒计时启动及防重复提交之间的严格原子性。
 */
public final class RollbackRestartController {
    private static final System.Logger LOG = System.getLogger("BaruSikoZako");
    private static final String RELAUNCH_ARG_PROPERTY = "barusikozako.internal.relaunchArgFile";
    private static final String RELAUNCH_ARG_PREFIX = "barusikozako-relaunch-";
    private static final long FAILURE_DISPLAY_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static volatile RollbackRestartController current;

    enum EffectiveMode {
        SINGLEPLAYER("singleplayer"),
        SCRIPT("script"),
        RELAUNCH("relaunch"),
        EXTERNAL("external"),
        HALT("halt");

        final String key;
        EffectiveMode(String key) { this.key = key; }
    }

    private static final class ActiveCountdown {
        final EffectiveMode mode;
        final long deadlineNanos;
        final long totalNanos;
        final boolean kickOtherPlayers;
        final UUID initiatorId;
        final Path scriptPath;
        final List<String> relaunchCommand;
        final String actor;
        boolean executing;
        CompletableFuture<Boolean> reopen;

        ActiveCountdown(EffectiveMode mode, long deadlineNanos, long totalNanos, boolean kickOtherPlayers,
                        UUID initiatorId, Path scriptPath, List<String> relaunchCommand,
                        String actor) {
            this.mode = mode;
            this.deadlineNanos = deadlineNanos;
            this.totalNanos = totalNanos;
            this.kickOtherPlayers = kickOtherPlayers;
            this.initiatorId = initiatorId;
            this.scriptPath = scriptPath;
            this.relaunchCommand = relaunchCommand;
            this.actor = actor;
        }
    }

    private final Path world;
    private final Supplier<MinecraftServer> serverSupplier;
    private final ProgressConfig.Rollback progressConfig;
    private final Map<String, ServerBossEvent> bars = new HashMap<>();
    private volatile ActiveCountdown active;
    private volatile long failureUntilNanos;
    private volatile boolean closed;

    RollbackRestartController(Path world, Supplier<MinecraftServer> serverSupplier, ProgressConfig.Rollback progressConfig) {
        this.world = world;
        this.serverSupplier = serverSupplier;
        this.progressConfig = progressConfig;
        current = this;
    }

    /** 供登录拦截 Mixin 调用：倒计时且开启踢出其他玩家时拒绝非发起者/非房主进入。 */
    public static Component loginDenial(UUID joiningPlayerId) {
        var controller = current;
        if (controller == null || controller.closed) return null;
        var state = controller.active;
        if (state == null || !state.kickOtherPlayers) return null;
        if (joiningPlayerId != null && joiningPlayerId.equals(state.initiatorId)) return null;
        long remainingSeconds = Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(
            Math.max(0L, state.deadlineNanos - System.nanoTime()) + TimeUnit.MILLISECONDS.toNanos(999)));
        return Component.literal(String.format(Locale.ROOT,
            Translations.languageText(null, "rollback.restart.login_blocked"), remainingSeconds));
    }

    /** 检查是否允许自动在回滚提交后触发重启（读取最新配置）。 */
    boolean isAutoRestartEnabled() {
        var server = serverSupplier.get();
        if (server == null) return false;
        var cfg = loadRestartConfig();
        if (cfg == null) return false;
        if (!server.isDedicatedServer()) return cfg.singleplayerAutoRestart();
        return cfg.serverRestartMode() != ServerConfig.RestartMode.DISABLED;
    }

    boolean hasRestartRequest() {
        return active != null;
    }

    CompletableFuture<BackupService.RestartResult> requestImmediateReopen(String actor, UUID initiatorId) throws IOException {
        synchronized (WorldStartupGate.class) {
            var result = request(actor, initiatorId, true);
            if (result != BackupService.RestartResult.REQUESTED) return CompletableFuture.completedFuture(result);
            return active.reopen.thenApply(reopened -> reopened ? result : BackupService.RestartResult.FAILED);
        }
    }

    /** 请求启动回滚安全重启（immediate=true 跳过倒计时）。 */
    BackupService.RestartResult request(String actor, UUID initiatorId, boolean immediate) throws IOException {
        synchronized (WorldStartupGate.class) {
            if (closed) return BackupService.RestartResult.FAILED;
            if (active != null) return BackupService.RestartResult.ALREADY_REQUESTED;
            var server = serverSupplier.get();
            if (server == null || !server.isRunning()) return BackupService.RestartResult.FAILED;
            if (WorldStartupGate.readPendingRestore(world).isEmpty()) {
                return BackupService.RestartResult.NO_PENDING_ROLLBACK;
            }
            var cfg = loadRestartConfig();
            if (cfg == null) {
                triggerFailureBar();
                return BackupService.RestartResult.FAILED;
            }

            // 预检必须在倒计时之前执行
            var resolved = resolvePlan(server, cfg, actor, initiatorId, immediate);
            if (resolved.result != BackupService.RestartResult.REQUESTED) {
                if (resolved.result == BackupService.RestartResult.FAILED) {
                    triggerFailureBar();
                }
                return resolved.result;
            }

            var plan = resolved.plan;
            active = plan;
            failureUntilNanos = 0L;

            LOG.log(System.Logger.Level.INFO,
                "Rollback restart requested by {0} (mode={1}, immediate={2}, delay={3}s)",
                actor, plan.mode.key, immediate, TimeUnit.NANOSECONDS.toSeconds(plan.totalNanos));

            if (plan.kickOtherPlayers) {
                kickOtherPlayers(server, plan.initiatorId);
            }
            if (immediate || plan.totalNanos <= 0L) {
                if (!executeNow(server, plan)) {
                    active = null;
                    triggerFailureBar();
                    return BackupService.RestartResult.FAILED;
                }
            }
            return BackupService.RestartResult.REQUESTED;
        }
    }

    /** 取消待执行回滚任务，并同步取消正在进行的倒计时。返回是否取消了回滚。 */
    boolean cancelQueuedAndCountdown(boolean recovery, BackupApiHost eventHost, String actor) throws IOException {
        synchronized (WorldStartupGate.class) {
            if (active != null && active.executing) {
                throw new IOException("Rollback restart is already executing and cannot be cancelled");
            }
            boolean cancelled = WorldStartupGate.cancelQueuedRestore(world, recovery);
            if (cancelled && active != null) {
                active = null;
                if (eventHost != null && eventHost.observations().listening()) {
                    eventHost.observations().publish(new BackupEvent.Operation(
                        BackupEvent.Kind.ROLLBACK_RESTART_CANCELLED, actor, Optional.empty(), Optional.empty()));
                }
                LOG.log(System.Logger.Level.INFO, "Cancelled rollback restart countdown along with queued rollback");
            }
            return cancelled;
        }
    }

    /** 每游戏刻由主线程调用：更新倒计时 BossBar、失败红条，并在到期时执行重启。 */
    void tick(MinecraftServer server) {
        if (closed || server == null) return;
        long now = System.nanoTime();
        ActiveCountdown plan;
        synchronized (WorldStartupGate.class) {
            plan = active;
            if (plan != null && !plan.executing && now >= plan.deadlineNanos) {
                if (!executeNow(server, plan)) {
                    active = null;
                    triggerFailureBar();
                    plan = null;
                }
            }
        }
        if (plan != null) {
            renderCountdown(server, plan, now);
            return;
        }
        long failUntil = failureUntilNanos;
        if (failUntil > 0L) {
            if (now < failUntil) {
                renderFailure(server);
            } else {
                failureUntilNanos = 0L;
                clearBars();
            }
            return;
        }
        if (!bars.isEmpty()) clearBars();
    }

    void close() {
        closed = true;
        if (current == this) current = null;
        clearBars();
    }

    private record Resolution(BackupService.RestartResult result, ActiveCountdown plan) {}

    private Resolution resolvePlan(MinecraftServer server, ServerConfig.RollbackRestart cfg,
                                   String actor, UUID initiatorId, boolean immediate) {
        long now = System.nanoTime();
        if (!server.isDedicatedServer()) {
            if (!cfg.singleplayerAutoRestart()) {
                return new Resolution(BackupService.RestartResult.UNSUPPORTED, null);
            }
            if (!WorldStartupGate.canRestoreClientWorld(world) || !ClientWorldReopener.isSupported()) {
                return new Resolution(BackupService.RestartResult.UNSUPPORTED, null);
            }
            long totalNanos = immediate ? 0L : TimeUnit.SECONDS.toNanos(cfg.singleplayerDelaySeconds());
            return new Resolution(BackupService.RestartResult.REQUESTED, new ActiveCountdown(
                EffectiveMode.SINGLEPLAYER, now + totalNanos, totalNanos,
                cfg.singleplayerKickOtherPlayers(), initiatorId, null, List.of(), actor));
        }

        // 独立服务端
        var mode = cfg.serverRestartMode();
        if (mode == ServerConfig.RestartMode.DISABLED) {
            return new Resolution(BackupService.RestartResult.UNSUPPORTED, null);
        }
        long totalNanos = immediate ? 0L : TimeUnit.SECONDS.toNanos(cfg.serverDelaySeconds());
        return resolveServerMode(mode, cfg, now, totalNanos, actor, initiatorId, true);
    }

    private Resolution resolveServerMode(ServerConfig.RestartMode mode, ServerConfig.RollbackRestart cfg,
                                         long now, long totalNanos, String actor, UUID initiatorId,
                                         boolean allowFallback) {
        return switch (mode) {
            case DISABLED -> new Resolution(allowFallback
                ? BackupService.RestartResult.UNSUPPORTED : BackupService.RestartResult.FAILED, null);
            case EXTERNAL -> new Resolution(BackupService.RestartResult.REQUESTED, new ActiveCountdown(
                EffectiveMode.EXTERNAL, now + totalNanos, totalNanos,
                cfg.serverKickOtherPlayers(), initiatorId, null, List.of(), actor));
            case HALT -> new Resolution(BackupService.RestartResult.REQUESTED, new ActiveCountdown(
                EffectiveMode.HALT, now + totalNanos, totalNanos,
                cfg.serverKickOtherPlayers(), initiatorId, null, List.of(), actor));
            case SCRIPT -> {
                var validated = validateScript(cfg.serverRestartScript());
                if (validated.isEmpty()) {
                    LOG.log(System.Logger.Level.WARNING, "Rollback restart script is missing or invalid: {0}",
                        cfg.serverRestartScript());
                    yield new Resolution(BackupService.RestartResult.FAILED, null);
                }
                yield new Resolution(BackupService.RestartResult.REQUESTED, new ActiveCountdown(
                    EffectiveMode.SCRIPT, now + totalNanos, totalNanos,
                    cfg.serverKickOtherPlayers(), initiatorId, validated.orElseThrow(), List.of(), actor));
            }
            case RELAUNCH -> {
                var cmd = probeRelaunchCommand();
                if (cmd.isPresent()) {
                    yield new Resolution(BackupService.RestartResult.REQUESTED, new ActiveCountdown(
                        EffectiveMode.RELAUNCH, now + totalNanos, totalNanos,
                        cfg.serverKickOtherPlayers(), initiatorId, null, cmd.orElseThrow(), actor));
                }
                var fallback = cfg.serverRelaunchFallback();
                LOG.log(System.Logger.Level.WARNING,
                    "JVM relaunch command unavailable; falling back to {0}", fallback);
                if (!allowFallback || fallback == ServerConfig.RestartMode.DISABLED
                    || fallback == ServerConfig.RestartMode.RELAUNCH) {
                    yield new Resolution(BackupService.RestartResult.FAILED, null);
                }
                yield resolveServerMode(fallback, cfg, now, totalNanos, actor, initiatorId, false);
            }
        };
    }

    private boolean executeNow(MinecraftServer server, ActiveCountdown plan) {
        plan.executing = true;
        try {
            if (plan.mode == EffectiveMode.SINGLEPLAYER) {
                var worldName = world.getFileName().toString();
                var launch = ClientWorldReopener.reopenWorld(server, worldName);
                if (!launch.getNow(true)) return false;
                plan.reopen = launch.thenApplyAsync(reopened -> {
                    if (!reopened) {
                        synchronized (WorldStartupGate.class) {
                            if (active == plan) {
                                active = null;
                                triggerFailureBar();
                            }
                        }
                    }
                    return reopened;
                });
                return true;
            }

            if (plan.mode == EffectiveMode.SCRIPT) {
                registerDetachedLauncher(new DetachedLaunch(buildScriptLaunchCommand(plan.scriptPath), null));
            } else if (plan.mode == EffectiveMode.RELAUNCH) {
                registerDetachedLauncher(buildRelaunchCommand(plan.relaunchCommand));
            } else if (plan.mode == EffectiveMode.EXTERNAL) {
                LOG.log(System.Logger.Level.INFO,
                    "Rollback restart (external): stopping server cleanly for external supervisor restart");
            } else if (plan.mode == EffectiveMode.HALT) {
                LOG.log(System.Logger.Level.INFO,
                    "Rollback restart (halt): stopping server cleanly for manual start");
            }

            server.execute(() -> {
                for (var player : List.copyOf(server.getPlayerList().getPlayers())) {
                    player.connection.disconnect(Component.literal(
                        Translations.text(player.createCommandSourceStack(), "rollback.restart.kick")));
                }
                server.halt(false);
            });
            return true;
        } catch (IOException | RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Rollback restart execution failed", failure);
            plan.executing = false;
            return false;
        }
    }

    private void kickOtherPlayers(MinecraftServer server, UUID initiatorId) {
        server.execute(() -> {
            for (var player : List.copyOf(server.getPlayerList().getPlayers())) {
                if (!server.isDedicatedServer() && GameCommandAccess.isSingleplayerOwner(server, player)) continue;
                if (initiatorId != null && initiatorId.equals(player.getUUID())) continue;
                player.connection.disconnect(Component.literal(
                    Translations.text(player.createCommandSourceStack(), "rollback.restart.kick")));
            }
        });
    }

    private void triggerFailureBar() {
        failureUntilNanos = System.nanoTime() + FAILURE_DISPLAY_NANOS;
    }

    private void renderCountdown(MinecraftServer server, ActiveCountdown plan, long now) {
        long remainingNanos = Math.max(0L, plan.deadlineNanos - now);
        float fraction = plan.totalNanos <= 0L ? 0f : (float) Math.max(0.0, Math.min(1.0,
            (double) remainingNanos / (double) plan.totalNanos));
        long seconds = Math.max(0L, (remainingNanos + TimeUnit.MILLISECONDS.toNanos(999)) / TimeUnit.SECONDS.toNanos(1));
        String colorName = progressConfig.colorForPercent(fraction * 100.0);
        BossEvent.BossBarColor barColor = mapBossBarColor(colorName);
        BossEvent.BossBarOverlay overlay = mapOverlay(progressConfig.bossbar().style());
        Style textStyle = textStyle(progressConfig.bossbar().textColor());
        String key = plan.executing
            ? "rollback.restart.executing." + plan.mode.key
            : "rollback.restart.countdown." + plan.mode.key;
        renderToAllPlayers(server, fraction, barColor, overlay, textStyle, lang ->
            plan.executing ? Translations.languageText(lang, key)
                : String.format(Locale.ROOT, Translations.languageText(lang, key), seconds));
    }

    private void renderFailure(MinecraftServer server) {
        BossEvent.BossBarOverlay overlay = mapOverlay(progressConfig.bossbar().style());
        Style textStyle = textStyle(progressConfig.bossbar().textColor());
        renderToAllPlayers(server, 1.0f, BossEvent.BossBarColor.RED, overlay, textStyle,
            lang -> Translations.languageText(lang, "rollback.restart.failed"));
    }

    private void renderToAllPlayers(MinecraftServer server, float progress, BossEvent.BossBarColor color,
                                    BossEvent.BossBarOverlay overlay, Style textStyle,
                                    java.util.function.Function<String, String> messageByLang) {
        var byLang = new HashMap<String, List<ServerPlayer>>();
        for (var player : server.getPlayerList().getPlayers()) {
            byLang.computeIfAbsent(PlayerLanguage.get(player), ignored -> new ArrayList<>()).add(player);
        }
        var stale = new ArrayList<String>();
        for (var lang : bars.keySet()) {
            if (!byLang.containsKey(lang)) stale.add(lang);
        }
        for (var lang : stale) {
            var removed = bars.remove(lang);
            if (removed != null) {
                removed.removeAllPlayers();
                removed.setVisible(false);
            }
        }
        for (var entry : byLang.entrySet()) {
            String lang = entry.getKey();
            var title = Component.literal(messageByLang.apply(lang)).withStyle(textStyle);
            var bar = bars.computeIfAbsent(lang, ignored -> createBar(title, color, overlay));
            bar.setName(title);
            bar.setColor(color);
            bar.setOverlay(overlay);
            bar.setProgress(progress);
            bar.setVisible(true);
            var desired = new java.util.HashSet<>(entry.getValue());
            for (var existing : List.copyOf(bar.getPlayers())) {
                if (!desired.contains(existing)) bar.removePlayer(existing);
            }
            for (var player : desired) {
                if (!bar.getPlayers().contains(player)) bar.addPlayer(player);
            }
        }
    }

    private static ServerBossEvent createBar(Component title, BossEvent.BossBarColor color,
                                             BossEvent.BossBarOverlay overlay) {
//? if mc >= 26
        return new ServerBossEvent(UUID.randomUUID(), title, color, overlay);
//? else
//?~        return new ServerBossEvent(title, color, overlay);
//? end
    }

    private void clearBars() {
        for (var bar : bars.values()) {
            bar.removeAllPlayers();
            bar.setVisible(false);
        }
        bars.clear();
    }

    private static ServerConfig.RollbackRestart loadRestartConfig() {
        try {
            return ServerConfig.load(false).rollbackRestart();
        } catch (IOException | RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not load rollback restart configuration", failure);
            return null;
        }
    }

    static Optional<Path> validateScript(String scriptSetting) {
        if (scriptSetting == null || scriptSetting.isBlank()) return Optional.empty();
        try {
            Path path = Path.of(scriptSetting).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(path)
                || (!isWindows() && !Files.isExecutable(path))) {
                return Optional.empty();
            }
            return Optional.of(path);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    static Optional<List<String>> probeRelaunchCommand() {
        try {
            var info = ProcessHandle.current().info();
            var command = info.command();
            if (command.isEmpty()) return Optional.empty();
            Path exe = Path.of(command.orElseThrow());
            if (!Files.isRegularFile(exe) || !Files.isExecutable(exe)) return Optional.empty();

            var arguments = info.arguments();
            if (arguments.isPresent() && arguments.orElseThrow().length > 0) {
                var full = new ArrayList<String>();
                full.add(exe.toString());
                for (var arg : arguments.orElseThrow()) full.add(arg);
                return Optional.of(List.copyOf(full));
            }

            // Windows JDK 上 ProcessHandle.Info.arguments() 恒为空，回退到 RuntimeMXBean + sun.java.command
            String sunCommand = System.getProperty("sun.java.command", "").trim();
            if (sunCommand.isEmpty()) return Optional.empty();
            var targetTokens = splitWhitespaceTokens(sunCommand);
            if (targetTokens.isEmpty()) return Optional.empty();

            var full = new ArrayList<String>();
            full.add(exe.toString());
            var jvmArgs = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments();
            boolean hasClasspath = false;
            boolean hasModulePath = false;
            for (var arg : jvmArgs) {
                full.add(arg);
                if (arg.equals("-cp") || arg.equals("-classpath") || arg.equals("--class-path")) hasClasspath = true;
                if (arg.equals("-p") || arg.equals("--module-path") || arg.startsWith("--module-path=")) hasModulePath = true;
            }
            String modulePath = System.getProperty("jdk.module.path", "");
            if (!hasModulePath && !modulePath.isBlank()) {
                full.add("-p");
                full.add(modulePath);
            }
            String mainTarget = targetTokens.get(0);
            if (mainTarget.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                full.add("-jar");
                full.add(mainTarget);
            } else if (mainTarget.contains("/")) {
                String cp = System.getProperty("java.class.path", "");
                if (!hasClasspath && !cp.isBlank()) {
                    full.add("-cp");
                    full.add(cp);
                }
                full.add("-m");
                full.add(mainTarget);
            } else {
                String cp = System.getProperty("java.class.path", "");
                if (!hasClasspath && !cp.isBlank()) {
                    full.add("-cp");
                    full.add(cp);
                }
                full.add(mainTarget);
            }
            for (int i = 1; i < targetTokens.size(); i++) {
                full.add(targetTokens.get(i));
            }
            return full.size() >= 2 ? Optional.of(List.copyOf(full)) : Optional.empty();
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private static List<String> splitWhitespaceTokens(String input) {
        var result = new ArrayList<String>();
        var current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (Character.isWhitespace(c) && !inQuotes) {
                if (!current.isEmpty()) {
                    result.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) result.add(current.toString());
        return result;
    }

    private record DetachedLaunch(List<String> command, Path argFile) {}

    private static void registerDetachedLauncher(DetachedLaunch launch) {
        var hook = new Thread(() -> {
            try {
                new ProcessBuilder(launch.command())
                    .directory(Path.of("").toAbsolutePath().toFile())
                    .redirectInput(ProcessBuilder.Redirect.INHERIT)
                    .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            } catch (IOException failure) {
                LOG.log(System.Logger.Level.ERROR, "Failed to launch restart process during shutdown", failure);
                deleteRelaunchArguments(launch.argFile());
            }
        }, "BaruSikoZako rollback restart launcher");
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (RuntimeException failure) {
            deleteRelaunchArguments(launch.argFile());
            throw failure;
        }
    }

    private static List<String> buildScriptLaunchCommand(Path script) {
        long pid = ProcessHandle.current().pid();
        if (isWindows()) {
            String escaped = script.toString().replace("'", "''");
            String ps = "while (Get-Process -Id " + pid + " -ErrorAction SilentlyContinue) { Start-Sleep -Milliseconds 200 }; "
                + "& '" + escaped + "'";
            return List.of("powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps);
        }
        return List.of("/bin/sh", "-c",
            "while kill -0 \"$1\" 2>/dev/null; do sleep 0.2; done; exec \"$2\"",
            "barusikozako-restart", Long.toString(pid), script.toString());
    }

    private static DetachedLaunch buildRelaunchCommand(List<String> jvmCommand) throws IOException {
        long pid = ProcessHandle.current().pid();
        if (isWindows()) {
            Path argFile = Files.createTempFile(RELAUNCH_ARG_PREFIX, ".args");
            try {
                var lines = new ArrayList<String>();
                lines.add(quoteArgFileToken("-D" + RELAUNCH_ARG_PROPERTY + "=" + argFile));
                for (int i = 1; i < jvmCommand.size(); i++) {
                    var token = jvmCommand.get(i);
                    if (!token.startsWith("-D" + RELAUNCH_ARG_PROPERTY + "=")) lines.add(quoteArgFileToken(token));
                }
                Files.writeString(argFile, String.join("\n", lines) + "\n", java.nio.charset.StandardCharsets.UTF_8);
                String exe = jvmCommand.get(0).replace("'", "''");
                String cwd = Path.of("").toAbsolutePath().toString().replace("'", "''");
                String ps = "$argFile = '" + argFile.toString().replace("'", "''") + "'; "
                    + "try { "
                    + "while (Get-Process -Id " + pid + " -ErrorAction SilentlyContinue) { Start-Sleep -Milliseconds 200 }; "
                    + "$java = Start-Process -FilePath '" + exe + "' -ArgumentList ('\"@' + $argFile + '\"')"
                    + " -WorkingDirectory '" + cwd + "' -PassThru -ErrorAction Stop; "
                    + "while ((Test-Path -LiteralPath $argFile) -and !$java.HasExited) { Start-Sleep -Milliseconds 500 }; "
                    + "} finally { Remove-Item -LiteralPath $argFile -ErrorAction SilentlyContinue }";
                var encoded = java.util.Base64.getEncoder().encodeToString(
                    ps.getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
                return new DetachedLaunch(List.of("powershell", "-NoProfile", "-WindowStyle", "Hidden", "-EncodedCommand", encoded), argFile);
            } catch (IOException | RuntimeException failure) {
                deleteRelaunchArguments(argFile);
                throw failure;
            }
        }
        var cmd = new ArrayList<String>();
        cmd.add("/bin/sh");
        cmd.add("-c");
        cmd.add("pid=\"$1\"; shift; while kill -0 \"$pid\" 2>/dev/null; do sleep 0.2; done; exec \"$@\"");
        cmd.add("barusikozako-relaunch");
        cmd.add(Long.toString(pid));
        cmd.addAll(jvmCommand);
        return new DetachedLaunch(List.copyOf(cmd), null);
    }

    static void cleanupConsumedRelaunchArguments() {
        var setting = System.clearProperty(RELAUNCH_ARG_PROPERTY);
        if (setting == null || !isWindows()) return;
        try {
            var path = Path.of(setting).toAbsolutePath().normalize();
            var temp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
            if (temp.equals(path.getParent())
                && path.getFileName().toString().matches(RELAUNCH_ARG_PREFIX + "[0-9]+\\.args")
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                deleteRelaunchArguments(path);
            }
        } catch (RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not validate consumed rollback relaunch arguments", failure);
        }
    }

    private static void deleteRelaunchArguments(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException | RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not remove temporary rollback relaunch arguments", failure);
        }
    }

    private static String quoteArgFileToken(String token) {
        if (token.isEmpty()) return "\"\"";
        boolean needsQuote = false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == '#' || c == '\\') {
                needsQuote = true;
                break;
            }
        }
        if (!needsQuote) return token;
        return "\"" + token.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    private static BossEvent.BossBarColor mapBossBarColor(String color) {
        if (color == null) return BossEvent.BossBarColor.RED;
        return switch (color.toLowerCase(Locale.ROOT)) {
            case "pink" -> BossEvent.BossBarColor.PINK;
            case "blue" -> BossEvent.BossBarColor.BLUE;
            case "red" -> BossEvent.BossBarColor.RED;
            case "green" -> BossEvent.BossBarColor.GREEN;
            case "yellow" -> BossEvent.BossBarColor.YELLOW;
            case "purple" -> BossEvent.BossBarColor.PURPLE;
            case "white" -> BossEvent.BossBarColor.WHITE;
            default -> BossEvent.BossBarColor.RED;
        };
    }

    private static BossEvent.BossBarOverlay mapOverlay(String style) {
        if (style == null) return BossEvent.BossBarOverlay.PROGRESS;
        return switch (style.toLowerCase(Locale.ROOT)) {
            case "notched_6" -> BossEvent.BossBarOverlay.NOTCHED_6;
            case "notched_10" -> BossEvent.BossBarOverlay.NOTCHED_10;
            case "notched_12" -> BossEvent.BossBarOverlay.NOTCHED_12;
            case "notched_20" -> BossEvent.BossBarOverlay.NOTCHED_20;
            default -> BossEvent.BossBarOverlay.PROGRESS;
        };
    }

    private static Style textStyle(String hex) {
        if (hex == null || !hex.matches("#[0-9a-fA-F]{6}")) return Style.EMPTY;
        return Style.EMPTY.withColor(TextColor.fromRgb(Integer.parseInt(hex.substring(1), 16)));
    }
}
