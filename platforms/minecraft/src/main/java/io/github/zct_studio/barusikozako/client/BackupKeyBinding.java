// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
//? if mc >= 1.21.11
import net.minecraft.resources.Identifier;
//? elif mc >= 1.21.9
//?~ import net.minecraft.resources.ResourceLocation;
//? end

public final class BackupKeyBinding {
    private BackupKeyBinding() {}

//? if mc >= 1.21.11
    private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(
        Identifier.fromNamespaceAndPath("barusikozako", "bindings"));
//? elif mc >= 1.21.9
//?~     private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(
//?~         ResourceLocation.fromNamespaceAndPath("barusikozako", "bindings"));
//? else
//?~     public static final String CATEGORY = "key.categories.barusikozako";
//? end

    public static final KeyMapping OPEN = new KeyMapping("key.barusikozako.open_backups",
        InputConstants.KEY_SEMICOLON, CATEGORY);
}
