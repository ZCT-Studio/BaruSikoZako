// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.backend;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 加载程序中立的注册合约。主机拥有捕获、调度、授权和恢复 */
public interface BackendProvider {
    String keyword();
    Map<String, String> defaults();
    Settings configure(Map<String, String> settings);
    List<Command> commands();

    /** 将旧版扁平配置迁移到当前配置格式；无需迁移时原样返回 */
    default Map<String, String> migrate(Map<String, String> settings) { return settings; }

    record Command(String keyword, String operation, boolean needsBaseline, boolean optionalBaseline) {
        public Command(String keyword, String operation, boolean needsBaseline) {
            this(keyword, operation, needsBaseline, false);
        }
    }

    interface Settings {
        default int maxFullBackups() { return 0; }

        default int maxFullBackups(String operation) { return maxFullBackups(); }

        default java.util.Optional<UUID> configuredBaseline() { return java.util.Optional.empty(); }

        default long maintenanceIntervalSeconds() { return 0; }

        default long maxBackupAgeSeconds() { return 0; }

        default boolean strictAgeDeletion() { return false; }

        default boolean supports(String operation) { return operation.equals("FULL") || operation.equals("CONFIGURED"); }

        /**
         * 启用可选基线的差异模式收到 null 时，应使用已配置基线，否则自行选择最新兼容全量。
         * 没有兼容全量时，由后端建立全量基线或抛出 IOException。
         */
        ManagedRepository open(Path path, DirectoryPersistence persistence, String operation, UUID baseline)
            throws IOException;
    }

    @FunctionalInterface
    interface DirectoryPersistence {
        void force(Path directory) throws IOException;
    }
}
