// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.apihost;

import io.github.zct_studio.barusikozako.api.ServerEventListener;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 服务器事件的分发与边沿判定。
 *
 * <p>由平台在游戏线程上发布状态，在独立线程上回调监听器：游戏主线程只做常数级的
 * 状态更新与入队，不会因为集成回调而卡顿。
 *
 * <p>语义：
 * <ul>
 *   <li>启动之前的人数变化不产生事件，启动后的第一个样本只作为基线；</li>
 *   <li>只有“非零 → 零”才产生 empty，“零 → 非零”才产生 occupied；</li>
 *   <li>事件在发布时对监听器列表取快照，注册晚于事件的监听器不会收到历史事件；</li>
 *   <li>单个监听器抛异常不影响其它监听器，也不影响游戏线程。</li>
 * </ul>
 *
 * <p>本类不引用任何游戏类型，可在无服务端环境下验证。
 */
public final class ServerEventBus implements AutoCloseable {
    private final List<ServerEventListener> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService dispatch;
    private final Object lock = new Object();

    /** 上一次观察到的人数；{@code null} 表示还没有基线。 */
    private Integer lastPlayerCount;
    private boolean started;
    private boolean closed;

    public ServerEventBus(String threadName) {
        this.dispatch = Executors.newSingleThreadExecutor(runnable -> {
            var thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 注册监听器。
     *
     * @return 解除订阅的句柄；关闭幂等，重复注册同一实例不会产生第二份投递
     */
    public AutoCloseable subscribe(ServerEventListener listener) {
        Objects.requireNonNull(listener, "listener");
        if (closed) return () -> {};
        for (var existing : listeners) {
            // 按实例去重：同一监听器被重复注册时不产生第二条投递路径
            if (existing == listener) return () -> {};
        }
        listeners.add(listener);
        var released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) listeners.remove(listener);
        };
    }

    /** 世界加载完成、备份服务就绪；重复调用只生效一次。 */
    public void publishStarted() {
        synchronized (lock) {
            if (closed || started) return;
            started = true;
            // 启动后的第一个样本作为基线，避免初始空服产生虚假的 empty
            lastPlayerCount = null;
        }
        dispatch(ServerEventListener::onServerStarted);
    }

    /**
     * 发布当前在线人数；只在跨越零的边沿产生事件。
     *
     * @param onlinePlayers 游戏线程读取到的人数
     */
    public void publishPlayerCount(int onlinePlayers) {
        if (onlinePlayers < 0) return;
        boolean empty = false;
        boolean occupied = false;
        synchronized (lock) {
            if (closed || !started) return;
            var previous = lastPlayerCount;
            lastPlayerCount = onlinePlayers;
            if (previous == null) return;
            empty = previous > 0 && onlinePlayers == 0;
            occupied = previous == 0 && onlinePlayers > 0;
        }
        if (empty) dispatch(ServerEventListener::onServerEmpty);
        else if (occupied) dispatch(ServerEventListener::onServerOccupied);
    }

    /** 服务器开始关闭：后续状态变化不再产生事件，查询端由调用方自己失效。 */
    public void publishStopping() {
        synchronized (lock) {
            started = false;
            lastPlayerCount = null;
        }
    }

    public int listenerCount() {
        return listeners.size();
    }

    public boolean started() {
        synchronized (lock) {
            return started;
        }
    }

    private void dispatch(Consumer<ServerEventListener> call) {
        // 在发布时刻取快照：晚于事件注册的监听器不会收到这条历史事件
        var snapshot = List.copyOf(listeners);
        if (snapshot.isEmpty()) return;
        try {
            dispatch.execute(() -> {
                for (var listener : snapshot) {
                    try {
                        call.accept(listener);
                    } catch (RuntimeException | LinkageError failure) {
                        // 单个集成失败不得影响其它集成，更不得影响游戏主线程
                    }
                }
            });
        } catch (RejectedExecutionException stopping) {
            // 服务器已停止：丢弃剩余事件
        }
    }

    /** 停止分发并清理监听器；可重复调用。 */
    @Override
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            started = false;
            lastPlayerCount = null;
        }
        listeners.clear();
        dispatch.shutdownNow();
    }
}
