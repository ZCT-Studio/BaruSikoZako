// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.mixin;

import io.github.zct_studio.barusikozako.client.BackupKeyBinding;
import java.util.Arrays;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Options.class)
abstract class BackupKeyOptionsMixin {
    @Accessor("keyMappings")
    protected abstract KeyMapping[] barusikozako$getKeyMappings();

    @Mutable
    @Accessor("keyMappings")
    protected abstract void barusikozako$setKeyMappings(KeyMapping[] mappings);

    // Options loads saved bindings at the end of construction and can reload them later.
    @Inject(method = "load", at = @At("HEAD"))
    private void barusikozako$registerBackupBinding(CallbackInfo callback) {
        var mapping = BackupKeyBinding.OPEN;
        var mappings = barusikozako$getKeyMappings();
        if (Arrays.asList(mappings).contains(mapping)) return;
        var updated = Arrays.copyOf(mappings, mappings.length + 1);
        updated[mappings.length] = mapping;
        barusikozako$setKeyMappings(updated);
    }
}
