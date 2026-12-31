# Architecture

## The mod and the game

The renderer does not know the version. What it needs from the game goes through the classes in `dev.unifiedrenderer.game`: `Gpu` (commands and pipeline state), `Pipelines` (which pack program draws what), `Terrain`, `Models`, `Hand`, `Textures`, `WorldState`, `Desktop`, `DeviceSetup` and `PackContract`. There are no version checks above them.

`PackContract` holds the macros and uniforms that Iris 1.12.5 gives to a pack on this Minecraft version.

**A version or a mod that does not fit.** `fabric.mod.json` names the exact Minecraft version and the mods that draw the world too. The Fabric Loader then does not start the game and says which file it is about. **A graphics card that does not fit** is seen when the game has made its Vulkan device (`RendererDiagnostics`): the mod then stays off for this start, as with OpenGL, and a message says so.

## Shader packs are read, not recognized

No code asks for the name or release of a pack. Programs, targets, formats, buffers, options and properties come from its files. Three parts look at the pack's text to be faster or closer to Iris, and each falls back to the plain way when the text is different: how terrain moves (`TerrainMotion`), the grid of the world space reflections (`ReflectionGridRule`) and the distance formula of the ambient occlusion (`LINEAR_DEPTH` in `LegacyShaderTranslator`, two spellings).

Euphoria Patches comes with a mod of its own that gives the pack more values, such as the biome or the smash of a mace. `CompanionValues` supplies them and defines the macros that announce them, by the release the pack states. That is the one place where a release number counts, because the pack itself asks for it.

A pack may read a value that it computes only for another Minecraft version, such as how deep the player is in an ice cave of 26.4. Iris never sets it, so it keeps the value of its declaration; `PackUniformRules` takes that value when the pack is loaded. A value that is missing for any other reason still ends native rendering, so that nobody draws with a guess.

Smaller copies of a picture with an odd side follow the calculation of the NVIDIA driver, because Iris leaves that to it (`OddMipShader`). Both were compared at 3,601 sizes.

A pack that asks for something the mod does not have is refused when it is compiled. The game then draws the world, and a message says so.

## Lifetimes, routes and transitions

PLAY's objects live in three sets, so an event replaces only what it invalidates.

| Set | Owner | Holds | Replaced by |
|---|---|---|---|
| Programs | `ProgramLibrary` | Compiled SPIR-V and reflection, on the CPU | A changed pack, option, macro or shadow size |
| World | `NativeWorldRenderer` | Shadow maps, light volumes, resident terrain, frame memory, pipelines | F3+T, leaving the level, another dimension, a failed frame |
| Window | `ScreenPasses` | Colour targets with history, window-sized passes | A settled window size, or a new world set |

| Type | Responsibility |
|---|---|
| `LiveTransitions` | The one decision: from the state of the game to a native frame, or a vanilla frame with a reason and what to keep. It has no game types, so it is unit tested. |
| `DimensionSupport` | The only place that names a dimension. It gives the programs of the pack for it, also for a dimension of a mod or a data pack: first what the pack's `dimension.properties` says, then the sky of the dimension. |
| `FeatureRoutes` | One table for every vanilla pipeline: its status, vertex shape, pack program per owner, alpha test and shadow. A new vanilla pipeline fails `FeatureRoutesTest`. |
| `RouteCounters` | Counts what was drawn and what was not, with one log line per kind. |
| `FeatureGeometry` | Converts submitted vertices (models, blocks, text, lines, leashes, portals) to the pack's vertex layout. |
| `NativePresentation.drawDebugShapes` | Lets the game draw hitboxes, chunk borders and other gizmos over the native image against a copy of the native depth. |
| `FrameCheck` | Test only: reads back every shown frame and finds black, blank and NaN images. |

- A retired set is destroyed only after the last submission that used it. Every set is counted when it is created and when it is retired.
- A pack uniform without a live source is an error when the pipeline is built. There is no list of exceptions.
- The clock, smoothers and previous camera survive resizing, reloading and a trip to the title. Another dimension or a changed pack resets them.
- After a title trip Iris blends images of the old world for a few frames. The native images start cold instead, so no old scene shows. This is deliberate.
- A failed frame is drawn by the game. The renderer retries once after five seconds and then waits for F3+T.

## Native renderer and its modes

