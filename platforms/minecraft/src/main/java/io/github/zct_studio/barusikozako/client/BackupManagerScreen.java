// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.client;

import com.mojang.blaze3d.platform.InputConstants;
import io.github.zct_studio.barusikozako.SingleplayerBackupBridge;
import io.github.zct_studio.barusikozako.backend.ConfigUnits;
import io.github.zct_studio.barusikozako.runtime.BackupService;
import io.github.zct_studio.barusikozako.runtime.TaskResult;
import io.github.zct_studio.barusikozako.runtime.TaskState;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
//? if mc >= 26
import net.minecraft.client.gui.GuiGraphicsExtractor;
//? else
//?~ import net.minecraft.client.gui.GuiGraphics;
//? end
//? if mc >= 1.21.9
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
//? end

/**
 * 单人游戏原生备份管理界面。
 * 采用轻量自绘滚动列表（不继承跨版本频繁变动的 ObjectSelectionList），
 * 所有 I/O 与备份/校验/删除/恢复均通过 SingleplayerBackupBridge 在后台线程异步执行。
 */
public final class BackupManagerScreen extends Screen {
    private static final DateTimeFormatter TIME_FORMAT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final int ROW_HEIGHT = 36;
    private static final int HEADER_HEIGHT = 48;
    private static final int FOOTER_HEIGHT = 64;

    private final Screen parent;
    private final SingleplayerBackupBridge bridge;

    private List<BackupService.SnapshotInfo> snapshots = List.of();
    private Optional<BackupService.PendingRollback> pendingRollback = Optional.empty();
    private int selectedIndex = -1;
    private double scrollOffset;
    private boolean loading;
    private boolean busy;
    private Component statusMessage = Component.empty();
    private int statusColor = 0xFFE0E0E0;

    private Button backupButton;
    private Button refreshButton;
    private Button verifyButton;
    private Button restoreButton;
    private Button deleteButton;
    private Button cancelRollbackButton;

    private int listLeft;
    private int listTop;
    private int listRight;
    private int listBottom;
    private int detailLeft;
    private int detailRight;

    public BackupManagerScreen(Screen parent, SingleplayerBackupBridge bridge) {
        super(Component.translatable("gui.backup.title"));
        this.parent = parent;
        this.bridge = bridge;
    }

    @Override
    protected void init() {
        int margin = Math.max(12, Math.min(24, width / 24));
        int contentWidth = width - margin * 2;
        listTop = HEADER_HEIGHT;
        listBottom = height - FOOTER_HEIGHT;
        listLeft = margin;
        listRight = listLeft + (int) ((contentWidth - 10) * 0.56);
        detailLeft = listRight + 10;
        detailRight = width - margin;

        int topY = 22;
        int topWidth = (contentWidth - 12) / 3;
        backupButton = addRenderableWidget(Button.builder(Component.translatable("gui.backup.action.backup"),
            ignored -> triggerBackup()).bounds(margin, topY, topWidth, 20).build());
        refreshButton = addRenderableWidget(Button.builder(Component.translatable("gui.backup.action.refresh"),
            ignored -> reload()).bounds(margin + topWidth + 6, topY, topWidth, 20).build());
        cancelRollbackButton = addRenderableWidget(Button.builder(
            Component.translatable("gui.backup.action.cancel_rollback"),
            ignored -> cancelRollback()).bounds(width - margin - topWidth, topY, topWidth, 20).build());

        int bottomY = height - 28;
        int actionWidth = (contentWidth - 18) / 4;
        verifyButton = addRenderableWidget(Button.builder(Component.translatable("gui.backup.action.verify"),
            ignored -> triggerVerify()).bounds(margin, bottomY, actionWidth, 20).build());
        restoreButton = addRenderableWidget(Button.builder(Component.translatable("gui.backup.action.restore"),
            ignored -> confirmRestore()).bounds(margin + actionWidth + 6, bottomY, actionWidth, 20).build());
        deleteButton = addRenderableWidget(Button.builder(Component.translatable("gui.backup.action.delete"),
            ignored -> confirmDelete()).bounds(margin + (actionWidth + 6) * 2, bottomY, actionWidth, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_BACK, ignored -> onClose())
            .bounds(width - margin - actionWidth, bottomY, actionWidth, 20).build());

        updateButtons();
        if (!busy && !loading) reload();
    }

