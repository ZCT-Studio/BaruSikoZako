// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import io.github.zct_studio.barusikozako.runtime.GameContext;
import io.github.zct_studio.barusikozako.runtime.ServerEventListener;
import io.github.zct_studio.barusikozako.runtime.host.ServerEventBus;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

/**
 * 面向集成的服务器状态视图。
 *
 * <p>状态由游戏线程写入原子字段，查询线程只读这些字段，因此任意线程调用都不会触碰
 * 游戏对象，也不会阻塞主线程。世界尚未加载或服务器正在关闭时，查询一律抛出
 * {@link IllegalStateException}，绝不返回 {@code 0} 让调用方误判为空服。
 *
 * <p>需要修改游戏状态的操作（消息投递）通过 {@link MinecraftServer#execute} 转发到
 * 游戏线程执行；方法本身立即返回。
 *
 * <p>本类只依赖平台层，且方法体保持在常数级开销：调度线程每秒会调用多次。
 */
final class ServerGameContext implements GameContext {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("BaruSikoZako");

    private final MinecraftServer server;
    private final ServerEventBus events;
    private final AtomicInteger onlinePlayers = new AtomicInteger();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    ServerGameContext(MinecraftServer server, ServerEventBus events) {
        this.server = Objects.requireNonNull(server);
        this.events = Objects.requireNonNull(events);
    }

    // ------------------------------------------------------------------ 游戏线程写入

    /** 世界加载完成；初始化基线人数，不产生边沿事件。 */
    void started(int players) {
        onlinePlayers.set(Math.max(0, players));
        running.set(true);
        LOG.info("Server state view is live ({} player(s))", Math.max(0, players));
    }

    /** 每个 tick 结束时更新人数快照。 */
    void updatePlayers(int players) {
        if (closed.get()) return;
        int next = Math.max(0, players);
        int previous = onlinePlayers.getAndSet(next);
        // 只在变化时记录一行：人数边沿是 server.empty / server.occupied 的唯一来源。
        // 走 SLF4J 而不是 System.Logger，否则 Forge 下只进控制台、还可能是乱码。
        if (previous != next) {
            LOG.info("Online players {} -> {}", previous, next);
        }
        events.publishPlayerCount(next);
    }

    /** 服务器开始关闭：立即失效，后续查询不再返回旧状态。 */
    void stopping() {
        running.set(false);
        LOG.info("Server state view is going offline");
        events.publishStopping();
    }

    // ------------------------------------------------------------------ 集成读取

    @Override
    public int getOnlinePlayerCount() {
        requireRunning();
        return onlinePlayers.get();
    }

    @Override
    public boolean isDedicatedServer() {
        return server.isDedicatedServer();
    }

    @Override
    public boolean isWorldLoaded() {
        return !closed.get() && server.isRunning();
    }

    @Override
    public void sendMessageToAdmins(String message) {
        Objects.requireNonNull(message, "message");
        var current = requireServer();
        runOnGameThread(current, () -> {
            for (var player : current.getPlayerList().getPlayers()) {
                if (!GameCommandAccess.isAdministrator(player.createCommandSourceStack())) continue;
                player.sendSystemMessage(Component.literal(message));
            }
        });
    }

    @Override
    public void sendMessageToPlayers(String message) {
        Objects.requireNonNull(message, "message");
        var current = requireServer();
        runOnGameThread(current, () -> {
            for (var player : current.getPlayerList().getPlayers()) {
                player.sendSystemMessage(Component.literal(message));
            }
        });
    }

    @Override
    public AutoCloseable subscribeServerEvents(ServerEventListener listener) {
        Objects.requireNonNull(listener, "listener");
        requireRunning();
        return events.subscribe(listener);
    }

    // ------------------------------------------------------------------ 内部

    private void runOnGameThread(MinecraftServer current, Runnable task) {
        requireRunning();
        try {
            current.execute(() -> {
                // 排队期间服务器可能已进入关闭流程，此时不再触碰玩家列表
                if (!running.get() || closed.get()) return;
                task.run();
            });
        } catch (RuntimeException rejected) {
            throw new IllegalStateException("The server did not accept the message", rejected);
        }
    }

    private MinecraftServer requireServer() {
        if (closed.get()) throw new IllegalStateException("The server session has ended");
        return server;
    }

    /**
     * 判定“世界仍可用”。
     *
     * <p>以服务端的实时运行状态为准，而不是缓存标志：会话初始化与关闭之间存在时间窗，
     * 只信缓存会把正常运行中的查询误判为不可用（表现为连续成千上万次读取失败）。
     * 缓存标志仍保留，用于消息投递前跳过已经结束的会话。
     */
    private void requireRunning() {
        if (closed.get() || !server.isRunning()) {
            throw new IllegalStateException("The server is not running or the world is not loaded");
        }
    }

    /** 会话结束：之后任何查询都会失败。 */
    void close() {
        closed.set(true);
        running.set(false);
    }
}
