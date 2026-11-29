// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.api;

/**
 * 服务器生命周期与玩家状态事件。
 *
 * <p>宿主在自己的集成线程上回调，绝不在游戏主线程执行；实现必须立即返回，
 * 不得等待备份任务、不得阻塞。回调抛出的异常由宿主隔离，不会影响其它监听器。
 *
 * <p>事件语义：
 * <ul>
 *   <li>{@link #onServerStarted()}：世界加载完成、备份服务就绪后触发一次；</li>
 *   <li>{@link #onServerEmpty()}：在线人数由非零变为零时触发；</li>
 *   <li>{@link #onServerOccupied()}：在线人数由零变为非零时触发。</li>
 * </ul>
 *
 * <p>持续无人在线不会重复触发 {@code onServerEmpty}，持续有人在线不会重复触发
 * {@code onServerOccupied}；服务器启动时的初始状态、以及关闭过程中的变化都不产生事件。
 * 监听器注册之前发生的事件不会补发。
 */
public interface ServerEventListener {

    /** 服务器启动完成、世界已加载。 */
    default void onServerStarted() {}

    /** 在线人数从大于零变为零。 */
    default void onServerEmpty() {}

    /** 在线人数从零变为大于零。 */
    default void onServerOccupied() {}
}