    public static void openScreen(net.minecraft.client.Minecraft mc, Screen screen) {
        if (mc == null) return;
//? if mc >= 26.2
        mc.gui.setScreen(screen);
//? else
//?~         mc.setScreen(screen);
//? end
    }

    public static void openOffline(Minecraft mc, Screen parent, String worldId, String worldName) {
        java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return SingleplayerBackupBridge.offline(worldId, worldName);
            } catch (java.io.IOException | RuntimeException failure) {
                throw new java.util.concurrent.CompletionException(failure);
            }
        }).whenComplete((bridge, failure) -> mc.execute(() -> {
            if (currentScreen(mc) != parent) {
                if (bridge != null) bridge.close();
                return;
            }
            if (failure != null) {
                var message = failure.getCause() == null ? failure.getMessage() : failure.getCause().getMessage();
                openScreen(mc, new ConfirmScreen(ignored -> openScreen(mc, parent),
                    Component.translatable("gui.backup.unavailable"),
                    Component.translatable("gui.backup.status.failed", message),
                    CommonComponents.GUI_BACK, CommonComponents.GUI_CANCEL));
                return;
            }
            openScreen(mc, new BackupManagerScreen(parent, bridge));
        }));
    }

    @Override
    public void onClose() {
        if (busy) return;
        bridge.close();
        openScreen(minecraft, parent);
    }

    @Override
    public boolean isPauseScreen() {
        return !bridge.isCapturing();
    }

    private Optional<BackupService.BackupOperator> currentOperator() {
        if (minecraft == null || minecraft.player == null) return Optional.empty();
        return Optional.of(new BackupService.BackupOperator(
            minecraft.player.getName().getString(),
            Optional.of(minecraft.player.getUUID())));
    }

    private void reload() {
        loading = true;
        updateButtons();
        bridge.listSnapshots().whenComplete((items, failure) -> runOnClient(() -> {
            if (failure != null) {
                setStatus(Component.translatable("gui.backup.status.failed", failure.getMessage()), 0xFFFF6666);
            } else {
                var previous = selectedSnapshot();
                snapshots = items;
                selectedIndex = snapshots.isEmpty() ? -1 : 0;
                if (previous != null) {
                    for (int i = 0; i < snapshots.size(); i++) {
                        if (snapshots.get(i).snapshot().equals(previous.snapshot())) {
                            selectedIndex = i;
                            break;
                        }
                    }
                }
                ensureVisible(selectedIndex);
            }
            bridge.pendingRollback().whenComplete((pending, pendingFailure) -> runOnClient(() -> {
                if (pendingFailure == null) pendingRollback = pending;
                loading = false;
                updateButtons();
            }));
        }));
    }

    private void triggerBackup() {
        var submission = bridge.createBackup(currentOperator());
        if (submission instanceof BackupService.Submission.Accepted accepted) {
            setBusy(true);
            setStatus(Component.translatable("gui.backup.status.backup_started"), 0xFF99CCFF);
            accepted.completion().whenComplete((result, failure) -> runOnClient(() -> {
                setBusy(false);
                if (failure != null || !(result instanceof TaskResult.BackupCommitted)) {
                    showFailure(result, failure);
                } else {
                    setStatus(Component.translatable("gui.backup.status.backup_done"), 0xFF66FF66);
                    reload();
                }
            }));
        } else if (submission instanceof BackupService.Submission.Rejected rejected) {
            showRejection(rejected);
        }
    }

    private void triggerVerify() {
        var selected = selectedSnapshot();
        if (selected == null) return;
        var submission = bridge.verifySnapshot(selected.snapshot(), currentOperator());
        if (submission instanceof BackupService.Submission.Accepted accepted) {
            setBusy(true);
            setStatus(Component.translatable("gui.backup.loading"), 0xFF99CCFF);
            accepted.completion().whenComplete((result, failure) -> runOnClient(() -> {
                setBusy(false);
                if (result instanceof TaskResult.VerificationComplete ok) {
                    setStatus(Component.translatable("gui.backup.status.verify_done",
                        ok.entries(), formatBytes(ok.bytes())), 0xFF66FF66);
                } else {
                    showFailure(result, failure);
                }
            }));
        } else if (submission instanceof BackupService.Submission.Rejected rejected) {
            showRejection(rejected);
        }
    }

    private void confirmRestore() {
        var selected = selectedSnapshot();
        if (selected == null || minecraft == null) return;
        String shortId = shortId(selected.snapshot().snapshotId());
        Component body = selected.consistency() == BackupService.Consistency.RELAXED
            ? Component.translatable("gui.backup.confirm.restore_relaxed")
            : Component.translatable("gui.backup.confirm.restore_body", shortId);
        openScreen(minecraft, new ConfirmScreen(confirmed -> {
            setBusy(confirmed);
            openScreen(minecraft, this);
            if (!confirmed) return;
            setStatus(Component.translatable("gui.backup.status.restore_reopening"), 0xFF99CCFF);
            bridge.rollbackAndReopen(selected.snapshot(), currentOperator()).whenComplete((outcome, failure) ->
                runOnClient(() -> {
                    if (outcome == BackupService.RestartResult.REQUESTED && bridge.isOffline()) {
                        if (bridge.reopenOfflineWorld()) {
                            bridge.close();
                            return;
                        }
                        setBusy(false);
                        setStatus(Component.translatable("rollback.restart.failed"), 0xFFFFCC66);
                        reload();
                        return;
                    }
                    setBusy(false);
                    if (!isCurrentScreen() || outcome == BackupService.RestartResult.REQUESTED) return;
                    if (failure != null) {
                        showFailure(null, failure);
                    } else {
                        String key = switch (outcome) {
                            case ALREADY_REQUESTED -> "rollback.restart.already_requested";
                            case UNSUPPORTED -> "rollback.restart.unsupported";
                            default -> "rollback.restart.failed";
                        };
                        setStatus(Component.translatable(key), 0xFFFFCC66);
                    }
                    reload();
                }));
        }, Component.translatable("gui.backup.confirm.restore_title"), body));
    }

    private void confirmDelete() {
        var selected = selectedSnapshot();
        if (selected == null || minecraft == null) return;
        setBusy(true);
        bridge.previewDeleteFamily(selected.snapshot()).whenComplete((family, failure) -> runOnClient(() -> {
            if (!isCurrentScreen()) {
                setBusy(false);
                return;
            }
            if (failure != null) {
                setBusy(false);
                setStatus(Component.translatable("delete.unavailable"), 0xFFFF6666);
                return;
            }
            int dependants = Math.max(0, family.size() - 1);
            Set<String> confirmedSet = dependants > 0
                ? family.stream().map(UUID::toString).collect(Collectors.toUnmodifiableSet())
                : Set.of();
            Component body = dependants > 0
                ? Component.translatable("gui.backup.confirm.delete_dependants", dependants)
                : Component.translatable("gui.backup.confirm.delete_single", shortId(selected.snapshot().snapshotId()));
            openScreen(minecraft, new ConfirmScreen(confirmed -> {
                setBusy(confirmed);
                openScreen(minecraft, this);
                if (!confirmed) return;
                var submission = bridge.deleteSnapshot(selected.snapshot(), confirmedSet, currentOperator());
                if (submission instanceof BackupService.Submission.Accepted accepted) {
                    accepted.completion().whenComplete((result, err) -> runOnClient(() -> {
                        setBusy(false);
                        if (err != null || !(result instanceof TaskResult.Deleted)) {
                            showFailure(result, err);
                        } else {
                            setStatus(Component.translatable("gui.backup.status.delete_done"), 0xFF66FF66);
                            reload();
                        }
                    }));
                } else if (submission instanceof BackupService.Submission.Rejected rejected) {
                    setBusy(false);
                    showRejection(rejected);
                }
            }, Component.translatable("gui.backup.confirm.delete_title"), body));
        }));
    }

    private void cancelRollback() {
        String actor = currentOperator().map(BackupService.BackupOperator::name).orElse("gui");
        var pending = pendingRollback.orElse(null);
        if (pending == null) return;
        setBusy(true);
        bridge.cancelPendingRollback(actor, pending.recovery()).whenComplete((cancelled, failure) -> runOnClient(() -> {
            setBusy(false);
            if (failure != null) {
                showFailure(null, failure);
            } else {
                if (Boolean.TRUE.equals(cancelled)) {
                    setStatus(Component.translatable("gui.backup.status.cancelled_rollback"), 0xFF66FF66);
                }
                reload();
            }
        }));
    }

    private BackupService.SnapshotInfo selectedSnapshot() {
        return selectedIndex >= 0 && selectedIndex < snapshots.size() ? snapshots.get(selectedIndex) : null;
    }

    private boolean isCurrentScreen() {
        return minecraft != null && currentScreen(minecraft) == this;
    }

    public static Screen currentScreen(Minecraft minecraft) {
//? if mc >= 26.2
        return minecraft.gui.screen();
//? else
//?~         return minecraft.screen;
//? end
    }

    private void setStatus(Component text, int color) {
        statusMessage = text;
        statusColor = color;
    }

    private void showFailure(TaskResult result, Throwable failure) {
        Object reason = failure != null ? java.util.Objects.toString(failure.getMessage(), failure.getClass().getSimpleName()) : result;
        if (failure == null && result instanceof TaskResult.Failed failed) {
            reason = Component.translatable("failure." + failed.reason().name().toLowerCase(Locale.ROOT));
        }
        setStatus(Component.translatable("gui.backup.status.failed", reason), 0xFFFF6666);
    }

    private void showRejection(BackupService.Submission.Rejected rejected) {
        var reason = Component.translatable("rejection." + rejected.reason().name().toLowerCase(Locale.ROOT));
        setStatus(Component.translatable("gui.backup.status.failed", reason), 0xFFFFCC66);
    }

    private void updateButtons() {
        boolean ready = !loading && !busy;
        boolean hasSelection = ready && selectedSnapshot() != null;
        backupButton.active = ready;
        refreshButton.active = ready;
        if (verifyButton != null) verifyButton.active = hasSelection;
        if (restoreButton != null) restoreButton.active = hasSelection;
        if (deleteButton != null) deleteButton.active = hasSelection;
        if (cancelRollbackButton != null) {
//? if mc >= 26.4
            cancelRollbackButton.setVisible(pendingRollback.isPresent());
//? else
//?~             cancelRollbackButton.visible = pendingRollback.isPresent();
//? end
            cancelRollbackButton.active = ready && pendingRollback.isPresent();
        }
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        updateButtons();
    }

    private void runOnClient(Runnable action) {
        if (minecraft != null) minecraft.execute(action);
    }

    private void clampScroll() {
        int visibleHeight = Math.max(1, listBottom - listTop);
        int contentHeight = snapshots.size() * ROW_HEIGHT;
        double maxScroll = Math.max(0, contentHeight - visibleHeight);
        if (scrollOffset < 0) scrollOffset = 0;
        if (scrollOffset > maxScroll) scrollOffset = maxScroll;
    }

    private boolean handleClick(double mouseX, double mouseY, int button) {
//? if mc >= 26.2
        int leftButton = InputConstants.MOUSE_BUTTON_LEFT;
//? else
//?~         int leftButton = 0;
//? end
        if (button == leftButton && mouseX >= listLeft && mouseX < listRight && mouseY >= listTop && mouseY < listBottom) {
            int index = (int) ((mouseY - listTop + scrollOffset) / ROW_HEIGHT);
            if (index >= 0 && index < snapshots.size()) {
                selectedIndex = index;
                updateButtons();
                return true;
            }
        }
        return false;
    }

    private boolean handleScroll(double mouseX, double mouseY, double deltaY) {
        if (mouseX >= listLeft && mouseX <= listRight && mouseY >= listTop && mouseY <= listBottom) {
            scrollOffset -= deltaY * 18.0;
            clampScroll();
            return true;
        }
        return false;
    }

    private boolean handleKey(int keyCode) {
        if (snapshots.isEmpty()) return false;
        if (keyCode == InputConstants.KEY_UP) {
            selectedIndex = Math.max(0, selectedIndex - 1);
            ensureVisible(selectedIndex);
            updateButtons();
            return true;
        }
        if (keyCode == InputConstants.KEY_DOWN) {
            selectedIndex = Math.min(snapshots.size() - 1, selectedIndex + 1);
            ensureVisible(selectedIndex);
            updateButtons();
            return true;
        }
        return false;
    }

    private void ensureVisible(int index) {
        int rowTop = index * ROW_HEIGHT;
        int rowBottom = rowTop + ROW_HEIGHT;
        int visibleHeight = Math.max(1, listBottom - listTop);
        if (rowTop < scrollOffset) scrollOffset = rowTop;
        else if (rowBottom > scrollOffset + visibleHeight) scrollOffset = rowBottom - visibleHeight;
        clampScroll();
    }

