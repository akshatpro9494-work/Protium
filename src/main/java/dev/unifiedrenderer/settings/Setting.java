package dev.unifiedrenderer.settings;

import java.util.List;

/**
 * Everything of the mod that a player can change, with its place in the settings file and on the settings screen. Those with a
 * launch argument are read once when the game starts, which keeps the checks out of the frame; the argument wins over the
 * file, so a test never depends on what somebody chose. The others count at once.
 */
public enum Setting {
    SHADERS(Page.SHADERS, "Shader pack", "shaders", "true", null, Kind.SWITCH, "Shaders", "light effects", "Draws the world with the chosen shader pack. Without one the world has Minecraft's own look, drawn faster."),
    SHADER_PACK(Page.SHADERS, "Shader pack", "shaderPack", "", null, Kind.TEXT, "Shader pack", "complementary euphoria unbound reimagined", "Complementary Unbound or Reimagined r5.9.3, with or without Euphoria Patches, from the folder shaderpacks."),
    RENDERER(Page.RENDERER, "Renderer", "renderer", "true", null, Kind.SWITCH, "Protium", "mod enable", "Lets this mod draw the world. When off, Minecraft draws everything itself."),
    RAY_TRACING(Page.RENDERER, "Shaders", "rayTracedReflections", "true", "unifiedrenderer.tracedReflections", Kind.SWITCH, "RT core reflections", "rtx ray tracing mirror water", "The ray tracing cores of the graphics card find what a reflection shows. The same picture, but faster."),
    WARM_UP(Page.RENDERER, "Shaders", "smoothStart", "true", "unifiedrenderer.warmUp", Kind.SWITCH, "Smooth shader start", "stutter clock warm up", "Brings the graphics card up to speed for a few seconds before the shaders start. When off, they start sooner but stutter at first."),
    LOADING_SCREEN(Page.RENDERER, "Shaders", "shaderLoadingScreen", "true", Kind.SWITCH, "Shader loading screen", "mojang logo bar progress compile", "Shows Minecraft's loading picture until the shaders are ready. When off, the world is drawn without them meanwhile."),
    MESH_SHADERS(Page.RENDERER, "Shaders", "meshShaders", "false", "unifiedrenderer.meshShaders", Kind.SWITCH, "Pack mesh shaders", "", "Another way to draw terrain with a shader pack. Slower on the cards tested so far."),
    HIDDEN_ENTITIES(Page.RENDERER, "Drawing less", "entityCulling", "true", "unifiedrenderer.hiddenEntities", Kind.SWITCH, "Skip hidden creatures", "entity culling mobs", "Creatures and chests that terrain hides completely are not drawn."),
    OCCLUSION(Page.RENDERER, "Drawing less", "terrainCulling", "true", "unifiedrenderer.occlusionCulling", Kind.SWITCH, "Skip hidden terrain", "culling chunks", "Terrain behind other terrain is not drawn."),
    MODEL_BOXES(Page.RENDERER, "Drawing less", "sharedModels", "true", "unifiedrenderer.modelBoxes", Kind.SWITCH, "Group equal models", "mobs chests instancing", "Creatures and chests of the same kind share a draw, which helps in farms and storage rooms."),
    PLAIN_TERRAIN(Page.RENDERER, "Without shaders", "fastPlainTerrain", "true", "unifiedrenderer.plainTerrain", Kind.SWITCH, "Fast plain terrain", "chunks fps", "Draws Minecraft's own look from smaller terrain data when no shader pack is used."),
    PLAIN_MESH_SHADERS(Page.RENDERER, "Without shaders", "plainMeshShaders", "true", "unifiedrenderer.plainMeshShaders", Kind.SWITCH, "Plain mesh shaders", "nvidium", "Used for large distances without a shader pack."),
    OFFLOAD(Page.RENDERER, "Memory", "terrainToMemory", "true", "unifiedrenderer.offload", Kind.SWITCH, "Terrain to RAM", "vram offloading video memory", "When the graphics card is full, terrain that is not needed soon moves to the computer's memory. When off, the shaders stop instead."),
    OFFLOAD_STORAGE(Page.RENDERER, "Memory", "terrainToStorage", "true", "unifiedrenderer.offloadStorage", Kind.SWITCH, "Terrain to the SSD", "ssd disk offloading", "When the computer's memory is full too, terrain moves to a file."),
    DISTANT(Page.RENDERER, "Distant terrain", "distantTerrain", "Simpler far away", Kind.choice("Full detail", "Simpler far away"), "Distant terrain", "distant horizons lod render distance chunks 96 far", "Simpler shows distant land with fewer and wider blocks, which takes a small part of the memory and time. Full detail draws every block. The render distance goes up to 96 chunks; above 32, and for this choice, the world has to be on this computer."),
    DISTANT_FROM(Page.RENDERER, "Distant terrain", "distantTerrainFrom", "32", Kind.number(8, 64, 2, " chunks"), "Simpler from", "distant horizons lod start distance", "The distance at which simpler terrain starts. With a shader pack the nearest 12 chunks always have full detail."),
    RENDER_DISTANCE(Page.RENDERER, "Distant terrain", "renderDistance", "12", Kind.number(2, 96, 1, " chunks"), "Render distance", "", ""),
    SIMULATION_DISTANCE(Page.RENDERER, "Distant terrain", "simulationDistance", "12", Kind.number(2, 64, 1, " chunks"), "Simulation distance", "", ""),
    HEAP_TARGET(Page.RENDERER, "Memory", "lowJavaMemory", "true", "unifiedrenderer.heapTarget", Kind.SWITCH, "Small Java memory", "ram garbage collector", "Cleans up Java's memory earlier, so the computer does not run out of it."),
    SERVER(Page.RENDERER, "Game", "fasterServer", "true", "unifiedrenderer.server", Kind.SWITCH, "Faster game server", "lithium tps mobs redstone", "Creatures, redstone, fluids and hoppers take less time in worlds on this computer. The world stays the same. Off by itself with Lithium."),
    COLOR_SPACE(Page.RENDERER, "Game", "colorSpace", "SRGB", "unifiedrenderer.colorSpace", Kind.choice("SRGB", "DCI_P3", "DISPLAY_P3", "REC2020", "ADOBE_RGB"), "Color space", "monitor hdr gamut", "What the monitor shows. SRGB is right for most."),
    CONNECTED_TEXTURES(Page.WORLD, "Blocks", "connectedTextures", "true", Kind.SWITCH, "Connected textures", "ctm continuity optifine seamless overlay random repeat", "What resource packs in the OptiFine format change by the blocks around: connected, repeating and random textures. Loads the resources again."),
    CONNECTED_GLASS(Page.WORLD, "Blocks", "connectedGlass", "true", Kind.SWITCH, "Connected glass and bookshelves", "ctm continuity clear pane window seamless", "Without the frames in between, also when no resource pack does it. Needs connected textures and loads the resources again."),
    GLOWING_TEXTURES(Page.WORLD, "Blocks", "glowingTextures", "true", Kind.SWITCH, "Glowing textures", "emissive ore shine continuity optifine", "Parts of blocks and items that shine in the dark, from resource packs that have them. Loads the resources again."),
    WEATHER(Page.WORLD, "Sky and weather", "showWeather", "true", Kind.SWITCH, "Rain and snow", "weather storm", "Falling rain and snow. The sky still gets dark, and the sound stays."),
    SKY(Page.WORLD, "Sky and weather", "showSky", "true", Kind.SWITCH, "Sky", "background", "The colored sky and the sky of the End. Without it everything behind the world has the color of the fog."),
    SUN(Page.WORLD, "Sky and weather", "showSun", "true", Kind.SWITCH, "Sun", "", "The sun and the red sky when it rises and sets."),
    MOON(Page.WORLD, "Sky and weather", "showMoon", "true", Kind.SWITCH, "Moon", "night", ""),
    STARS(Page.WORLD, "Sky and weather", "showStars", "true", Kind.SWITCH, "Stars", "night", ""),
    DISTANCE_FOG(Page.WORLD, "Fog", "distanceFog", "true", Kind.SWITCH, "Fog at the render distance", "horizon haze edge", "Hides where the loaded world ends."),
    WORLD_FOG(Page.WORLD, "Fog", "worldFog", "true", Kind.SWITCH, "Fog of the world", "nether rain haze", "The fog of the Nether, of rain and of some places. Fog under water, in lava and from effects stays."),
    HIDDEN_PARTICLES(Page.WORLD, "Particles", "hiddenParticles", "", Kind.TEXT, "Hidden particles", "", "The kinds of particles that are not shown."),
    STILL_TEXTURES(Page.WORLD, "Moving textures", "stillTextures", "", Kind.TEXT, "Still textures", "", "The textures that do not move."),
    CLEAR_SIGHT(Page.PLAY, "Light", "clearSight", "false", Kind.SWITCH, "Clear Sight", "fullbright gamma night vision cave light", "Everything is lit fully, also in caves and at night. Turns the shaders off, and turning shaders on turns this off. A key does the same. Some servers do not allow it."),
    ZOOM(Page.PLAY, "Zoom", "zoom", "true", Kind.SWITCH, "Zoom", "magnify optifine zoomify spyglass key v", "Hold a key to look closer, and turn the mouse wheel for more or less. Also makes the spyglass stronger. The key, V at first, can be changed in the game's controls. Some servers do not allow it."),
    ZOOM_FACTOR(Page.PLAY, "Zoom", "zoomFactor", "3", Kind.number(1.5, 5, .5, "x"), "Zoom strength", "magnify factor", "Where a zoom starts. The mouse wheel goes up to 5x."),
    ZOOM_MODE(Page.PLAY, "Zoom", "zoomMode", "Efficient", Kind.choice("Simple", "Efficient", "Full"), "Zoom shows", "magnify distant horizons chunks far", "Simple only magnifies. The others also bring in land beyond the render distance in the middle of the view: Efficient as simpler terrain, Full with every block. In worlds on this computer."),
    COMBAT(Page.PLAY, "Combat display", "combatDisplay", "false", Kind.SWITCH, "Combat display", "armor durability health hud pvp", "Your gear with its durability, and what is about to happen on the health and hunger bars. Some servers do not allow it."),
    COMBAT_STYLE(Page.PLAY, "Combat display", "combatStyle", "Slots beside the hotbar", Kind.choice("List", "Slots beside the hotbar"), "Armor style", "pvp armor hud hotbar", "Icons with a value at the edge of the screen, or slots like those of the hotbar."),
    COMBAT_PLACE(Page.PLAY, "Combat display", "combatPlace", "Bottom right", Kind.PLACE, "Armor list position", "corner side", ""),
    COMBAT_SCALE(Page.PLAY, "Combat display", "combatScale", "100", Kind.number(50, 200, 10, " %"), "Armor list size", "scale", ""),
    COMBAT_VALUE(Page.PLAY, "Combat display", "combatValue", "Left", Kind.choice("Left", "Left of all", "Percent", "Bar"), "Durability as", "number percent", "How the list and the slots show what is left of each piece."),
    COMBAT_ARMOR(Page.PLAY, "Combat display", "combatArmor", "true", Kind.SWITCH, "Armor", "helmet chestplate leggings boots durability", ""),
    COMBAT_HANDS(Page.PLAY, "Combat display", "combatHands", "true", Kind.SWITCH, "Items in the hands", "sword tool shield bow durability", "In the list."),
    COMBAT_SATURATION(Page.PLAY, "Combat display", "combatSaturation", "true", Kind.SWITCH, "Saturation on the hunger bar", "hunger food appleskin", "A golden line around the hunger. While there is some, the hunger does not go down. What held food adds pulses."),
    COMBAT_HEALING(Page.PLAY, "Combat display", "combatHealing", "true", Kind.SWITCH, "Expected healing on the hearts", "health hearts food regeneration golden apple potion", "Hearts that the held food or potion gives pulse; those that hunger and effects still give are faint. Extra golden hearts stand beside the bar."),
    COMBAT_HARM(Page.PLAY, "Combat display", "combatHarm", "true", Kind.SWITCH, "Expected harm on the hearts", "damage poison wither harming arrow", "Hearts that active poison and wither still take look empty; those that the held potion or arrow takes pulse. Without protection."),
    COMBAT_NUMBERS(Page.PLAY, "Combat display", "combatNumbers", "false", Kind.SWITCH, "Numbers beside the hearts", "health exact amount", "The same healing and harm as numbers, in hearts."),
    MINIMAP(Page.PLAY, "Minimap", "minimap", "false", Kind.SWITCH, "Minimap", "map radar", "A map of the ground around you. Some servers do not allow it."),
    MINIMAP_PLACE(Page.PLAY, "Minimap", "minimapPlace", "Bottom left", Kind.PLACE, "Minimap position", "map corner side", ""),
    MINIMAP_SCALE(Page.PLAY, "Minimap", "minimapScale", "100", Kind.number(50, 300, 10, " %"), "Minimap size", "map scale", ""),
    MINIMAP_REACH(Page.PLAY, "Minimap", "minimapReach", "96", Kind.number(24, 320, 8, " blocks"), "Minimap reach", "map zoom distance radius", "How far the map shows from the middle to its edge."),
    MINIMAP_SHAPE(Page.PLAY, "Minimap", "minimapShape", "Square", Kind.choice("Square", "Rounded", "Round"), "Minimap shape", "map circle", ""),
    MINIMAP_TURNS(Page.PLAY, "Minimap", "minimapTurns", "false", Kind.SWITCH, "Minimap turns with you", "map rotate north direction", "When off, north is always at the top."),
    MINIMAP_NETHER(Page.PLAY, "Minimap", "minimapNether", "Automatic", Kind.choice("Automatic", "Terrain", "Bedrock roof"), "Minimap in the Nether", "map ceiling", "Automatic shows the ground around you, and the bedrock roof while you are above it."),
    MINIMAP_PLAYER(Page.PLAY, "Minimap", "minimapPlayer", "Arrow", Kind.choice("Arrow", "Triangle", "Dot", "Face"), "Mark of the player", "map arrow shape icon", "A dot and the face do not show where you look."),
    MINIMAP_PLAYER_COLOR(Page.PLAY, "Minimap", "minimapPlayerColor", "#FFFFFFFF", Kind.COLOR, "Color of the player mark", "map arrow colour", ""),
    MINIMAP_PLAYER_SIZE(Page.PLAY, "Minimap", "minimapPlayerSize", "100", Kind.number(50, 200, 10, " %"), "Size of the player mark", "map arrow scale", ""),
    MINIMAP_DEATH(Page.PLAY, "Minimap", "minimapDeath", "true", Kind.SWITCH, "Place of the last death", "map died grave cross", "Marks it until you are back at that block or five days in the game have passed."),
    MINIMAP_DEATH_SHAPE(Page.PLAY, "Minimap", "minimapDeathShape", "Cross", Kind.choice("Cross", "Skull", "Dot"), "Mark of the last death", "map died cross shape icon", ""),
    MINIMAP_DEATH_COLOR(Page.PLAY, "Minimap", "minimapDeathColor", "#FFFF3030", Kind.COLOR, "Color of the death mark", "map died cross colour", ""),
    PERFORMANCE(Page.PERFORMANCE, "Performance display", "performanceDisplay", "false", Kind.SWITCH, "Performance display", "fps hud monitor sensors", "Shows speed and sensors on the screen while playing."),
    PERFORMANCE_PLACE(Page.PERFORMANCE, "Performance display", "performancePlace", "Top right", Kind.PLACE, "Performance display position", "corner side", ""),
    PERFORMANCE_SCALE(Page.PERFORMANCE, "Performance display", "performanceScale", "100", Kind.number(50, 200, 10, " %"), "Performance display size", "scale", ""),
    PERFORMANCE_TIME(Page.PERFORMANCE, "Performance display", "performanceTime", "30", Kind.number(5, 120, 5, " s"), "Time that FPS and lows cover", "seconds window average", "A longer time gives calmer numbers. The 0.1 % low needs at least 1,000 frames to mean something."),
    PERFORMANCE_FPS(Page.PERFORMANCE, "Speed", "showFps", "true", Kind.SWITCH, "FPS", "frames per second average", "The average over that time."),
    PERFORMANCE_LOWS(Page.PERFORMANCE, "Speed", "showLows", "true", Kind.SWITCH, "1% and 0.1% lows", "stutter percentile slowest", "The average of the slowest hundredth and thousandth of the frames."),
    PERFORMANCE_CPU(Page.PERFORMANCE, "Processor", "showCpu", "true", Kind.SWITCH, "CPU use", "processor load", ""),
    PERFORMANCE_CPU_POWER(Page.PERFORMANCE, "Processor", "showCpuPower", "true", Kind.SWITCH, "CPU power", "processor watt", "Many computers do not tell it."),
    PERFORMANCE_RAM(Page.PERFORMANCE, "Processor", "showRam", "true", Kind.SWITCH, "RAM in use", "memory", "Of the whole computer."),
    PERFORMANCE_GPU(Page.PERFORMANCE, "Graphics card", "showGpu", "true", Kind.SWITCH, "GPU use", "graphics card load", ""),
    PERFORMANCE_GPU_POWER(Page.PERFORMANCE, "Graphics card", "showGpuPower", "true", Kind.SWITCH, "GPU power", "graphics card watt", ""),
    PERFORMANCE_GPU_HEAT(Page.PERFORMANCE, "Graphics card", "showGpuTemperature", "false", Kind.SWITCH, "GPU temperature", "graphics card heat celsius", ""),
    PERFORMANCE_GPU_CLOCK(Page.PERFORMANCE, "Graphics card", "showGpuClock", "false", Kind.SWITCH, "GPU clock", "graphics card mhz frequency", ""),
    PERFORMANCE_VRAM(Page.PERFORMANCE, "Graphics card", "showVram", "true", Kind.SWITCH, "Video memory in use", "vram graphics card", ""),
    PERFORMANCE_BENCHMARK(Page.PERFORMANCE, "Benchmark", "benchmarkTime", "60", Kind.number(10, 300, 10, " s"), "Length of a benchmark", "seconds duration", ""),
    INTERFACE_LOOK(Page.INTERFACE, "Look", "interfaceLook", "Minecraft", Kind.choice("Minecraft", "Light", "Dark"), "Interface look", "theme mode dark light white black inventory menu", "For the menus and for screens such as the inventory, chests and the crafting table. What a resource pack brings stays."),
    INTERFACE_STYLE(Page.INTERFACE, "Look", "interfaceStyle", "Glass", Kind.choice("Glass", "Simple"), "Menu style", "theme liquid glass transparent blur plain", "Light glass is clear and bends what is behind it, dark glass is frosted. Simple is plain grey or black and easier for the graphics card. Not used by Minecraft's own look."),
    BAR(Page.INTERFACE, "Bars", "bar", "Default", Kind.choice("Default", "Locator only", "XP only"), "Bar above the hotbar", "experience locator level", "Default is what Minecraft does: the locator bar while there is somebody to find, and the XP bar after gaining XP. The number of the level and the jump bar of a horse stay in any case."),
    CROSSHAIR(Page.INTERFACE, "Crosshair", "crosshair", "Minecraft", Kind.choice("Minecraft", "Plus", "Cross", "Arrow", "Dot", "Circle", "Square", "Plus and dot", "Circle and dot"), "Crosshair", "reticle aim shape cursor", ""),
    CROSSHAIR_SIZE(Page.INTERFACE, "Crosshair", "crosshairSize", "27", Kind.number(3, 120, 1, " px"), "Crosshair size", "reticle", "Its width in pixels of the monitor. Does not depend on the interface scale and not used by the crosshair of Minecraft."),
    CROSSHAIR_THICKNESS(Page.INTERFACE, "Crosshair", "crosshairThickness", "3", Kind.number(1, 20, 1, " px"), "Crosshair thickness", "reticle line width", ""),
    CROSSHAIR_GAP(Page.INTERFACE, "Crosshair", "crosshairGap", "0", Kind.number(0, 60, 1, " px"), "Crosshair gap", "reticle hole center", "Room in the middle of a plus or a cross."),
    CROSSHAIR_INVERTS(Page.INTERFACE, "Crosshair", "crosshairInverts", "true", Kind.SWITCH, "Crosshair inverts the picture", "reticle color visible contrast", "As in Minecraft: dark on something bright and bright on something dark. When off, it has the color below."),
    CROSSHAIR_COLOR(Page.INTERFACE, "Crosshair", "crosshairColor", "#FFFFFFFF", Kind.COLOR, "Crosshair color", "reticle colour hex argb transparency", "");

