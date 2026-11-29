// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.api;

/**
 * 宿主可在生命周期内授予访问权限的集成入口。
 *
 * <p>实现类可以通过以下任一方式被宿主发现，三种方式可以并存，且都以 mod 容器 ID 作为集成身份：
 * <ul>
 *   <li>Fabric/Quilt：在 {@code fabric.mod.json} 的 {@code barusikozako:backup_api} entrypoint 中声明类名；</li>
 *   <li>NeoForge/Forge：在自己的 {@code ModContainer} 上注册 {@code ZakoBakIntegration} 扩展点；</li>
 *   <li>所有加载器：在 JAR 内放置
 *       {@code META-INF/services/io.github.zct_studio.barusikozako.api.BackupIntegration}
 *       并写入实现类名，无需引用任何加载器类型。</li>
 * </ul>
 *
 * <p>服务文件中的实现类必须能被宿主类加载器加载，并具备 public 无参构造。
 * 同一 mod 同时使用多种方式时，entrypoint 或扩展点优先，服务文件作为回退。
 *
 * <p>交付顺序：先 {@link #onBackupService(BackupService)}，再
 * {@link #onGameContext(GameContext)}。两个回调都在游戏线程之外的集成线程上执行。
 */
@FunctionalInterface
public interface BackupIntegration {
    /** 在游戏和任务线程之外的主机集成线程上接收可撤销服务 */
    void onBackupService(BackupService service);

    /**
     * 接收服务器状态视图，在 {@link #onBackupService(BackupService)} 之后调用一次。
     *
     * <p>默认实现为空，只实现备份功能的旧扩展无需改动即可继续工作；需要在线人数、
     * 世界状态或服务器事件的扩展重写该方法并在其中注册监听器。
     *
     * @param context 只读状态视图；服务器停止后其查询会失败，不会返回过期状态
     */
    default void onGameContext(GameContext context) {}
}
