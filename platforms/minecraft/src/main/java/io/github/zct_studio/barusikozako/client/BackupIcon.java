// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.client;

import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
//? if mc >= 1.21
import net.minecraft.client.gui.components.SpriteIconButton;
//? end
//? if mc >= 1.21.11
import net.minecraft.resources.Identifier;
//? else
//?~ import net.minecraft.resources.ResourceLocation;
//? end
//? if mc < 1.21
//?~ import net.minecraft.client.gui.GuiGraphics;
//? end

public final class BackupIcon {
    private BackupIcon() {}

    public static Button create(Component title, Button.OnPress press) {
//? if mc >= 1.21.11
        return SpriteIconButton.builder(title, press, true).width(20)
            .sprite(Identifier.fromNamespaceAndPath("barusikozako", "icon/archive_box"), 14, 14).build();
//? elif mc >= 1.21
//?~         return SpriteIconButton.builder(title, press, true).width(20)
//?~             .sprite(ResourceLocation.fromNamespaceAndPath("barusikozako", "icon/archive_box"), 14, 14).build();
//? else
//?~         return Button.builder(Component.empty(), press).size(20, 20)
//?~             .createNarration(ignored -> title.copy()).build();
//? end
    }

//? if mc < 1.21
//?~     private static final ResourceLocation TEXTURE = new ResourceLocation(
//?~         "barusikozako", "textures/gui/sprites/icon/archive_box.png");
//?~
//?~     public static void render(GuiGraphics graphics, Button button) {
//?~         graphics.blit(TEXTURE, button.getX() + 3, button.getY() + 3, 0.0F, 0.0F, 14, 14, 14, 14);
//?~     }
//? end
}