    public final Page page;
    public final String group;
    /** The name in the settings file and what counts without an entry there. */
    public final String key, standard;
    /** The launch argument that wins over the file, or null. */
    public final String property;
    public final Kind kind;
    /** {@code words} are others that a player may search for. */
    public final String label, words, explanation;
    /** What it can be; empty where there are too many. */
    public final List<String> values;

    /** One that counts at once. */
    Setting(Page page, String group, String key, String standard, Kind kind, String label, String words, String explanation) {
        this(page, group, key, standard, null, kind, label, words, explanation);
    }

    Setting(Page page, String group, String key, String standard, String property, Kind kind, String label, String words, String explanation) {
        this.page = page;
        this.group = group;
        this.key = key;
        this.standard = standard;
        this.property = property;
        this.kind = kind;
        this.label = label;
        this.words = words;
        this.explanation = explanation;
        values = kind.values();
    }

    public boolean isSwitch() { return kind == Kind.SWITCH; }

    /** Whether a change shows at once and not only after the next start. */
    public boolean live() { return property == null && this != RENDERER; }

    public boolean accepts(String value) { return kind.accepts(value); }

    /** Whether a launch argument decides. */
    public boolean overridden() { return property != null && System.getProperty(property) != null; }

    public String value() { return overridden() ? System.getProperty(property) : Settings.get(this); }

    /** As the switches always read their launch arguments: what is on stays on unless told {@code false}. */
    public boolean on() {
        if (property == null) return Settings.number(this) != 0;
        return standard.equals("true") ? !value().equalsIgnoreCase("false") : value().equalsIgnoreCase("true");
    }

    /** See {@link Kind#number}. Cheap enough for every frame. */
    public double number() { return Settings.number(this); }
    public int whole() { return (int) Settings.number(this); }
}
