package me.sorihiko.dango.server.fabric;

import java.util.UUID;

/** Optional permission lookup backed by LuckPerms. */
@FunctionalInterface
interface PermissionSource {
    /** Returns TRUE/FALSE, or null when the node is not defined for this player. */
    Boolean check(UUID player, String node);
}
