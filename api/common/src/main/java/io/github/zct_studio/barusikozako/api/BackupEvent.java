// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.api;

import java.util.Optional;
import java.util.UUID;

/** 观察事件。监听器无法阻止或修改原始操作 */
public sealed interface BackupEvent {
    /** 实际执行的杂鱼备份命令。配置写入的值会被隐藏 */
    record Command(String input, String executor, Optional<UUID> playerId) implements BackupEvent {}

    /** 已受理的任务或已经生效的操作。任务完成时包含最终结果 */
    record Operation(Kind kind, String actor, Optional<TaskId> taskId, Optional<TaskResult> result)
        implements BackupEvent {}

    enum Kind {
        BACKUP, REBUILD, VERIFY, DELETE, ROLLBACK_QUEUED, CANCEL_TASK,
        RECOVERY_QUEUED, RECOVERY_CLEANED, CANCEL_ROLLBACK, CANCEL_RECOVERY,
        UPDATE_CONFIGURATION, UPDATE_BACKEND_CONFIGURATION, REGISTER_WORLD_EXCLUSION,
        OFFLINE_ROLLBACK, OFFLINE_RECOVERY,
        ROLLBACK_RESTART_REQUESTED, ROLLBACK_RESTART_CANCELLED, ROLLBACK_RESTART_FAILED
    }

    /** 第三方集成标识与所调用的公共方法。事件不含入参和返回值 */
    record ApiCall(String integrationId, String method) implements BackupEvent {}
}
