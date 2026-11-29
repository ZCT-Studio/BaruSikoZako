// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.apihost;

import io.github.zct_studio.barusikozako.api.ServerEventListener;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * 服务器事件总线的验收检查。
 *
 * <p>覆盖规范要求的边沿语义：启动前的状态不产生事件、初始空服不产生 empty、
 * 只有跨越零的边沿才触发、订阅可解除且幂等、单个监听器失败不影响其它监听器、
 * 回调不在游戏线程上执行、关闭后不再分发。
 */
public final class ServerEventChecks {
    public static void main(String[] args) throws Exception {
        startedFiresOnce();
        initialEmptyIsOnlyABaseline();
        edgesAreDetectedExactly();
        preStartCountsAreIgnored();
        unsubscribeIsIdempotent();
        duplicateRegistrationDeliversOnce();
        lateSubscriberDoesNotReceiveHistory();
        failingListenerIsIsolated();
        stoppingAndCloseSilenceTheBus();
        deliveryIsOrderedAndOffThread();
        System.out.println("ServerEventChecks passed");
    }

    /** 监听器记录事件；回调线程名单独保存，用于验证没有在调用线程上执行。 */
    private static final class Recorder implements ServerEventListener {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> threads = new CopyOnWriteArrayList<>();

        @Override public void onServerStarted() { record("started"); }

        @Override public void onServerEmpty() { record("empty"); }

        @Override public void onServerOccupied() { record("occupied"); }

        private void record(String event) {
            events.add(event);
            threads.add(Thread.currentThread().getName());
        }
    }

    private static void startedFiresOnce() throws Exception {
        try (var bus = new ServerEventBus("checks-started")) {
            var recorder = new Recorder();
            bus.subscribe(recorder);
            bus.publishStarted();
            bus.publishStarted();
            settle(bus, recorder, 1);
            require(recorder.events.equals(List.of("started")), "started fired " + recorder.events);
            require(bus.started(), "bus should be started");
        }
    }

    private static void initialEmptyIsOnlyABaseline() throws Exception {
        try (var bus = new ServerEventBus("checks-baseline")) {
            var recorder = new Recorder();
            bus.subscribe(recorder);
            bus.publishStarted();
            bus.publishPlayerCount(0);
            bus.publishPlayerCount(0);
            settle(bus, recorder, 1);
            require(recorder.events.equals(List.of("started")), "initial empty produced an event: " + recorder.events);
        }
    }

    private static void edgesAreDetectedExactly() throws Exception {
        try (var bus = new ServerEventBus("checks-edges")) {
            var recorder = new Recorder();
            bus.subscribe(recorder);
            bus.publishStarted();
            bus.publishPlayerCount(0);   // 基线
            bus.publishPlayerCount(2);
            bus.publishPlayerCount(3);   // 零 → 非零只报一次
            bus.publishPlayerCount(0);   // 非零 → 零
            bus.publishPlayerCount(0);   // 持续为零不重复
            bus.publishPlayerCount(1);
            settle(bus, recorder, 4);
            require(recorder.events.equals(List.of("started", "occupied", "empty", "occupied")),
                "unexpected edge sequence: " + recorder.events);
        }
    }

    private static void preStartCountsAreIgnored() throws Exception {
        try (var bus = new ServerEventBus("checks-prestart")) {
            var recorder = new Recorder();
            bus.subscribe(recorder);
            bus.publishPlayerCount(0);
            bus.publishPlayerCount(4);
            bus.publishPlayerCount(0);
            settle(bus, recorder, 0);
            require(recorder.events.isEmpty(), "counts before start produced events: " + recorder.events);

            bus.publishStarted();
            bus.publishPlayerCount(0);
            settle(bus, recorder, 1);
            require(recorder.events.equals(List.of("started")), "baseline after start was not silent");
        }
    }