| Type | Responsibility |
|---|---|
| `RenderMode` | OFF (vanilla), CAPTURE (a fixed number of frames with evidence) or PLAY (no evidence). Set by `unifiedrenderer.renderMode`; a run that names a recorded plan to check against captures by default. |
| `LiveWorldRenderer` | PLAY's driver: compiles the pack in the background, records each frame or names the reason Minecraft draws it, and handles reload, failure and shutdown. |
| `VanillaWorldMixin` | Skips Minecraft's world draws in native frames. Extraction, section compiling and uploads still run. `VanillaWorldDraws` counts what is drawn anyway. |
| `FrameMemory` | Reused upload memory (`FrameChunks`) and cached descriptor sets for everything written per frame. |
| `PassTimer` | GPU time per pass and CPU recording time, only with `unifiedrenderer.passTimings`. |
| `NativeWorldRenderer` | Records one complete pack frame from `Inputs`, owns every pass and target, and retires them. Frames must be consecutive. It does not choose frames or wait for the scene. |
| `ShaderEnvironment` | The macros a pack sees before its options, following the contract of Iris. `GameShaderEnvironment` fills in the running game's values. |
| `PackFramePlan` | One dimension's targets, fullscreen schedule and shadow targets, read from the pack's directives and properties. |
| `LiveFrameUniforms` | Pack uniform values of the rendered game frame. |
| `FrameObserver` | The only outlet for readbacks, modules and report notes. Off in PLAY, so passes never check the mode. |
| `TestTools` | What the test tools of the developer hear from the mod. They are not in this repository; without them this is null. |
| `ResidentTerrain` | Terrain in GPU memory: uploads each section mesh once, frees it after its last use, and builds the frame's section rows and indirect draws. |
| `ResidentTerrainLayout` | The 32-byte section-local vertex and the 36-byte section row; see [the geometry store](#the-geometry-store). |
| `PagedGeometryArena` | Range allocator over pages that are created and released on demand, on top of `SharedGeometryArena`. |

`OverworldFrameSchedule.Path.BOUNDARY` marks an Iris phase that draws nothing.

## The geometry store

**Vertex, 32 bytes.** Workers pack it when a section is built (`TerrainReferenceInputs`, `ShadowTerrainMesh`); the render thread only copies bytes. The vertex shader unpacks it before the pack's own `main` (`LegacyShaderTranslator.packedTerrain`). Models share the shadow program but not the format, so `PackShadowRasterProgram` compiles a second vertex stage for them.

| Bytes | Content |
|---|---|
| 0 to 7 | position, 20 bits per axis; fluid flag; handedness of the tangent |
| 8 to 11 | color |
| 12 to 15 | texture coordinate, 15 bits per axis and the direction it is pulled in |
| 16 to 19 | light, material id + 1 |
| 20 to 23 | normal (octahedral, 12 bits per axis), angle of the tangent (8 bits) |
| 24 to 27 | middle of the texture |
| 28 to 31 | `at_midBlock` |

This holds every bit of the 48-byte form that the 80-byte vertex was expanded from, so no precision is lost. Only the normal and the tangent are now computed on the GPU, which can round the last bit differently. The section row holds what depends on the frame: region and section offset, fade, and the texture shrink of the current atlas.

**Lifetime.** A section's ranges live until its mesh is closed or replaced. They then go to the game's destruction queue and are reused only after every submission that could read them has finished. A page without ranges is released.

**Sorted water.** The vertices never move. Sorting only changes the game's index buffer, so a new order needs no upload here.

## Faces that point away

Workers order the opaque faces of a section by where they point (`QuadGroups`): six directions, then everything that lies along no axis, such as plants and slopes. For each direction the section knows the plane that comes into view first. `ResidentTerrain` compares these planes with the camera and writes one draw command per stretch of groups that can show a front. The faces that are left out never reach the vertex shader; before, the GPU processed and then discarded them.

- **Shaders that move vertices.** Waving can turn a face back towards the camera. `TerrainMotion` reads the pack's own vertex shader. Solid cubes do not wave, so only a half block of room is kept for the bobbing view. Leaves and other blocks get room that grows with the distance and with the pack's wave strength. If the shader moves a position in a way that is not known, for example with the bent world of Euphoria Patches, every face is drawn.
- **Shadow pass: every face.** The pack draws it without culling, because the backs of leaves show through their holes, and its vertex shader fills the volume of coloured light from every face it gets.
- **Water** keeps the order the game sorts it in, and fluids are always drawn, because their front can be the back of the face the game emits.
- Within a group the original order stays, so overlays such as the side of a grass block remain on top.
- `-Dunifiedrenderer.faceCulling=false` draws every face. The statistics `facesInView` and `facesDrawn` are in the run reports.

## Mesh shaders for terrain

Off by default, because it is slower with shader packs (measured); the renderer without shaders builds on it. With `-Dunifiedrenderer.meshShaders=true` the GPU reads solid and cutout terrain from the pages itself, with `VK_EXT_mesh_shader`, and chooses what to draw. The code is our own.

- **Clusters.** Workers put the faces of a direction in order of place (`TerrainClusters`), so that each eight in a row are neighbours. The box around them takes 8 bytes and lies behind the faces of its layer in the same range of the page. Eight is measured: a pack hands about 50 numbers from each corner to its pixels, and larger clusters made the pass up to 70% slower.
- **The pack's own shader.** `TerrainMeshShader` wraps the translated vertex shader of the pack: its inputs are read from the page, its outputs go to the mesh, and the text between them is untouched. Waving plants and the light data stay the pack's.
- **Hidden terrain.** The task shader leaves out clusters outside of the view or behind something. Solid terrain first draws what the last frame saw. A compute shader then finds the farthest depth of each square of 8 pixels and of larger ones, and all clusters are tested against that. What is seen but was not drawn follows in the same frame, so nothing appears a frame late. Cutout terrain comes after that and uses the same depths. The boxes get room for waving (`TerrainMotion`); with a shader that moves corners in an unknown way, everything is drawn.
- **Not included:** water, which keeps the game's sorted order, the shadow pass, which needs every face, and everything that is not terrain.
- `-Dunifiedrenderer.occlusionCulling=false` draws all clusters, for comparisons.

## The game's own look

Without a shader pack the mod draws Minecraft's picture from its own small terrain data (`integration/plain`). Everything only a pack needs is missing: no targets, no shadow map, no full-screen effects. Creatures, sky, water sorting, the hand and the screen stay the game's code.

- **No second terrain store.** The game builds its sections, owns the buffers and frees them. The mod only changes what is in them, so building, sorting, freeing and video memory limits work as in the game. `ResidentTerrain` with its larger vertices exists only while a pack draws.
- **16 bytes per vertex** instead of 28 (`PlainVertex`): position in steps of 1/2048 block, light, color and texture position. The worker that built a section rewrites it. The worst rounding is 1/4096 of a block.
- **Faces that point away** are left out (`QuadGroups`), with one draw command per stretch of directions. `PlainSections` holds the numbers of all sections in one table outside of the Java heap, 448 bytes each, because the render thread reads them every frame.
- **Clusters.** From 900,000 faces per frame on, solid and cutout terrain is drawn by task and mesh shaders in groups of eight faces: what the last frame saw, then the farthest depths, then what is new. Below that the tests cost more than they save. The number is measured on one computer: at 16 chunks clusters were 2% slower, at 32 chunks 10% faster. `-Dunifiedrenderer.plainClusterFaces` changes it, `-Dunifiedrenderer.plainMeshShaders=false` turns clusters off.
- **The game's shaders stay in charge.** `PlainMeshShader` wraps the terrain shader that the game has loaded, including one from a resource pack. If clusters cannot be made from it, the ordinary draws are used. If a block model reaches more than half a section out of its own, the game draws all terrain itself and the log says why.
- **Two things of the game that did nothing.** The vignette covers the whole screen but is black in full light, where it changes no pixel; then it is left out (`VignetteMixin`). Each tick the game asks 1,334 random blocks for their effects and for the particles of their biome; one look at the sections around the player answers the second when no biome there has any, and only a block that has effects or holds a fluid is left to the game (`AmbientParticles`).
- **Shorter slowest frames.** The animated textures are drawn in the frame after the one that runs a tick (`TextureTickMixin`). New chunks are unpacked over several frames instead of a whole batch in one (`ChunkPackets`): in the same order, with a share per frame that grows while they wait, and all of them after at most one tick.
- **Switching.** `SceneInputSession` decides at each resource reload. With a pack `PlainTerrain` is off and all sections are built again, and the other way round.
- `-Dunifiedrenderer.plainTerrain=false` leaves everything without a pack to the game. With `RenderMode` OFF none of this runs.

## Creatures, items and chests

They still come from the game: it decides what is there, poses the models and groups what it draws. The mod works at four places, with and without a shader pack.

- **Hidden ones are left out** (`integration/entities`). The game skips creatures and chests by whole sections of 16 blocks, so it draws everybody in the house one walks past. While a section is built, the game notes which of its blocks are solid; `HiddenEntitiesMixin` keeps these 4,096 bits with the mesh. `HiddenBox` walks from the eye to the box around the creature and looks for one layer of blocks in which every block is solid that a line from the eye to any point of the box passes through. If two walls hide it only together, the halves of the box are tested. The answer errs on one side only: something hidden may be drawn, but nothing visible is left out.
  - The blocks are those of the mesh on the screen. A wall that is not drawn yet hides nothing.
  - **Only the camera's view** uses it. The shadow pass keeps its own list, so a hidden creature still throws its shadow.
  - Always drawn: whatever has its own rule in the game (dragon, crystal beams, displays), glowing, burning, leashed or named creatures whose name shows, what the player rides, pistons, beacons, and block entities of other mods.
  - The bits must be copied before the game searches the section for ways through, because that search marks the air it reaches in the same set. The first version copied them afterwards and hid creatures that could be seen over a wall; the picture check found it.
- **Models are written faster.** `ModelBoxes` turns each corner of a box once instead of three times and writes finished vertices, also for chests, items and block models. `QuadOrder` sorts see-through faces by one number each.
- **One draw for many** (`NativeFeatureDraws.drawAll`, `NativePackShadowRaster`). Neighbours with the same program, texture and ids share a draw, in the same order. A storage room needed about 1,250 draws in the main pass and now needs 5. Programs that write into an image are included: OpenGL gives no order between the draws of Iris either. Between different draws their barrier stays.
- **No second copy with a pack.** `GameModelVertices` draws models straight from the vertices the game has uploaded. Only what the pack asks for in addition is written: the middle of each face's texture, and the ids once per draw. Captures and programs that need tangents keep the expanded vertices.

For comparisons: `-Dunifiedrenderer.hiddenEntities=false`, `-Dunifiedrenderer.modelBoxes=false`, `-Dunifiedrenderer.gameModelVertices=false`.

**Fewer builders at a chunk border.** With a pack, the slowest frames of these scenes had nothing to do with creatures. When a row of chunks came into view, Minecraft started a worker on every core for a few hundred small jobs, and for four or five frames everything else took twice as long. `SectionPace` lets at most two fifths of the cores build sections while fewer than 1,500 wait. When a world loads, more wait and all cores work. `-Dunifiedrenderer.sectionHurry=0` turns it off.

## When the graphics card is full

With a shader pack, terrain that has no room on the card goes to the computer's memory, and from there to a file on the SSD. Only when that is not enough either does the game draw its own world without shaders. As long as there is room none of this runs. Without a pack the game manages its own terrain as before.

**From the card to the computer's memory**, in this order:

1. The game's own terrain data (`GameTerrainPages`). With a pack nobody draws it, but the game needs it if it has to take over. It is copied in pieces of 16 MB per tick. Until a page has moved, the game uses the old one and writes to both.
2. Terrain that was not drawn for longest (`ResidentTerrain.balance`), at most 8 MB per frame in each direction.
3. Terrain that only the shadow pass draws. It reads it once, the main view several times.
4. Terrain in view. The GPU reads it over PCIe, which is slow but complete. A section is drawn from its old place until its copy is in the new one, so nothing is missing while it moves.

When there is room again, all of it comes back.

**Memory that Windows has already handed out** (`HostPage`, `SparePage`). If the driver takes 64 MB outside the card, the next frame waits 60 to 110 ms, even when another thread asked for it. So a background thread takes the memory from Windows, touches it, and gives it to the driver with `VK_EXT_external_memory_host`. One page is always ready ahead. Without that extension the driver takes the memory, and the storage step stays off.

**From the computer's memory to storage** (`TerrainStorage`), when it is nearly full. The free memory never falls below 512 MB for terrain that is drawn, and below 1 GB for the game's unused data; `Offload` holds both numbers.

- Only terrain that nothing can show soon goes there (`TerrainReach`): the game's own search for visible sections does not reach it or its neighbours in any direction, and it is not close enough to throw a shadow. Turning around therefore needs nothing from storage.
- Loading a section takes 0.15 ms, building it again about 4.5 ms of a processor core.
- Two background threads read and write. The render thread only asks whether they are done. Only when the renderer closes, for example at a resource reload, does it wait for what is under way.
- If a section is needed before it was foreseen, it is missing until it is read, like a section that the game has yet to build. The log counts these as `sectionsLate`.
- The file lies in `protium/offload` in the game folder. It has at most 4 GB, is not made with less than 12 GB free, belongs to one run of the game and disappears with it. It never holds worlds or saves.

`-Dunifiedrenderer.offload=false` turns everything off, `-Dunifiedrenderer.offloadStorage=false` only the storage step. For tests, `-Dunifiedrenderer.videoMemoryLimitBytes` and `-Dunifiedrenderer.offloadLimitBytes` make the card or the computer smaller.

## Faster game server

A single player world has a server inside the game that moves creatures, water, plants and machines 20 times per second. The package `server` makes this work cheaper. It is independent of `RenderMode` and on by default, because the world behaves exactly as without it: same results, same random numbers, same order.

The rule for each part: the answer of the game is found with less work, or the game is asked. Nothing is estimated, and nothing is skipped that could change something.

| Group | What it does |
|---|---|
| `chunks` | `ChunkTable` finds a loaded chunk in one step. `TicketStorageMixin` counts down only the tickets that end; the game looks into all of them each tick. The border of the world and whether a chunk is active are asked for by everything that moves, so the last answers are kept |
| `randomticks` | `TickingSections` keeps one bit per place that says whether a block there ticks at random. The three random places per section and tick are drawn as before, but the block is read only if the bit is set |
| `collisions` | The blocks in the way of a creature. Whole cubes and empty places need no shapes (`FixedShape`, `PlacedCube`), the blocks around the box are looked at only where a section has fences or the like (`LargeShapes`), and `Footing` finds the block a creature stands on in one look when that is a whole cube |
| `creatures` | Creatures near a place. `BoxedSection` keeps the boxes of a section side by side in memory, and small searches go straight to their sections. Only boats and the like block others, so most movements skip that search |
| `villagers` | Beds and workplaces: `SectionColumns` knows which sections have any, `PlaceWalk` visits them in the order of the game and stops when nobody asks for more. The possible behaviours are a plain array with a bit for each that may be running |
| `hoppers` | A hopper with no container above looks for carts and for items there, every tick. `Nearby` remembers the sections around that place, so one look says that no creature is there. If there is one, the game searches as before |
| `redstone` | `Signals` answers how strongly a place is powered. A question looks at up to 36 blocks close together, so their section is found once, and blocks that can give no power are not asked |
| `explosions` | `BlastArea` looks at each block once for all 1,352 rays instead of once per ray and step |
| `fluids` | `Downhill` finds the nearest drop step by step, each place once, where the game follows every possible way |

- **Switches.** `-Dunifiedrenderer.server.<group>=false` turns one group off, `-Dunifiedrenderer.server=false` all. Then their mixins are not applied and the code of the game runs untouched (`ServerGroups`). If Lithium is installed, all groups stay off and Lithium does this work.
- **Other mods.** What a block or creature can do is read from its class: whoever overrides a method of the game is asked as before. Explosions with rules of another mod are left to the game.
- **The order of results** matters as much as the results: two creatures that swap places in a list draw different random numbers. So the searches return what the game returns, in its order.
- **Left as it is.** Hoppers do not sleep: sleeping hoppers have to notice every change around them, and the storage scene is no slower than with Lithium without that (measured). Terrain is not made on more threads: at 12 chunks the game has all terrain ready for somebody who flies at 34 blocks per second, and uses 1.6 processor cores.

## Reflections searched by the ray tracing cores

With World Space Reflections the pack keeps a grid of the blocks around the camera, which its shadow pass fills in each frame. For a reflection, `composite` walks through that grid from block to block until it meets one, and then shades that block. The walk was the expensive part. Now a ray through the same blocks finds the one it meets, and the ray tracing cores do the search. What the pack does with the block it found stays its own code, so the picture is the pack's.

| Part | Task |
|---|---|
| `ReflectionGridRule` | Reads from the pack's shadow vertex shader which blocks it puts into the grid. It follows that function with the material and the direction of a face, and answers never, maybe or always. No list of blocks is built into the mod |
| `BlockCells` | The cells of a section as faces, made by the thread that builds the section. Whole blocks merge into large faces. Leaves keep all their faces, because a ray may pass a hole in them. Where only the graphics card knows whether a block is in the grid, the shader asks the grid |
| `ReflectionCells` | The sections in reach of the grid, on the render thread. A section that leaves goes only one section further away |
| `RayStructures` | The structures themselves: one per section, made smaller once it is built, and one over all of them that is built again when a section came or went |
| `TracedReflections` | Puts the search into the pack's shader, in front of the pack's own walk |

- **The pack's walk stays as the fallback.** It runs when the ray gives no certain answer (a hole in a whole block, a camera inside a block, the lowest layer of the grid, where the pack puts snow one block too high), while sections still wait for their structure, and for a pack whose search is not the known one.
- **No versions with settled values** for the shader with the search. The driver needs about three seconds for each and keeps a processor core busy afterwards, for a gain of 0.07 ms.
- **Building ahead.** At most four sections beyond the grid are built in a frame, so a chunk border does not cost one long frame.
- **Memory.** About 80 MB at 16 chunks; the grid sets the size, not the render distance. When the card gets full the structures go first, because terrain needs the room more, and they come back when 256 MB are free.
- **Without ray tracing**, or with `-Dunifiedrenderer.tracedReflections=false`, the shader is the pack's, unchanged. In CAPTURE it is off unless the property asks for it.
- **For tests**, `-Dunifiedrenderer.tracedReflections.compare=true` searches both ways and paints every pixel in a marker colour where they find another place, and `-Dunifiedrenderer.test.noRoomForRays=true` plays a card without room.

**Why nothing else uses rays.** Measurements decided it. All shadow lookups together cost 0.65 ms, while one ray per pixel towards the sun costs 0.42 ms and the pack takes several samples for its soft edges. The shadow pass has to stay in any case: it fills the grids for coloured light and reflections, and the light shafts read its map. The other passes search no geometry.

## Distant terrain

Minecraft loads at most 32 chunks around the player. The mod leaves that as it is and shows what lies beyond on its own, so the game keeps its chunks, its visibility search and its server as they are. The code is in `integration/far`.

| Part | What it does |
|---|---|
| `FarDistance` | The only place that knows how far the game goes (`near`), how far one sees (`reach`) and how much simpler the terrain is at a distance (`scale`: 1, 2 or 4 blocks beside each other become one; heights stay exact). The game's options file never holds more than 32; the chosen value is in the mod's file. |
| `FarChunks` | Gets a chunk from the server's memory, else from the save, else lets the server make it. A ticket of its own holds a new chunk until it is copied. |
| `FarRegion` | Shows the game's section builder 16 combined blocks to each side. Places without light from the sky are filled, because nobody sees them from far away and their walls would be most of the terrain. |
| `FarBuilder` | Builds on a third of the processor threads with low priority. |
| `FarTerrain` | Decides on the render thread what is built, stored and drawn, and who shows which land. |

**Who shows what.** Land is divided into areas of 4×4 chunks with four groups of 2×2 chunks each. A group is drawn either by the game's sections or by distant terrain, never by both. The game takes over once all its visible sections there are built and stored for a moment, and only where the whole group lies inside the circle in which the game shows sections. It hands back as soon as it drops a chunk, and everywhere when its own distance changes.

**No gaps between kinds.** Every side leaves out faces that its neighbour hides, but combined blocks can end one block higher or lower than the real ones. At the edge of a group a combined block is therefore solid if one real block at the edge is, and a neighbour beyond the edge hides a face only if all real blocks there do.

**Memory and time.** Distant terrain has its own memory pages and always leaves 768 MB of the card free; without room it ends earlier, and the fog moves with it. It never delays a frame: with shaders it may use 1 ms per frame for storing, without shaders 2 MB. It casts no shadows.

**Zoom** uses the same terrain. The magnified view brings in areas in its middle up to the render distance times the zoom; they are dropped soon after.

**Simulation distance** above 32 (`FarSimulation`): eight more tickets around each player reach the chunks that the game's own ticket cannot.

## Features beside the renderer

**One switch each.** Every feature is an entry in `settings/Setting`, like the settings of the renderer, so the screen, its search, the file and the reset buttons know it without code of their own. `Features` answers whether one is on. All of them rest while the mod does not draw, and the game is then as without it. A feature that is off costs one comparison where it hooks in, or nothing.

**At the edges of the screen** `hud/Panels` places the performance display, the minimap and the list of the combat display. Each of them prepares only what changed and hands finished rectangles and texts to the game's interface. Those with the same place stand below each other, and they keep clear of the coordinates and the effect icons.

- **Performance display**: the render thread only notes the time of each frame. A thread with the lowest priority reads the sensors once a second, from NVIDIA's NVML and the counters of Windows, and works out the average and the lows. It exists only while the display or a benchmark is on. What a computer does not offer is shown as unavailable.
- **Minimap**: one texture of 1024×1024 blocks that wraps around, so nothing is moved when the player walks. A chunk is painted when it comes or changes, on a thread of its own, and at most twelve are brought to the card in a frame. The color of a block is the average of its texture from above, with the tint of its place. The place of the last death is kept in `config/unified-renderer-deaths.properties`, for each world.
- **Combat display**: healing and harm come from the data of items and effects, not from a list, so changed items count too. They are looked up five times a second and when the player takes something else in the hand.

**The light and the dark look** recolor the interface textures in video memory (`look/Surfaces`). The images that the game loaded stay as they are, so another look needs no reload. If a resource pack brings a texture of a screen, that whole screen stays as the pack made it. The glass (`look/Glass`) works on a copy of the picture behind it, which is only made while glass is on the screen.

**Connected and glowing textures** (`features/connected`) read the rules of the resource packs when the block atlas is loaded and bring their tiles into it. A block gets the model that fits its neighbors when its terrain section is built, and glowing faces join a model when it is made. Nothing happens per frame. Each thread that builds terrain has one model that it uses for block after block. With Continuity installed all of this stays off.

**Clear Sight** changes the light map and nothing else. Blocks, creatures, particles and the hand follow, also in frames that Minecraft draws, and no terrain is built again. It and shaders switch each other off.

## Compiled shaders on disk

The programs of a pack compile side by side (`ProgramWork`), and the pack is read and preprocessed once for all of them. `ProgramStore` keeps the last 24 sets in `protium/shaders` in the game's folder. A file is named after everything that went into it: pack, options, macros, the build of the mod and its switches. So a file that is found always fits, and nothing has to be compared or cleared after an update. The programs are the same as those of the old way, compared by checksum for the Overworld and the Nether.

Until the shaders draw, `ShaderLoadingScreen` shows Minecraft's own loading picture with the progress. It appears once in each world, and it goes away as soon as anything else than time stands in the way, such as a pack that does not compile. A setting switches it off; the world is then drawn without shaders until they are ready.

## Settings and shader packs

**One table.** `settings/Setting` lists every setting with its name in the file, its launch argument, its standard value, its label and its explanation. The screen, the file and the code that asks for a value all read this table, so a new setting is one line. A launch argument wins over the file, and the screen then shows the value without letting it be changed.

**The file** is `config/protium.properties`. It is read once at the start and written when the settings screen closes.

- It is written to a second file that then replaces the first, so a crash or a full disk leaves the old one or the new one, never half of one.
- A line that cannot be used counts as missing and is named in the log. If the file has such lines, or cannot be read at all, the next save keeps it as `.old`.
- Entries that this version does not know stay in the file.

**What takes effect when.** Shaders on or off, the pack and its options apply when the screen closes. The switches of the renderer itself are read once, because the code that draws treats them as fixed and Java then leaves the unused half out. The screen says when a restart is needed.

**Shader packs** are in the folder `shaderpacks`, as folders or ZIP files, and the options of a pack are in `<pack>.txt` next to it. That is where Iris and OptiFine keep them, so packs and options that are already there work. `shader/menu/PackMenu` turns the pack's own menu (pages, profiles, sliders, texts in the language of the game) into a list that the screen shows, and saves only options that differ from the pack's own values. Options that the pack does not know stay in the file, because another version of the pack may know them.

**When a pack cannot be used**, for example a damaged ZIP file or a pack without the programs this mod needs, the world is drawn without shaders and a message says so. The setting stays, so a repaired pack works again. Saved options that the pack does not allow, which happens after an update of the pack, are left out, and the pack's own values count for them.

**The warning at the render distance** (`integration/MemoryForecast`) compares what terrain takes at each distance, measured at 8, 12, 16 and 32 chunks with and without shaders, with what is free on the card. Free is what Windows grants the game, less what the game uses now without its terrain. A large resource pack, another program and the size of the window are therefore in it. The warning follows twice a second while the screen is open.

**Vulkan or OpenGL.** This mod draws with Vulkan only. Minecraft's setting "Default" for the graphics API tries OpenGL first up to 26.3 and Vulkan first since 26.4. With the renderer on, "Default" tries Vulkan first everywhere. A player who chose OpenGL keeps it. Then, and when Vulkan cannot start, the mod leaves everything to the game for that start and a message says so. Minecraft itself goes back to OpenGL after a start that crashed, so a crash of the renderer at the start cannot lock anybody out of the settings.

## A smooth start of the shaders

While the game draws its own picture the graphics card has little to do, and the driver lowers its clock to a third. It needs about five seconds of load to raise it. `GpuWarmUp` gives it that load as soon as programs are compiled and terrain is being stored: a compute dispatch of about 8 ms in each frame that the game draws. It measures how long the same work takes. Once that no longer falls, the clock is up and the shaders may start. The last dispatch is longer, so that the card stays busy while the processor records the first frame. After a gap of less than a second, for example a new window size, the card still is at full clock and nothing of this happens.

In the same time `NativeWorldRenderer.rehearse` does the terrain work of a first frame without drawing it. Pictures of the pack and its checksum are read in the background together with the programs (`PackPictures`). The setting is "Smooth shader start"; when it is off, or when the warm-up fails, the shaders start at once.

## Leaving the game while it loads

Minecraft compiles its pipelines on other threads while it loads. Whoever closes the game in those seconds makes it destroy the graphics device under these threads. Vulkan then reports hundreds of objects that were never freed, and the process can crash. Minecraft does this without any mod.

With the renderer on, `integration/GamePipelines` counts these pipelines. When the device closes, it waits for the threads that are still compiling, refuses new requests and destroys the pipelines that nobody took over. With the renderer off, the game stays as it is.

## Pipelines before their first draw

The driver can take most of a second for a pipeline it has not stored. Made at the first draw, the first creature or raindrop of its kind stopped the game that long. `EarlyPipelines` makes them on background threads as soon as the renderer exists: all that `FeatureRoutes` lists for creatures, items, text and the hand, and those of particles and weather. A draw that comes first makes its own or waits for the one in the making. The log says at the end how many of each there were.

`PipelineStore` keeps what the driver has compiled in `protium/pipelines.bin` in the game folder, 13 MB with one pack, and gives it back at the next start. The driver's own store is not always used, and then a start compiles for 13 to 17 seconds. The file has a checksum, is replaced as a whole, and starts again past 256 MB. `-Dunifiedrenderer.pipelineStore` names another file, or `off`.

**Draw calls.** A section's terrain can lie in any page, and each change of page is a draw call. `ResidentTerrain` takes the sections in rings of 64, 128, 256 and so on from near to far and draws each ring page by page: about 1,000 draw calls at 32 chunks instead of 9,000. Sorting all sections by page would need 600, but then far terrain is drawn before near terrain and 10 to 20% more pixels are shaded.

## Terrain on its way to the screen

Minecraft builds chunk sections on its worker threads. Each finished section is handed to the render thread's buffers under one lock, and the capture for the shaders runs inside the same build. What decided the loading time was how long the render thread kept that lock:

- `LiveWorldRenderer` holds it as a `SectionLock` only while the meshes of the frame are read: the terrain store takes new sections, the draw lists are made and the sorted water draws are collected (`NativePackTerrain.waterDraws`). The passes are recorded afterwards. The index buffers of the water stay valid because the game frees them only in its own upload on the render thread.
- `GameShadowCasters` finds what casts shadows by columns: a column that the light cannot bring into view is skipped with one test (`LegacyShadowCulling.terrainColumnVisible`), which is never stricter than the test of a section. The selection keeps the game's order. One pass over it also finds the block entities for the shadow pass, which used to search all sections again.
- A mesh knows its place in the terrain store (`MeshBinding.stored`), so nothing is looked up per section and frame.
- `MissingChunkBiomeMixin` remembers the biome that a world gives for missing chunks. It is a constant, but the game asked the registries for it at each point of a tint color.
- `SectionTaskInbox` takes new building tasks without a lock. The workers scan the whole queue for each task while they hold its lock, and after F3+A the render thread waited for such a scan with each of thousands of tasks: up to 150 ms in one frame. The next scan now takes over the inbox first, in the same order.
- New vertices pass through staging buffers of 4 MB that later frames use again (`ResidentTerrain.Upload`). Before the renderer took over, each frame with new terrain made and destroyed a buffer of 32 MB.
- A frame spends at most about 2 ms on storing new sections, and 6 ms while the game still draws. The rest follows in the next frames, the main view first. Changed sections are never delayed, and the first native frame stores everything that is left.

The iterator of the game's `RotatingSectionStorage` leaves out the last section, its `forEach` does not. The selection therefore uses `forEach`.

Not changed: what the game itself does per frame for arriving chunks (light updates, up to 80 ms in single frames) and how fast a server sends chunks. After a teleport the last one sets the pace.

## Terrain depths first

The pack's terrain shader is long, and every pixel of a wall that a nearer block hides afterwards costs as much as a visible one. `NativePackTerrain` therefore draws solid and cutout terrain twice: first only the depths of both, then the colors, only where the depth is exactly the one that was found. More than half of the shaded terrain pixels are saved.

- **The depth program** is the pack's own fragment shader without its color outputs (`PackTerrainSceneProgram.withoutColors`). They become ordinary variables, and the compiler removes everything that only led to them. What stays is each way to discard a pixel, such as the holes in leaves, so both draws cover the same pixels. A program that also writes to images or buffers has no such form, and its terrain is drawn as before.
- **Equal depths.** Both pipelines use the same vertex module, and the comparison is `EQUAL`. The vertex shader is not marked `invariant`: that changes the last bits of every depth, and the pack's effects make visible differences of them.
- Not used by mesh shaders, which leave out hidden terrain in another way, and not for water, which is blended.
- `-Dunifiedrenderer.terrainDepthFirst=false` draws once.

## Pipelines with settled values

Most uniform values of a pack stay the same for minutes: screen size, options, weather, the player's state. `SettledUniforms` follows the values of one pipeline from draw to draw. When a set of them has not changed for 120 draws, `SettledPipeline` hands it to a background thread, `SpirvConstants` puts the values into the finished SPIR-V as constants, and the driver compiles that version. The next draws use it as long as every built-in value still matches, compared byte for byte. If one differs, the original pipeline draws in the same frame, so a wrong or missing version can never be seen.

- A pipeline keeps up to four versions. A value that ends a version has to stay unchanged 64 times as long before it is built in again, so values that change now and then do not cause endless compiling. Until 0.11 it was twice as long, and at 32 chunks the driver was busy with new versions during the whole route.
- A version shares the vertex module, the layout and the descriptor sets of its original and dies with it on the retirement queue.
- Reads through computed indices and members that are arrays stay reads.
- `-Dunifiedrenderer.settledPipelines`: `on` (default), `off`, or `now`, which compiles at once on the render thread so that tests see the versions.

Used by terrain, water and all full-screen passes. The hand, entities, sky, clouds, weather, particles and the shadow pass use their originals.

## The first native frame

A pipeline is compiled by the driver, and that can take from a few milliseconds to more than a second. Made in the first native frame, they would stop the game for 1.4 to 1.8 seconds. So the game keeps drawing until everything is there:

- `EarlyPipeline` is one pipeline that a background thread makes before anything draws with it. A draw that comes first makes it itself or waits for the one that is being made; if the making failed, the first draw tries again and reports it. `EarlyPipelines` keeps one for each kind of draw. The originals of `SettledPipeline`, creatures, sky, clouds, weather, particles, the shadow pass and the light volume all use it.
- `NativeWorldRenderer.prepare` creates the passes in the order of the frame, for about 3 ms in each frame of the game. A single pass is not divided, so one step can take longer.
- `LiveWorldRenderer` takes over when all pipelines are ready and all terrain in view is stored. Until then the log says `Making pipelines`. The same happens after a change of the window size.

What is left are two short stops: about 0.4 s to create the images and buffers of the renderer, and about 0.1 s for the first frame.

## Single long frames

Frames of 40 to 150 ms came once or twice a minute, more often when flying fast, mostly just after the camera had entered another chunk. The causes, all removed or reduced:

- **Upload buffers made during play.** New terrain passes through buffers of 4 MB. A chunk border uploads more than one of them holds. The second one was made at that moment, and Minecraft's allocator took a new block of 64 MB for it; the GPU then stood still for 20 to 70 ms. The unused buffer went away again after 240 frames, so the same happened at a later border. Now `FrameChunks.reserve` makes eight buffers (32 MB) with the terrain store, and they stay.
- **One lock for each section.** At a chunk border Minecraft resets a row of sections and takes the lock of its terrain buffers for each of them, while the threads that build terrain take it in between. `SectionGridMoveMixin` takes the lock once for the whole move, only while the mod draws natively. The lock is reentrant, and nothing takes another lock while it is held.
- **A search through all sections.** The same move visited every section of the grid, about 100,000 at 32 chunks, although only one row is new. `SectionGridMixin` skips the columns that were in range before.
- **No core for the render thread.** At a chunk border 16 to 18 chunk workers hold nearly all 20 threads of the processor. When the render thread woke up from waiting for the GPU, it sometimes got no core for 12 to 28 ms, visible as a long reset of Minecraft's command pool. `WorkerPriority` lowers the priority of a worker by one step when it builds a section; the workers still use everything that is free.
- **No free memory in the computer.** The collector of the Minecraft launcher, ZGC, fills the heap to its limit before it cleans up: 7.7 of 8 GB for about 1.2 GB in use. On a laptop with 16 GB Windows then has nothing left, and frames took up to 164 ms. `HeapTarget` sets Java's own soft target to a quarter of the computer's memory, or to twice what is in use when that is more. The limit stays as it is, so the game can still use all of it. It does nothing with other collectors, or when the player set a target; `-Dunifiedrenderer.heapTarget=false` turns it off.

Checked and ruled out: the measuring tools, and the size of an allocation by itself (more than 500 buffers of 4 to 128 MB, made while the camera stood still, left the GPU idle for 6 ms at most). Terrain pages of 64 MB and Minecraft's own blocks of 128 MB still appear during play; with the two causes gone, the GPU was idle for 4 ms at most at one of them (one run at 32 chunks, `hic10`). What is left is spread over many small steps below 3.5 ms each. If other programs fill the memory, single frames can still be long.

The bench mod has a tool for each question: `bench.hiccups` (processor time; it misses a render thread without a core, because Windows favours threads that just woke up), `bench.memoryBlocks` (which buffer made the allocator take a block), `bench.allocate` (what an allocation costs) and `bench.stacks` (what the render thread does in long frames, and through `ThreadStates` whether it has a core and who has the others).

## Memory of the game that the renderer keeps small

Only while the mod draws natively:

- `SectionCompileTaskMixin` drops the copied blocks around a section when its build has finished. Minecraft would keep them with the section.
- `SharedSectionMap` replaces the map inside Minecraft's light storage. It answers like the original, but copies share every tile of 4x4 columns that did not change. The integrated server uses it too.

## Terrain that is in view

| Type | Responsibility |
|---|---|
| `VisibleSections`, `SectionGraphMixin`, `SectionFirstBuildMixin` | Minecraft's search for visible sections depends on the order in which they are built. The mod repeats it once new terrain is quiet and passes on sections the search would have missed. |
| `VideoMemory`, `GpuMemoryBudget` | What the driver says is free. When it runs out, material maps go first; then the game draws its own world. |
| `ReloadSteps`, `SpectatorLoadingMixin` | Faults of Minecraft that PLAY avoids: a reload that never ends when a world closes, and black frames for spectators in a new world. |
