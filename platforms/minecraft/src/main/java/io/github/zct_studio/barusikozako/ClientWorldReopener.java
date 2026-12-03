// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

/**
 * 单人游戏客户端退出存档并自动重新进入的跨版本桥接。
 * 全部通过反射延迟访问客户端类，确保专用服务端永不加载客户端类型，
 * 同时兼容 Mojang（NeoForge / 26.x）、SRG（Forge 1.20.1）与 Intermediary（Fabric 1.20.1 / 1.21.x）。
 */
final class ClientWorldReopener {
    private static final System.Logger LOG = System.getLogger("BaruSikoZako");

    private static final String[] MINECRAFT_CLASSES = {
        "net.minecraft.client.Minecraft",
        "net.minecraft.class_310"
    };
    private static final String[] SCREEN_CLASSES = {
        "net.minecraft.client.gui.screens.Screen",
        "net.minecraft.class_437"
    };
    private static final String[] TITLE_SCREEN_CLASSES = {
        "net.minecraft.client.gui.screens.TitleScreen",
        "net.minecraft.class_442"
    };
    private static final String[] SAVING_SCREEN_CLASSES = {
        "net.minecraft.client.gui.screens.GenericMessageScreen",
        "net.minecraft.client.gui.screens.GenericDirtMessageScreen",
        "net.minecraft.class_422"
    };
    private static final String[] WORLD_OPEN_FLOWS_CLASSES = {
        "net.minecraft.client.gui.screens.worldselection.WorldOpenFlows",
        "net.minecraft.class_7196"
    };

    private ClientWorldReopener() {}

    static boolean openOfflineWorld(String worldName) {
        try {
            var mcClass = requireClass(MINECRAFT_CLASSES);
            Object mc = invokeNoArg(mcClass, null, "getInstance", "m_91087_", "method_1551");
            openWorld(mcClass, mc, worldName);
            return true;
        } catch (Exception failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not open offline world after queuing rollback", failure);
            return false;
        }
    }

    static boolean isSupported() {
        return findClass(false, MINECRAFT_CLASSES) != null;
    }

    /**
     * 按原版单人流程退出当前世界，等待集成服务端彻底停止后重新打开同一存档。
     * 若离线恢复在 ClientStorageRestore 中失败，原版 WorldOpenFlows 会中止加载并展示错误界面，
     * 绝不会加载不安全状态的存档。
     */
    static CompletableFuture<Boolean> reopenWorld(MinecraftServer server, String worldName) {
        var completion = new CompletableFuture<Boolean>().completeOnTimeout(false, 45, java.util.concurrent.TimeUnit.SECONDS);
        try {
            Class<?> mcClass = requireClass(MINECRAFT_CLASSES);
            Object mc = invokeNoArg(mcClass, null, "getInstance", "m_91087_", "method_1551");
            if (mc == null) {
                completion.complete(false);
                return completion;
            }
            invokeExecute(mcClass, mc, () -> {
                if (completion.isDone()) return;
                try {
                    LOG.log(System.Logger.Level.INFO, "Disconnecting singleplayer world {0} for rollback reopen", worldName);
                    disconnectToTitle(mcClass, mc);
                    CompletableFuture.runAsync(() -> waitServerStoppedAndReopen(mcClass, mc, server, worldName, completion));
                } catch (Exception | LinkageError failure) {
                    LOG.log(System.Logger.Level.WARNING, "Could not exit singleplayer world for rollback", failure);
                    completion.complete(false);
                }
            });
        } catch (Exception | LinkageError failure) {
            LOG.log(System.Logger.Level.WARNING, "Singleplayer world reopen bridge failed", failure);
            completion.complete(false);
        }
        return completion;
    }

