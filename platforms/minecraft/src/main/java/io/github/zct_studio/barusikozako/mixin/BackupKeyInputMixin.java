// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.mixin;

import io.github.zct_studio.barusikozako.SingleplayerBackupBridge;
import io.github.zct_studio.barusikozako.client.BackupKeyBinding;
import io.github.zct_studio.barusikozako.client.BackupManagerScreen;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class BackupKeyInputMixin {
    @Inject(method = "tick", at = @At("TAIL"))
    private void barusikozako$openBackupsFromKey(CallbackInfo callback) {
        if (!BackupKeyBinding.OPEN.consumeClick()) return;
        while (BackupKeyBinding.OPEN.consumeClick()) {
            // A burst of input should open one screen.
        }
        var minecraft = (Minecraft) (Object) this;
        if (minecraft.player == null || !minecraft.hasSingleplayerServer()
            || BackupManagerScreen.currentScreen(minecraft) != null) return;
        SingleplayerBackupBridge.active().ifPresent(bridge ->
            BackupManagerScreen.openScreen(minecraft, new BackupManagerScreen(null, bridge)));
    }
}
