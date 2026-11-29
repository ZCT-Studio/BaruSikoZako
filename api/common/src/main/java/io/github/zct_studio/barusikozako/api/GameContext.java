// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.api;

/**
 * 宿主提供的只读服务器状态视图。
 *
 * <p>线程约定：所有方法都可以从任意线程调用，宿主保证不阻塞调用线程、不等待游戏主线程、
 * 不触发世界保存。需要修改游戏状态的操作（例如发送消息）由宿主转发到游戏线程，
 * 方法本身立即返回。
 *
 * <p>一致性约定：{@link #getOnlinePlayerCount()} 返回调用时刻的一致快照，
 * 同一次条件求值不会读到两个不同的玩家数量。
 *
 * <p>失败约定：服务器未运行、世界未加载或状态不可用时，查询方法抛出
 * {@link IllegalStateException}，而不是返回 {@code 0}。调用方必须把异常视为
 * “状态不可用”并跳过依赖该状态的判断；把失败当成“无人在线”会导致错误触发。
 *
 * <p>生命周期约定：世界卸载或服务器停止后，本对象的查询会立即失败，不会返回过期状态；
 * 需要在新会话中重新获取由宿主交付的实例。
 */
public interface GameContext {

    /**
     * 当前在线玩家数量。
     *
     * @throws IllegalStateException 服务器未运行或世界未加载
     */
    int getOnlinePlayerCount();

    /** 是否为独立服务器。该值在会话内不变。 */
    boolean isDedicatedServer();

    /** 世界是否已加载完成且仍处于可查询状态。 */
    boolean isWorldLoaded();

    /**
     * 向在线管理员发送一条消息。消息在游戏线程投递，方法立即返回。
     *
     * @throws IllegalStateException 服务器未运行
     */
    void sendMessageToAdmins(String message);

    /**
     * 向全部在线玩家发送一条消息。消息在游戏线程投递，方法立即返回。
     *
     * @throws IllegalStateException 服务器未运行
     */
    void sendMessageToPlayers(String message);

    /**
     * 注册服务器事件监听器。
     *
     * <p>返回的句柄用于主动解除订阅，关闭操作具备幂等性；重复注册同一个监听器实例
     * 返回的句柄不会产生第二份投递。服务器关闭时宿主会清理全部订阅。
     *
     * @throws IllegalStateException 服务器已经停止
     */
    AutoCloseable subscribeServerEvents(ServerEventListener listener);
}