    private static void unsubscribeIsIdempotent() throws Exception {
        try (var bus = new ServerEventBus("checks-unsubscribe")) {
            var recorder = new Recorder();
            var handle = bus.subscribe(recorder);
            require(bus.listenerCount() == 1, "listener was not registered");
            handle.close();
            handle.close();
            require(bus.listenerCount() == 0, "listener was not released");

            bus.publishStarted();
            settle(bus, recorder, 0);
            require(recorder.events.isEmpty(), "released listener still received events");
        }
    }

    private static void duplicateRegistrationDeliversOnce() throws Exception {
        try (var bus = new ServerEventBus("checks-duplicate")) {
            var recorder = new Recorder();
            var first = bus.subscribe(recorder);
            var second = bus.subscribe(recorder);
            require(bus.listenerCount() == 1, "duplicate registration added a second path");
            bus.publishStarted();
            settle(bus, recorder, 1);
            require(recorder.events.equals(List.of("started")), "duplicate delivery: " + recorder.events);
            second.close();
            require(bus.listenerCount() == 1, "closing the duplicate handle released the real one");
            first.close();
            require(bus.listenerCount() == 0, "listener stayed registered");
        }
    }

    private static void lateSubscriberDoesNotReceiveHistory() throws Exception {
        try (var bus = new ServerEventBus("checks-history")) {
            var early = new Recorder();
            bus.subscribe(early);
            bus.publishStarted();
            settle(bus, early, 1);

            var late = new Recorder();
            bus.subscribe(late);
            settle(bus, late, 0);
            require(late.events.isEmpty(), "late subscriber received a historical event");
        }
    }

    private static void failingListenerIsIsolated() throws Exception {
        try (var bus = new ServerEventBus("checks-isolation")) {
            var healthy = new Recorder();
            bus.subscribe(new ServerEventListener() {
                @Override public void onServerStarted() {
                    throw new IllegalStateException("listener failure");
                }
            });
            bus.subscribe(healthy);
            bus.publishStarted();
            settle(bus, healthy, 1);
            require(healthy.events.equals(List.of("started")), "a failing listener blocked the others");
        }
    }

    private static void stoppingAndCloseSilenceTheBus() throws Exception {
        try (var bus = new ServerEventBus("checks-stopping")) {
            var recorder = new Recorder();
            bus.subscribe(recorder);
            bus.publishStarted();
            bus.publishPlayerCount(3);
            bus.publishStopping();
            bus.publishPlayerCount(0);
            settle(bus, recorder, 1);
            require(recorder.events.equals(List.of("started")), "stopping produced an event: " + recorder.events);

            // 重启后重新开始，基线仍然静默
            bus.publishStarted();
            bus.publishPlayerCount(0);
            settle(bus, recorder, 2);
            require(recorder.events.equals(List.of("started", "started")), "restart baseline was not silent");

            bus.close();
            bus.publishStarted();
            settle(bus, recorder, 2);
            require(bus.listenerCount() == 0, "close did not release listeners");
        }
    }

    private static void deliveryIsOrderedAndOffThread() throws Exception {
        try (var bus = new ServerEventBus("checks-thread")) {
            var recorder = new Recorder();
            bus.subscribe(recorder);
            bus.publishStarted();
            bus.publishPlayerCount(0);   // 基线
            bus.publishPlayerCount(1);
            bus.publishPlayerCount(0);
            settle(bus, recorder, 3);
            require(recorder.events.equals(List.of("started", "occupied", "empty")),
                "events arrived out of order: " + recorder.events);
            var caller = Thread.currentThread().getName();
            require(recorder.threads.stream().noneMatch(caller::equals),
                "listeners ran on the publishing thread");
        }
    }

    /** 等待事件到达；总线是异步的，不能直接断言。 */
    private static void settle(ServerEventBus bus, Recorder recorder, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (recorder.events.size() >= expected) {
                // 再多等一个调度窗口，确认没有多余的重复事件
                Thread.sleep(30);
                if (recorder.events.size() >= expected) return;
            }
            Thread.sleep(5);
        }
        if (recorder.events.size() < expected) {
            throw new AssertionError("expected " + expected + " event(s) but saw " + recorder.events);
        }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