    private static void waitServerStoppedAndReopen(Class<?> mcClass, Object mc, MinecraftServer oldServer,
                                                    String worldName, CompletableFuture<Boolean> completion) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (!oldServer.isStopped() && !completion.isDone() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                completion.complete(false);
                return;
            }
        }
        if (completion.isDone()) return;
        if (!oldServer.isStopped()) {
            LOG.log(System.Logger.Level.WARNING, "Timed out waiting for integrated server shutdown; aborting auto-reopen");
            completion.complete(false);
            return;
        }
        try {
            invokeExecute(mcClass, mc, () -> {
                if (completion.isDone()) return;
                try {
                    LOG.log(System.Logger.Level.INFO, "Reopening singleplayer world {0} after rollback", worldName);
                    openWorld(mcClass, mc, worldName);
                    completion.complete(true);
                } catch (Exception | LinkageError failure) {
                    LOG.log(System.Logger.Level.WARNING, "Could not reopen singleplayer world after rollback", failure);
                    completion.complete(false);
                }
            });
        } catch (Exception | LinkageError failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not schedule singleplayer world reopen on client thread", failure);
            completion.complete(false);
        }
    }

    /**
     * 严格遵循各版本原版 PauseScreen 退出单人世界的顺序：
     * - 1.21.10 / 1.21.11 / 26.x：优先调用 Minecraft.disconnectFromWorld(Component)（内部完整执行断开世界、保存关闭集成服务端）；
     * - 否则先调用 ClientLevel.disconnect()，再依次尝试 disconnectWithSavingScreen()、disconnect(Screen, boolean)、
     *   clearLevel(Screen) / disconnect(Screen)（绝不误调仅清客户端而不停服的 clearClientLevel）；
     * - 退图完成后显式 setScreen(new TitleScreen()) 释放鼠标并正确初始化标题界面。
     */
    private static void disconnectToTitle(Class<?> mcClass, Object mc) throws Exception {
        Class<?> screenClass = requireClass(SCREEN_CLASSES);
        Class<?> titleScreenClass = requireClass(TITLE_SCREEN_CLASSES);

        boolean cleared = false;
        // 1. MC 1.21.10 / 1.21.11 / 26.x: disconnectFromWorld(Component)
        for (String name : new String[]{"disconnectFromWorld", "method_73360"}) {
            Method fromWorld = findMethod(mcClass, name, Component.class);
            if (fromWorld != null) {
                LOG.log(System.Logger.Level.INFO, "Invoking Minecraft.{0}(Component)", name);
                fromWorld.invoke(mc, Component.translatable("menu.savingLevel"));
                cleared = true;
                break;
            }
        }

        if (!cleared) {
            // 先断开 ClientLevel（1.20.1 / 1.21.1 等版本必须先断 level 再停服）
            disconnectClientLevel(mcClass, mc);

            // 2. MC 1.21.10+: disconnectWithSavingScreen()
            for (String name : new String[]{"disconnectWithSavingScreen", "method_72099"}) {
                Method withSaving = findMethod(mcClass, name);
                if (withSaving != null) {
                    LOG.log(System.Logger.Level.INFO, "Invoking Minecraft.{0}()", name);
                    withSaving.invoke(mc);
                    cleared = true;
                    break;
                }
            }
        }

        Object savingScreen = cleared ? null : createSavingScreen();
        if (!cleared && savingScreen != null) {
            // 3. MC 1.21.1 / 1.21.10 / 1.21.11: disconnect(Screen, boolean)
            for (String name : new String[]{"disconnect", "method_18096", "method_76795"}) {
                Method twoArg = findMethod(mcClass, name, screenClass, boolean.class);
                if (twoArg != null) {
                    LOG.log(System.Logger.Level.INFO, "Invoking Minecraft.{0}(Screen, boolean)", name);
                    twoArg.invoke(mc, savingScreen, false);
                    cleared = true;
                    break;
                }
            }
        }
        if (!cleared && savingScreen != null) {
            // 4. MC 1.20.1 / 1.21.1: clearLevel(Screen) / disconnect(Screen)
            for (String name : new String[]{"clearLevel", "disconnect", "m_91320_", "method_56134", "method_18096"}) {
                Method singleArg = findMethod(mcClass, name, screenClass);
                if (singleArg != null) {
                    LOG.log(System.Logger.Level.INFO, "Invoking Minecraft.{0}(Screen)", name);
                    singleArg.invoke(mc, savingScreen);
                    cleared = true;
                    break;
                }
            }
        }
        if (!cleared) {
            for (String name : new String[]{"clearLevel", "disconnect", "m_91320_", "method_18099"}) {
                Method noArg = findMethod(mcClass, name);
                if (noArg != null) {
                    LOG.log(System.Logger.Level.INFO, "Invoking Minecraft.{0}()", name);
                    noArg.invoke(mc);
                    cleared = true;
                    break;
                }
            }
        }
        if (!cleared) {
            throw new NoSuchMethodException("No compatible Minecraft disconnect/clearLevel method found");
        }

        // 显式切换到 TitleScreen，确保鼠标释放与按钮正常初始化
        Object titleScreen = titleScreenClass.getDeclaredConstructor().newInstance();
        invokeSetScreen(mcClass, mc, screenClass, titleScreen);
    }

    private static void disconnectClientLevel(Class<?> mcClass, Object mc) {
        try {
            Object level = readField(mcClass, mc, "level", "f_91073_", "field_1687");
            if (level == null) {
                LOG.log(System.Logger.Level.WARNING, "Minecraft.level field not found or null during disconnect");
                return;
            }
            for (String name : new String[]{"disconnect", "m_7462_", "m_104592_", "method_8525"}) {
                Method noArg = findMethod(level.getClass(), name);
                if (noArg != null) {
                    noArg.invoke(level);
                    LOG.log(System.Logger.Level.INFO, "Called ClientLevel.{0}()", name);
                    return;
                }
            }
            for (String name : new String[]{"disconnect", "m_7462_", "method_8525"}) {
                Method withReason = findMethod(level.getClass(), name, Component.class);
                if (withReason != null) {
                    withReason.invoke(level, Component.translatable("menu.savingLevel"));
                    LOG.log(System.Logger.Level.INFO, "Called ClientLevel.{0}(Component)", name);
                    return;
                }
            }
            LOG.log(System.Logger.Level.WARNING, "No compatible ClientLevel.disconnect method found on {0}",
                level.getClass().getName());
        } catch (Throwable failure) {
            LOG.log(System.Logger.Level.WARNING, "ClientLevel.disconnect() failed", failure);
        }
    }

    private static Object createSavingScreen() {
        try {
            Class<?> savingClass = findClass(true, SAVING_SCREEN_CLASSES);
            if (savingClass == null) return null;
            var ctor = savingClass.getDeclaredConstructor(Component.class);
            ctor.setAccessible(true);
            return ctor.newInstance(Component.translatable("menu.savingLevel"));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void invokeSetScreen(Class<?> mcClass, Object mc, Class<?> screenClass, Object screen) {
        for (String name : new String[]{"setScreen", "m_91152_", "method_1507"}) {
            Method setScreen = findMethod(mcClass, name, screenClass);
            if (setScreen != null) {
                try {
                    setScreen.invoke(mc, screen);
                    return;
                } catch (Throwable failure) {
                    LOG.log(System.Logger.Level.WARNING, "Minecraft.setScreen failed", failure);
                }
            }
        }
    }

    private static Object createWorldOpenFlows(Class<?> mcClass, Object mc) throws Exception {
        Class<?> flowsClass = requireClass(WORLD_OPEN_FLOWS_CLASSES);
        for (String name : new String[]{"createWorldOpenFlows", "m_231484_", "m_231490_", "method_41735", "method_43589"}) {
            Method method = findMethod(mcClass, name);
            if (method != null && flowsClass.isAssignableFrom(method.getReturnType())) {
                return method.invoke(mc);
            }
        }
        // 按返回类型自动匹配，完全不依赖具体 SRG / Intermediary 编号
        for (Method method : mcClass.getMethods()) {
            if (method.getParameterCount() == 0 && flowsClass.isAssignableFrom(method.getReturnType())) {
                method.setAccessible(true);
                return method.invoke(mc);
            }
        }
        throw new IllegalStateException("WorldOpenFlows factory method not found on " + mcClass.getName());
    }

    private static void openWorld(Class<?> mcClass, Object mc, String worldName) throws Exception {
        Object flows = createWorldOpenFlows(mcClass, mc);
        if (flows == null) throw new IllegalStateException("WorldOpenFlows unavailable");
        Class<?> flowsClass = flows.getClass();
        Class<?> screenClass = requireClass(SCREEN_CLASSES);
        Class<?> titleScreenClass = requireClass(TITLE_SCREEN_CLASSES);
        Object titleScreen = titleScreenClass.getDeclaredConstructor().newInstance();

        // MC 1.20.4+ / 1.21.x / 26.x: openWorld(String, Runnable)
        for (String name : new String[]{"openWorld", "m_307168_", "method_57784", "method_54577"}) {
            Method method = findMethod(flowsClass, name, String.class, Runnable.class);
            if (method != null) {
                LOG.log(System.Logger.Level.INFO, "Invoking WorldOpenFlows.{0}(String, Runnable)", name);
                method.invoke(flows, worldName, (Runnable) () -> invokeSetScreen(mcClass, mc, screenClass, titleScreen));
                return;
            }
        }
        // MC 1.20.1: loadLevel(Screen, String)
        for (String name : new String[]{"loadLevel", "m_233145_", "method_41894"}) {
            Method method = findMethod(flowsClass, name, screenClass, String.class);
            if (method != null) {
                LOG.log(System.Logger.Level.INFO, "Invoking WorldOpenFlows.{0}(Screen, String)", name);
                method.invoke(flows, titleScreen, worldName);
                return;
            }
        }
        // 签名兜底：在 public 及 declared 方法中按参数类型查找 (String, Runnable) 或 (Screen, String)
        var candidates = new java.util.ArrayList<Method>();
        java.util.Collections.addAll(candidates, flowsClass.getMethods());
        java.util.Collections.addAll(candidates, flowsClass.getDeclaredMethods());
        for (Method method : candidates) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 2 && params[0] == String.class && params[1] == Runnable.class) {
                method.setAccessible(true);
                LOG.log(System.Logger.Level.INFO, "Invoking matched WorldOpenFlows.{0}(String, Runnable)", method.getName());
                method.invoke(flows, worldName, (Runnable) () -> invokeSetScreen(mcClass, mc, screenClass, titleScreen));
                return;
            }
            if (params.length == 2 && params[0] == screenClass && params[1] == String.class) {
                method.setAccessible(true);
                LOG.log(System.Logger.Level.INFO, "Invoking matched WorldOpenFlows.{0}(Screen, String)", method.getName());
                method.invoke(flows, titleScreen, worldName);
                return;
            }
        }
        throw new NoSuchMethodException("No compatible WorldOpenFlows openWorld/loadLevel method found");
    }

    private static void invokeExecute(Class<?> mcClass, Object mc, Runnable action) throws Exception {
        Method execute = findMethod(mcClass, "execute", Runnable.class);
        if (execute == null) throw new NoSuchMethodException("Minecraft.execute(Runnable) not found");
        execute.invoke(mc, action);
    }

    private static Object invokeNoArg(Class<?> type, Object target, String... names) throws Exception {
        for (String name : names) {
            Method method = findMethod(type, name);
            if (method != null) return method.invoke(target);
        }
        return null;
    }

    private static Object readField(Class<?> type, Object target, String... names) {
        for (String name : names) {
            try {
                Field field = type.getField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException | IllegalAccessException ignored) { }
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException | IllegalAccessException ignored) { }
        }
        return null;
    }

    private static Class<?> requireClass(String... candidates) throws ClassNotFoundException {
        Class<?> found = findClass(true, candidates);
        if (found == null) throw new ClassNotFoundException(String.join(" / ", candidates));
        return found;
    }

    private static Class<?> findClass(boolean initialize, String... candidates) {
        var loader = ClientWorldReopener.class.getClassLoader();
        for (String name : candidates) {
            try {
                return Class.forName(name, initialize, loader);
            } catch (ClassNotFoundException | LinkageError ignored) { }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params) {
        try {
            var method = type.getMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }
}
