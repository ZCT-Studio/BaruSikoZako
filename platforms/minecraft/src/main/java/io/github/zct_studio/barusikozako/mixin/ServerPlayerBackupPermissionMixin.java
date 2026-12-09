// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

//? if mc >= 26.4
package io.github.zct_studio.barusikozako.mixin;

import io.github.zct_studio.barusikozako.GameCommandAccess;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
abstract class ServerPlayerBackupPermissionMixin {
    @Inject(method = "permissions", at = @At("RETURN"), cancellable = true)
    private void barusikozako$backupPermissions(CallbackInfoReturnable<PermissionSet> callback) {
        var player = (ServerPlayer) (Object) this;
        var original = callback.getReturnValue();
        var permissions = GameCommandAccess.backupPermissions(player.level().getServer(), player, original);
        if (permissions != original) callback.setReturnValue(permissions);
    }
}
//? end
