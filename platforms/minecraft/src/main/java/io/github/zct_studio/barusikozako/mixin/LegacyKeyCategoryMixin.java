// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.mixin;

import net.minecraft.client.KeyMapping;
import org.spongepowered.asm.mixin.Mixin;
//? if mc < 1.21.9
//?~ import com.mojang.blaze3d.platform.InputConstants;
//?~ import io.github.zct_studio.barusikozako.client.BackupKeyBinding;
//?~ import java.util.Collections;
//?~ import java.util.Map;
//?~ import org.spongepowered.asm.mixin.Final;
//?~ import org.spongepowered.asm.mixin.Shadow;
//?~ import org.spongepowered.asm.mixin.injection.At;
//?~ import org.spongepowered.asm.mixin.injection.Inject;
//?~ import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//? end

@Mixin(KeyMapping.class)
abstract class LegacyKeyCategoryMixin {
//? if mc < 1.21.9
//?~     @Shadow(aliases = "f_90812_") @Final private static Map<String, Integer> CATEGORY_SORT_ORDER;
//?~
//?~     @Inject(method = "<init>(Ljava/lang/String;Lcom/mojang/blaze3d/platform/InputConstants$Type;ILjava/lang/String;)V",
//?~         at = @At("RETURN"))
//?~     private void barusikozako$registerCategory(String name, InputConstants.Type type, int key, String category,
//?~                                              CallbackInfo callback) {
//?~         if (BackupKeyBinding.CATEGORY.equals(category)) {
//?~             CATEGORY_SORT_ORDER.computeIfAbsent(category, ignored -> Collections.max(CATEGORY_SORT_ORDER.values()) + 1);
//?~         }
//?~     }
//? end
}
