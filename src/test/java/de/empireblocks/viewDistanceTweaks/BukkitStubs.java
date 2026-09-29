package de.empireblocks.viewDistanceTweaks;

import org.bukkit.World;

import java.lang.reflect.Proxy;
import java.util.Collections;

/** Minimal stand-ins for the Bukkit objects the distance calculation touches. */
public final class BukkitStubs {

    private BukkitStubs() {}

    /** A World that answers the four methods the distance calculation actually calls. */
    public static World world(String name, int simulationDistance, int viewDistance, int playerCount) {
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName"               -> name;
                    case "getSimulationDistance" -> simulationDistance;
                    case "getViewDistance"       -> viewDistance;
                    // The engine only ever calls .size() on this, so the contents can be null.
                    case "getPlayers"            -> Collections.nCopies(playerCount, null);
                    case "hashCode"              -> name.hashCode();
                    case "equals"                -> proxy == args[0];
                    case "toString"              -> "World[" + name + "]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for World." + method.getName());
                });
    }
}
