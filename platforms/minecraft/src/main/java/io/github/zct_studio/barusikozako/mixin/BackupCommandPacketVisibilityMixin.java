// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

//? if mc >= 26.4
package io.github.zct_studio.barusikozako.mixin;

import com.mojang.brigadier.tree.CommandNode;
import io.github.zct_studio.barusikozako.GameCommandAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "net.minecraft.commands.SuggestionBox$1")
abstract class BackupCommandPacketVisibilityMixin {
    @Inject(method = "isRestricted", at = @At("HEAD"), cancellable = true)
    private void barusikozako$visibleAfterServerFiltering(CommandNode<?> node, CallbackInfoReturnable<Boolean> callback) {
        // The server filters by player first. Avoid hiding these surviving nodes behind the client's cheats check.
        if (GameCommandAccess.isBackupCommandRequirement(node.getRequirement())) callback.setReturnValue(false);
    }
}
//? end
