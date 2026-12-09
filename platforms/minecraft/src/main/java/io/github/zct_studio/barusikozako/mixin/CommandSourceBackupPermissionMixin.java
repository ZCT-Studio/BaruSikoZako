// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

//? if mc >= 26.4
package io.github.zct_studio.barusikozako.mixin;

import io.github.zct_studio.barusikozako.GameCommandAccess;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(CommandSourceStack.class)
abstract class CommandSourceBackupPermissionMixin {
    @Shadow @Final private MinecraftServer server;
    @Shadow @Final private Entity entity;

    @Inject(method = "permissions", at = @At("RETURN"), cancellable = true)
    private void barusikozako$backupPermissions(CallbackInfoReturnable<PermissionSet> callback) {
        if (server == null) return;
        var original = callback.getReturnValue();
        var permissions = GameCommandAccess.backupPermissions(
            server, entity instanceof ServerPlayer player ? player : null, original);
        if (permissions != original) callback.setReturnValue(permissions);
    }
}
//? end
