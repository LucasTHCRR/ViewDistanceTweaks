package dev.paperstream.viewdistancetweaks.config;

// per-world config, parsed from world-settings in config.yml
public final class WorldSettings {
    public boolean excludeSimulation       = false;
    public int     minSimDistance          = 4;
    public int     maxSimDistance          = 12;
    public boolean excludeView             = false;
    public int     minViewDistance         = 6;
    public int     maxViewDistance         = 16;
    public double  chunkWeight             = 1.0;
    public boolean neverReduceBelowPlayers = false;
    public boolean priorityWorld           = false;

    /** -1 = inherit the global ticks-per-check; otherwise this world's own check interval. */
    public int     ticksPerCheck           = -1;

    /** This world's effective check interval: its own override, or the global default. */
    public int effectiveTicksPerCheck(VdtConfig config) {
        return ticksPerCheck > 0 ? ticksPerCheck : config.ticksPerCheck;
    }
}
