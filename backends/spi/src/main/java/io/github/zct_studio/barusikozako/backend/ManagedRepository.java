// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.backend;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 向主机公开的快照操作与后端的存储格式无关 */
public interface ManagedRepository extends Repository {
    SnapshotPage snapshots(Optional<UUID> after, int limit, long manifestBytes) throws IOException;
    boolean isCommitted(UUID snapshotId, UUID operationId) throws IOException;
    void deleteIndependentSnapshot(UUID id, CommitGate checkpoint, CommitGate gate) throws IOException;

    @FunctionalInterface
    interface RemovalGuard {
        void check(UUID id) throws IOException;
    }

    default List<UUID> oldestFullBackups(int count, boolean retention, long metadataBudget) throws IOException {
        throw new IOException("Backup retention unsupported");
    }

    /** 为指定来源计算数量保留候选；现有后端默认沿用其仓库范围策略。 */
    default List<UUID> oldestFullBackups(int count, boolean retention, long metadataBudget, String source) throws IOException {
        return oldestFullBackups(count, retention, metadataBudget);
    }

    default List<UUID> expiredFullBackups(Instant cutoff, boolean strict, long metadataBudget) throws IOException {
        return List.of();
    }

    default List<UUID> previewSnapshotFamilies(List<UUID> roots, RemovalGuard guard) throws IOException {
        throw new IOException("Backup family cleanup preview unsupported");
    }

    default List<UUID> previewSnapshotFamilies(List<UUID> roots, boolean fullOnly, RemovalGuard guard) throws IOException {
        if (fullOnly) return previewSnapshotFamilies(roots, guard);
        throw new IOException("Backup family cleanup preview unsupported");
    }

    default int deleteSnapshotFamilies(List<UUID> roots, boolean fullOnly, RemovalGuard guard,
                                       CommitGate checkpoint, CommitGate gate) throws IOException {
        if (fullOnly || roots.size() != 1) throw new IOException("Backup family cleanup unsupported");
        guard.check(roots.get(0));
        deleteIndependentSnapshot(roots.get(0), checkpoint, gate);
        return 1;
    }

    /** 已提交快照当前的本地目录，未找到或后端没有本地目录时返回空值 */
    default Optional<Path> snapshotDirectory(UUID id, long metadataBudget) throws IOException {
        return Optional.empty();
    }

    /** 从已提交快照的元数据读取备份创建时间 */
    default Optional<Instant> snapshotCreatedAt(UUID id, long metadataBudget) throws IOException {
        return Optional.empty();
    }

    default java.util.OptionalLong archiveBytes(UUID id) throws IOException {
        return java.util.OptionalLong.empty();
    }

    /** 记录展示用的耗时与逻辑体积；不支持的后端可以忽略 */
    default void recordStats(UUID id, java.time.Duration elapsed, long logicalBytes) throws IOException {}

    default void rebuild(UUID source, Snapshot target, UUID operation, Preparation limits, CommitGate gate)
        throws IOException {
        throw new IOException("Snapshot rebuild unsupported");
    }

    default long collectUnreferencedBlocks(int limit, long metadataBudget, CommitGate checkpoint) throws IOException {
        return 0;
    }

    default long collectUnreferencedBlocks(int limit, long metadataBudget, boolean forceSweep, CommitGate checkpoint)
        throws IOException {
        return collectUnreferencedBlocks(limit, metadataBudget, checkpoint);
    }

    /** Detailed result for callers that need to distinguish an empty sweep from a skipped one. */
    default BlockCollection collectUnreferencedBlocksResult(int limit, long metadataBudget, boolean forceSweep,
                                                             CommitGate checkpoint) throws IOException {
        return BlockCollection.swept(collectUnreferencedBlocks(limit, metadataBudget, forceSweep, checkpoint));
    }

    enum BlockCollectionStatus { RECLAIMED, NOTHING_RECLAIMED, SKIPPED_MARK_BUDGET, DISABLED }

    record BlockCollection(BlockCollectionStatus status, long reclaimedBytes) {
        public static BlockCollection swept(long bytes) {
            return new BlockCollection(bytes > 0 ? BlockCollectionStatus.RECLAIMED : BlockCollectionStatus.NOTHING_RECLAIMED,
                bytes);
        }
    }

    record SnapshotPage(List<Snapshot> entries, Optional<UUID> next) {
        public SnapshotPage {
            entries = List.copyOf(entries);
        }
    }

    class CommitUncertain extends IOException {
        public CommitUncertain(String message, IOException cause) { super(message, cause); }
        public CommitUncertain(IOException cause) { super(cause.getMessage(), cause); }
    }
}
