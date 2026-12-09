// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.mixin;

import io.github.zct_studio.barusikozako.client.BackupIcon;
import io.github.zct_studio.barusikozako.client.BackupManagerScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelSummary;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//? if mc >= 1.21.9
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.screens.Screen;
//? else
//?~ import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
//? end
//? if mc >= 26
import net.minecraft.client.gui.GuiGraphicsExtractor;
//? else
//?~ import net.minecraft.client.gui.GuiGraphics;
//? end

@Mixin(WorldSelectionList.WorldListEntry.class)
abstract class WorldBackupEntryMixin {
    @Shadow(aliases = "f_101695_") private LevelSummary summary;
//? if mc >= 1.21.9
    @Shadow private Screen screen;
//? else
//?~     @Shadow(aliases = "f_101694_") private SelectWorldScreen screen;
//? end

    @Unique private Button barusikozako$button;

    @Unique
    private Button barusikozako$positionButton(int right, int centerY) {
        if (barusikozako$button == null) {
            var title = Component.translatable("gui.backup.manage");
            barusikozako$button = BackupIcon.create(title, ignored ->
                BackupManagerScreen.openOffline(Minecraft.getInstance(), screen, summary.getLevelId(), summary.getLevelName()));
            barusikozako$button.setTooltip(Tooltip.create(title));
        }
        barusikozako$button.setPosition(right - 20, centerY - 10);
        return barusikozako$button;
    }

//? if mc >= 26.4
    @Inject(method = "extractContent", at = @At("TAIL"))
    private void barusikozako$renderButton(GuiGraphicsExtractor graphics, boolean hovered, CallbackInfo callback) {
        var row = (WorldSelectionList.WorldListEntry) (Object) this;
        barusikozako$positionButton(row.getContentRight(), row.getContentYMiddle()).extractRenderState(graphics);
    }
//? elif mc >= 26
//?~     @Inject(method = "extractContent", at = @At("TAIL"))
//?~     private void barusikozako$renderButton(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
//?~                                           boolean hovered, float partialTick, CallbackInfo callback) {
//?~         var row = (WorldSelectionList.WorldListEntry) (Object) this;
//?~         var button = barusikozako$positionButton(row.getContentRight(), row.getContentYMiddle());
//?~         button.extractRenderState(graphics, mouseX, mouseY, partialTick);
//?~     }
//? elif mc >= 1.21.9
//?~     @Inject(method = "renderContent", at = @At("TAIL"))
//?~     private void barusikozako$renderButton(GuiGraphics graphics, int mouseX, int mouseY,
//?~                                           boolean hovered, float partialTick, CallbackInfo callback) {
//?~         var row = (WorldSelectionList.WorldListEntry) (Object) this;
//?~         var button = barusikozako$positionButton(row.getContentRight(), row.getContentYMiddle());
//?~         button.render(graphics, mouseX, mouseY, partialTick);
//?~     }
//? else
//?~     @Inject(method = "render", at = @At("TAIL"))
//?~     private void barusikozako$renderButton(GuiGraphics graphics, int index, int y, int x, int width, int height,
//?~                                           int mouseX, int mouseY, boolean hovered, float partialTick, CallbackInfo callback) {
//?~         var button = barusikozako$positionButton(x + width, y + height / 2);
//?~         button.render(graphics, mouseX, mouseY, partialTick);
//? if mc < 1.21
//?~         BackupIcon.render(graphics, button);
//? end
//?~     }
//? end

//? if mc >= 1.21.9
    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void barusikozako$clickBackup(MouseButtonEvent event, boolean doubleClick, CallbackInfoReturnable<Boolean> result) {
        if (barusikozako$button != null && barusikozako$button.mouseClicked(event, doubleClick)) result.setReturnValue(true);
    }
//? else
//?~     @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
//?~     private void barusikozako$clickBackup(double x, double y, int button, CallbackInfoReturnable<Boolean> result) {
//?~         if (barusikozako$button != null && barusikozako$button.mouseClicked(x, y, button)) result.setReturnValue(true);
//?~     }
//? end
}
