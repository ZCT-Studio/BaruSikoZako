// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.mixin;

import io.github.zct_studio.barusikozako.RollbackRestartController;
import java.net.SocketAddress;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//? if mc < 1.21.9
//?~ import com.mojang.authlib.GameProfile;
//? else
import net.minecraft.server.players.NameAndId;
//? end

/** 倒计时期间（开启立即踢出其他玩家时）阻止新玩家重新连接。 */
@Mixin(PlayerList.class)
abstract class RollbackLoginGuard {
//? if mc < 1.21.9
//?~     @Inject(method = "canPlayerLogin", at = @At("HEAD"), cancellable = true)
//?~     private void barusikozako$blockLoginDuringRollback(SocketAddress address, GameProfile profile,
//?~             CallbackInfoReturnable<Component> callback) {
//?~         UUID id = profile != null ? profile.getId() : null;
//?~         var denial = RollbackRestartController.loginDenial(id);
//?~         if (denial != null) callback.setReturnValue(denial);
//?~     }
//? else
    @Inject(method = "canPlayerLogin", at = @At("HEAD"), cancellable = true)
    private void barusikozako$blockLoginDuringRollback(SocketAddress address, NameAndId nameAndId,
            CallbackInfoReturnable<Component> callback) {
        UUID id = nameAndId != null ? nameAndId.id() : null;
        var denial = RollbackRestartController.loginDenial(id);
        if (denial != null) callback.setReturnValue(denial);
    }
//? end
}