//? if mc >= 1.21.9
    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (handleClick(event.x(), event.y(), event.button())) return true;
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (handleKey(event.key())) return true;
        return super.keyPressed(event);
    }
//? else
//?~     @Override
//?~     public boolean mouseClicked(double mouseX, double mouseY, int button) {
//?~         if (handleClick(mouseX, mouseY, button)) return true;
//?~         return super.mouseClicked(mouseX, mouseY, button);
//?~     }
//?~
//?~     @Override
//?~     public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
//?~         if (handleKey(keyCode)) return true;
//?~         return super.keyPressed(keyCode, scanCode, modifiers);
//?~     }
//? end

//? if mc >= 1.20.2
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (handleScroll(mouseX, mouseY, scrollY)) return true;
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }
//? else
//?~     @Override
//?~     public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
//?~         if (handleScroll(mouseX, mouseY, delta)) return true;
//?~         return super.mouseScrolled(mouseX, mouseY, delta);
//?~     }
//? end

//? if mc >= 26
//? if mc >= 26.4
    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        super.extractRenderState(graphics);
        renderContent(graphics, graphics.mouseX(), graphics.mouseY());
    }
//? else
//?~     @Override
//?~     public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
//?~         super.extractRenderState(graphics, mouseX, mouseY, partialTick);
//?~         renderContent(graphics, mouseX, mouseY);
//?~     }
//? end

    private void renderContent(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        g.centeredText(font, Component.literal(trimToWidth(title.getString() + " — " + bridge.worldName(), width - 16)), width / 2, 8, 0xFFFFFFFF);
        drawPanels(g, mouseX, mouseY);
    }

    private void drawText(GuiGraphicsExtractor g, Component text, int x, int y, int color) {
        g.text(font, trimToWidth(text.getString(), width - x - 8), x, y, color);
    }

    private void drawText(GuiGraphicsExtractor g, String text, int x, int y, int color) {
        g.text(font, trimToWidth(text, width - x - 8), x, y, color);
    }

    private void drawPanels(GuiGraphicsExtractor g, int mouseX, int mouseY) {
//? else
//?~     @Override
//?~     public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
//?~         renderBeforeWidgets(graphics);
//?~         super.render(graphics, mouseX, mouseY, partialTick);
//?~         graphics.drawCenteredString(font, trimToWidth(title.getString() + " — " + bridge.worldName(), width - 16), width / 2, 8, 0xFFFFFF);
//?~         drawPanels(graphics, mouseX, mouseY);
//?~     }
//?~
//?~     private void drawText(GuiGraphics g, Component text, int x, int y, int color) {
//?~         g.drawString(font, trimToWidth(text.getString(), width - x - 8), x, y, color);
//?~     }
//?~
//?~     private void drawText(GuiGraphics g, String text, int x, int y, int color) {
//?~         g.drawString(font, trimToWidth(text, width - x - 8), x, y, color);
//?~     }
//?~
//?~     private void drawPanels(GuiGraphics g, int mouseX, int mouseY) {
//? end
        // 左侧快照列表底板
        g.fill(listLeft, listTop, listRight, listBottom, 0x90000000);
        // 右侧详情底板
        g.fill(detailLeft, listTop, detailRight, listBottom, 0x70000000);

        g.enableScissor(listLeft, listTop, listRight, listBottom);
        if (loading) {
            drawText(g, Component.translatable("gui.backup.loading"), listLeft + 8, listTop + 10, 0xFFAAAAAA);
        } else if (snapshots.isEmpty()) {
            drawText(g, Component.translatable("gui.backup.empty"), listLeft + 8, listTop + 10, 0xFFAAAAAA);
        } else {
            for (int i = 0; i < snapshots.size(); i++) {
                int rowTop = listTop + i * ROW_HEIGHT - (int) scrollOffset;
                int rowBottom = rowTop + ROW_HEIGHT - 2;
                if (rowBottom < listTop || rowTop > listBottom) continue;
                boolean hovered = mouseX >= listLeft && mouseX <= listRight && mouseY >= Math.max(listTop, rowTop)
                    && mouseY <= Math.min(listBottom, rowBottom);
                if (i == selectedIndex) {
                    g.fill(listLeft + 2, rowTop, listRight - 2, rowBottom, 0xAA3B5C8A);
                } else if (hovered) {
                    g.fill(listLeft + 2, rowTop, listRight - 2, rowBottom, 0x55FFFFFF);
                }
                var snap = snapshots.get(i);
                String timeText = TIME_FORMAT.format(snap.createdAt());
                String layout = snap.layout().map(Enum::name).orElse("FULL");
                String tag = "[" + layout + "]" + (snap.consistency() == BackupService.Consistency.RELAXED ? " [!]" : "");
                drawText(g, trimToWidth(timeText + " " + tag, listRight - listLeft - 12), listLeft + 6, rowTop + 5, 0xFFFFFFFF);
                String sizeText = snap.archiveBytes().isPresent() ? formatBytes(snap.archiveBytes().getAsLong()) : "-";
                String note = snap.trigger().map(t -> t.reason()).orElse("");
                String sub = shortId(snap.snapshot().snapshotId()) + " · " + sizeText + (note.isBlank() ? "" : " · " + note);
                drawText(g, trimToWidth(sub, listRight - listLeft - 12), listLeft + 6, rowTop + 19, 0xFFB0B0B0);
            }
        }
        g.disableScissor();

        // 右侧详情
        int dy = listTop + 8;
        int dx = detailLeft + 8;
        int detailWidth = Math.max(60, detailRight - detailLeft - 16);
        var selected = selectedSnapshot();
        if (selected == null) {
            drawText(g, Component.translatable("gui.backup.detail.none"), dx, dy, 0xFFAAAAAA);
        } else {
            drawText(g, TIME_FORMAT.format(selected.createdAt()), dx, dy, 0xFFFFFFFF);
            dy += 14;
            drawText(g, Component.translatable("gui.backup.detail.id", shortId(selected.snapshot().snapshotId())), dx, dy, 0xFFCCCCCC);
            dy += 14;
            drawText(g, Component.translatable("gui.backup.detail.layout", selected.layout().map(Enum::name).orElse("FULL")), dx, dy, 0xFFCCCCCC);
            dy += 14;
            drawText(g, Component.translatable("gui.backup.detail.consistency", selected.consistency().name()), dx, dy,
                selected.consistency() == BackupService.Consistency.RELAXED ? 0xFFFFCC66 : 0xFF88FF88);
            dy += 14;
            String arc = selected.archiveBytes().isPresent() ? formatBytes(selected.archiveBytes().getAsLong()) : "-";
            String log = selected.logicalBytes().isPresent() ? formatBytes(selected.logicalBytes().getAsLong()) : "-";
            drawText(g, Component.translatable("gui.backup.detail.archive", arc), dx, dy, 0xFFCCCCCC);
            dy += 14;
            drawText(g, Component.translatable("gui.backup.detail.logical", log), dx, dy, 0xFFCCCCCC);
            dy += 14;
            if (selected.elapsed().isPresent()) {
                drawText(g, Component.translatable("gui.backup.detail.elapsed",
                    ConfigUnits.formatDuration(selected.elapsed().orElseThrow())), dx, dy, 0xFFCCCCCC);
                dy += 14;
            }
            String note = selected.trigger().map(t -> t.reason()).orElse("");
            if (!note.isBlank()) {
                drawText(g, trimToWidth(Component.translatable("gui.backup.detail.note", note).getString(), detailWidth),
                    dx, dy, 0xFFCCCCCC);
            }
        }

        // 待回滚和操作结果可以同时显示，避免待回滚横幅盖住错误。
        int statusY = listBottom + 6;
        var activeTask = activeTaskSummary();
        if (activeTask != null) {
            drawText(g, activeTask, listLeft, statusY, 0xFF99CCFF);
            statusY += 12;
        } else if (pendingRollback.isPresent()) {
            String target = pendingRollback.orElseThrow().snapshot()
                .map(s -> shortId(s.snapshotId())).orElse("recovery");
            drawText(g, Component.translatable("gui.backup.pending_rollback", target), listLeft, statusY, 0xFFFFCC66);
            statusY += 12;
        }
        if (!statusMessage.getString().isEmpty()) {
            drawText(g, statusMessage, listLeft, statusY, statusColor);
        }
    }

    private String activeTaskSummary() {
        for (var timed : bridge.recentTasks()) {
            var state = timed.state();
            if (state.phase() != TaskState.Phase.TERMINAL) {
                String bytes = formatBytes(state.processedBytes());
                String total = state.totalBytes().isPresent() && state.totalBytes().getAsLong() > 0
                    ? " / " + formatBytes(state.totalBytes().getAsLong()) : "";
                return state.operation().name() + " · " + state.phase().name() + " · " + bytes + total;
            }
        }
        return null;
    }

    private String trimToWidth(String text, int maxWidth) {
        if (maxWidth <= font.width("...")) return "";
        if (font.width(text) <= maxWidth) return text;
        return font.plainSubstrByWidth(text, maxWidth - font.width("...")) + "...";
    }

    private static String shortId(String id) {
        return id != null && id.length() > 8 ? id.substring(0, 8) : String.valueOf(id);
    }

    private static String formatBytes(long bytes) {
        return ConfigUnits.formatBytes(Math.max(0L, bytes), ConfigUnits.SizeUnit.BINARY, 2);
    }

//? if mc < 1.20.2
//?~     private void renderBeforeWidgets(Object graphics) {
//?~         renderBackground((GuiGraphics) graphics);
//?~     }
//? else
    private void renderBeforeWidgets(Object graphics) {}
//? end
}
