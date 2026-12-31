package dev.unifiedrenderer.shader.runtime;

/** Parts of the End that Iris and the mod of Euphoria Patches name apart from their creature. */
public enum EndRoute {
    CRYSTAL("minecraft:end_crystal", "UpdateEndCrystalMap"),
    BEAM("minecraft:end_crystal_beam", "UpdateBeamMap"),
    DRAGON("minecraft:ender_dragon", "UpdateDragonPos"),
    DEATH_RAYS("minecraft:dragon_death_rays", "SetEndDragonDeath");

    private final String key, writer;
    EndRoute(String key, String writer) { this.key = key; this.writer = writer; }
    public String key() { return key; }
}
