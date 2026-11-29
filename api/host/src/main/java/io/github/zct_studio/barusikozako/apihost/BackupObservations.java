// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.apihost;

import io.github.zct_studio.barusikozako.api.BackupEvent;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class BackupObservations implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("BaruSikoZako");
    private static final ThreadLocal<Boolean> CALLBACK = new ThreadLocal<>();
    private final CopyOnWriteArrayList<Registration> listeners = new CopyOnWriteArrayList<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(128), task -> {
            var thread = new Thread(task, "BaruSikoZako API observations");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());

    private static final class Registration {
        final BoundAccess owner;
        final Consumer<BackupEvent> listener;
        volatile boolean active = true;

        Registration(BoundAccess owner, Consumer<BackupEvent> listener) {
            this.owner = owner;
            this.listener = listener;
        }
    }

    synchronized AutoCloseable subscribe(BoundAccess owner, Consumer<BackupEvent> listener) {
        Objects.requireNonNull(listener);
        if (worker.isShutdown()) throw new IllegalStateException("Backup API host has stopped");
        if (listeners.size() >= 64) throw new IllegalStateException("Backup observation listener limit reached");
        var registration = new Registration(owner, listener);
        listeners.add(registration);
        return () -> remove(registration);
    }

    synchronized void revoke(BoundAccess owner) {
        for (var listener : listeners) {
            if (listener.owner == owner) remove(listener);
        }
    }

    private synchronized void remove(Registration registration) {
        registration.active = false;
        listeners.remove(registration);
    }

    public boolean listening() { return !listeners.isEmpty(); }

    public void apiCall(String integration, String method) {
        if (listening() && CALLBACK.get() == null) publish(new BackupEvent.ApiCall(integration, method));
    }

    public static void callback(Runnable action) {
        if (CALLBACK.get() != null) {
            action.run();
            return;
        }
        CALLBACK.set(Boolean.TRUE);
        try {
            action.run();
        } finally {
            CALLBACK.remove();
        }
    }

    public void publish(BackupEvent event) {
        if (!listening()) return;
        var snapshot = List.copyOf(listeners);
        try {
            worker.execute(() -> callback(() -> {
                for (var registration : snapshot) {
                    if (!registration.active) continue;
                    try {
                        registration.listener.accept(event);
                    } catch (RuntimeException | LinkageError failure) {
                        LOG.log(System.Logger.Level.WARNING, "Backup observation listener failed: "
                            + registration.owner.owner(), failure);
                    }
                }
            }));
        } catch (RejectedExecutionException unavailable) {
            // 诊断事件使用有界队列，积压时不影响原始操作
        }
    }

    @Override public synchronized void close() {
        for (var listener : listeners) listener.active = false;
        listeners.clear();
        worker.shutdownNow();
    }
}
