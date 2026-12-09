// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import net.minecraft.commands.CommandSourceStack;
//? if mc >= 1.21.11
import net.minecraft.commands.Commands;
//? end

public final class GameCommandAccess {
//? if mc >= 26.4
    private static final net.minecraft.server.permissions.Permission.Atom MANAGE_BACKUPS =
        net.minecraft.server.permissions.Permission.Atom.create(net.minecraft.resources.Identifier.fromNamespaceAndPath("barusikozako", "manage_backups"));
    static final net.minecraft.server.permissions.PermissionProviderCheck<CommandSourceStack> MANAGE_BACKUPS_CHECK =
        Commands.hasPermission(new net.minecraft.server.permissions.PermissionCheck.Require(MANAGE_BACKUPS));
//? end
    private GameCommandAccess() {}

    static boolean isAdministrator(CommandSourceStack source) {
//? if mc < 1.21.11
//?~         return source.hasPermission(3);
//? elif mc >= 26.4
        return Commands.hasPermission(net.minecraft.commands.CommandPermissionLevels.LEVEL_ADMINS).test(source);
//? else
//?~         return Commands.hasPermission(Commands.LEVEL_ADMINS).test(source);
//? end
    }

    static boolean canManageBackups(CommandSourceStack source) {
        return canManageBackups(source.getServer(), source.getPlayer(), () -> isAdministrator(source));
    }

//? if mc >= 26.4
    public static net.minecraft.server.permissions.PermissionSet backupPermissions(
            net.minecraft.server.MinecraftServer server, net.minecraft.server.level.ServerPlayer player,
            net.minecraft.server.permissions.PermissionSet permissions) {
        boolean allowed = canManageBackups(server, player,
            () -> net.minecraft.commands.CommandPermissionLevels.LEVEL_ADMINS.check(permissions));
        // ALL_PERMISSIONS also grants arbitrary atoms. Override this atom in both directions.
        if (permissions.hasPermission(MANAGE_BACKUPS) == allowed) return permissions;
        return permission -> MANAGE_BACKUPS.equals(permission) ? allowed : permissions.hasPermission(permission);
    }

    public static boolean isBackupCommandRequirement(java.util.function.Predicate<?> requirement) {
        return requirement == MANAGE_BACKUPS_CHECK;
    }
//? end

    private static boolean canManageBackups(net.minecraft.server.MinecraftServer server,
                                            net.minecraft.server.level.ServerPlayer player,
                                            java.util.function.BooleanSupplier administrator) {
        if (server == null || server.isDedicatedServer()) {
            return administrator.getAsBoolean();
        }

        if (isSingleplayerOwner(server, player)) return true;
//? if mc >= 26.4
        if (player == null || !server.isPublished()) return false;
        // LAN's guest command setting can mask the player's explicit operator level.
        var operator = server.getPlayerList().getOps().get(player.nameAndId());
        return operator != null && net.minecraft.commands.CommandPermissionLevels.LEVEL_ADMINS.check(operator.permissions());
//? else
//?~         return false;
//? end
    }

    static boolean isSingleplayerOwner(net.minecraft.server.MinecraftServer server,
                                       net.minecraft.server.level.ServerPlayer player) {
        if (server == null || player == null || server.isDedicatedServer()) return false;
        return server.isSingleplayerOwner(
                //? if mc < 1.21.9
//?~                 player.getGameProfile()
                //? else
                player.nameAndId()
                //? end
        );
    }

    static boolean canManageBackupsConfigs(CommandSourceStack source) {
        return canManageBackups(source);
    }
}
