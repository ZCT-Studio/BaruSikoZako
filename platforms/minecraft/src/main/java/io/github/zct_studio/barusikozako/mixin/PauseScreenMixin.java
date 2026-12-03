// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.mixin;

import io.github.zct_studio.barusikozako.SingleplayerBackupBridge;
import io.github.zct_studio.barusikozako.client.BackupManagerScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.At;
//? if mc >= 26.2
import io.github.zct_studio.barusikozako.client.BackupIcon;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.layouts.LinearLayout;
import org.spongepowered.asm.mixin.injection.ModifyArg;
//? else
//?~ import org.spongepowered.asm.mixin.Shadow;
//? end

/** 单人游戏暂停菜单备份管理入口。 */
@Mixin(PauseScreen.class)
abstract class PauseScreenMixin extends Screen {
    protected PauseScreenMixin(Component title) {
        super(title);
    }

    private void barusikozako$openBackup(Button ignored) {
        SingleplayerBackupBridge.active()
            .ifPresent(active -> BackupManagerScreen.openScreen(minecraft, new BackupManagerScreen(this, active)));
    }

    @Unique private AbstractWidget barusikozako$backupButton;

    @Inject(method = "tick", at = @At("TAIL"))
    private void barusikozako$updateBackupButton(CallbackInfo callback) {
        if (barusikozako$backupButton == null) return;
        boolean available = SingleplayerBackupBridge.active().isPresent();
        if (available == barusikozako$backupButton.active) return;
        barusikozako$backupButton.active = available;
        barusikozako$backupButton.setTooltip(barusikozako$backupTooltip(available));
    }

    @Unique
    private static Tooltip barusikozako$backupTooltip(boolean available) {
        return Tooltip.create(Component.translatable(available ? "gui.backup.title" : "gui.backup.unavailable"));
    }

    @Unique
    private void barusikozako$configureBackupButton(AbstractWidget button) {
        barusikozako$backupButton = button;
        button.active = SingleplayerBackupBridge.active().isPresent();
        button.setTooltip(barusikozako$backupTooltip(button.active));
    }

//? if mc >= 26.2
    @ModifyArg(method = "createPauseMenu", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/gui/layouts/GridLayout$RowHelper;addChild(Lnet/minecraft/client/gui/layouts/LayoutElement;ILnet/minecraft/client/gui/layouts/LayoutSettings;)Lnet/minecraft/client/gui/layouts/LayoutElement;",
        ordinal = 1), index = 0)
    private LayoutElement barusikozako$appendBackupIcon(LayoutElement element) {
        if (element instanceof LinearLayout icons && minecraft != null && minecraft.hasSingleplayerServer()) {
            var button = BackupIcon.create(Component.translatable("gui.backup.title"), this::barusikozako$openBackup);
            barusikozako$configureBackupButton(button);
            icons.addChild(button);
        }
        return element;
    }
//? else
//?~     @Shadow(aliases = "f_252482_") private Button disconnectButton;
//?~
//?~     @Inject(method = "init", at = @At("TAIL"))
//?~     private void barusikozako$addBackupButton(CallbackInfo callback) {
//?~         if (disconnectButton == null || minecraft == null || !minecraft.hasSingleplayerServer()) return;
//?~         int y = disconnectButton.getY();
//?~         disconnectButton.setY(y + 24);
//?~         var button = Button.builder(Component.translatable("gui.backup.title"), this::barusikozako$openBackup)
//?~             .bounds(disconnectButton.getX(), y, disconnectButton.getWidth(), 20)
//?~             .build();
//?~         barusikozako$configureBackupButton(button);
//?~         addRenderableWidget(button);
//?~     }
//? end
}
