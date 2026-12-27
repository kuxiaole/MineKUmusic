package me.sorihiko.dango.server.fabric;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.user.User;
import net.luckperms.api.util.Tristate;

import java.util.UUID;

/** Loaded only when the LuckPerms mod is present on the server. */
final class LuckPermsHook {
    private LuckPermsHook() {}

    static PermissionSource create() {
        LuckPerms luckPerms = LuckPermsProvider.get();
        return (player, node) -> check(luckPerms, player, node);
    }

    private static Boolean check(LuckPerms luckPerms, UUID player, String node) {
        User user = luckPerms.getUserManager().getUser(player);
        if (user == null) return null;
        Tristate result = user.getCachedData().getPermissionData(user.getQueryOptions()).checkPermission(node);
        return switch (result) {
            case TRUE -> Boolean.TRUE;
            case FALSE -> Boolean.FALSE;
            case UNDEFINED -> null;
        };
    }
}
