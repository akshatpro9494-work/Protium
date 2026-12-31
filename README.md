<img src="src/main/resources/assets/protium/icon.png" width="96" alt="">

# Protium

A mod that draws Minecraft with Vulkan, made for NVIDIA RTX graphics cards. More frames and fewer stutters, with shader packs and without, and distant terrain up to 96 chunks. You need no other mod for speed or shaders.

For Minecraft Java **26.2, 26.3 and 26.4** with Fabric.

## Install

1. Install [Fabric](https://fabricmc.net/use/installer/) for your Minecraft version, if you have not yet.
2. Download the [Protium file](../../releases/latest) **for exactly your Minecraft version**, for example `protium-1.0.0+mc26.3.jar`.
3. Put it into the `mods` folder of the game, next to Fabric API, and start the game. That is all.

Coming from Iris or Sodium? Take both out of `mods`, and in *Options → Video Settings* set the graphics API to *Default* if it says OpenGL.

Fabric API is not needed by Protium itself, but by most other mods.

**You need**

- a graphics card with **NVIDIA RTX** and a current NVIDIA driver. On any other card Protium stays off and says so; the game runs as without it.
- Windows 11. Protium was tested on one computer, with an RTX 4060 Laptop; reports from other RTX cards are welcome.
- 8 GB of video memory for shaders. Without shaders less is enough, but it was tested on 8 GB only.

## Shaders

Put shader packs into the `shaderpacks` folder, as with Iris; packs and options that are already there keep working. In the game: *Options → Video Settings → Protium and shaders...*, choose the pack, close the screen. The first time the shaders need 9 to 17 seconds to compile, afterwards less than one.

Protium draws **Complementary Unbound and Reimagined** (r5.8.1 to r5.10.1), with and without **Euphoria Patches** (1.9.3 to 1.11.8), in all dimensions, and looks like Iris side by side ([the small differences](docs/KNOWN-ISSUES.md#small-differences-from-iris)). Get the packs from their own pages; they are not part of this mod. Other packs are refused with a message.

## Mods that do not fit

Fabric does not start the game and names the mod when one of these is installed together with Protium, because they draw the world too: **Sodium, Iris, Nvidium, VulkanMod, Canvas, OptiFabric**. Remove them, and mods that need them, such as Sodium Extra. The same happens with a Protium file for another Minecraft version.

Fabric API and Continuity are tested and work. With Lithium installed, Protium leaves the game server to it. Large mod packs are not tested yet.

## What it does

- **Speed.** An own renderer for terrain, creatures, items and chests that does not draw what is hidden. Faster creatures, redstone and explosions in single player.
- **Memory.** When the graphics card is full, terrain moves to the computer's memory and then to the SSD instead of stopping the shaders.
- **Distance.** Up to 96 chunks in worlds on your own computer, with simpler terrain far away.
- **RT cores** find what reflections show: the same picture, 2 to 3 % more frames.
- **Helpers, each with its own switch**, most of them off at first: zoom, minimap, displays for combat and performance with 1 % and 0.1 % lows, Clear Sight (everything bright), connected and glowing textures, crosshairs, menu styles, and switches for weather, sky, fog and particles.

Two keys can be changed under *Controls*: **V** zooms (the mouse wheel changes how far), **B** switches Clear Sight.

> Some servers do not allow Clear Sight, zoom, a minimap or extra combat information. Look at the rules of a server before you use them there.

## How fast

RTX 4060 Laptop, i7-13700H, 1440p, Minecraft 26.3, the same world, route and settings, means of all runs. Average / slowest 1 % / slowest 0.1 %, in frames per second:

| Complementary Unbound + Euphoria Patches | 8 chunks | 12 | 16 | 32 |
|---|---|---|---|---|
| Protium | 67 / 59 / 57 | 59 / 51 / 48 | 55 / 47 / 43 | 45 / 38 / 34 |
| Iris and Sodium | 47 / 42 / 41 | 41 / 35 / 35 | 37 / 31 / 29 | 31 / 26 / 25 |

| Without shaders, average | 8 chunks | 12 | 16 | 32 |
|---|---|---|---|---|
| Protium | 1844 | 1479 | 1205 | 679 |
| Sodium | 1716 | 1396 | 1124 | 520 |
| Sodium and Nvidium | 944 | 849 | 775 | 577 |

[All results](docs/TEST-RESULTS.md), also for 26.2 and 26.4. Another computer gives other numbers.

## Remove

Delete the Protium file from `mods`. Your worlds are normal Minecraft worlds and need nothing. What is left can be deleted too: the folder `protium` in the game's folder (compiled shaders) and `config/protium.properties` (settings).

## Something is wrong

- Look at the [known issues](docs/KNOWN-ISSUES.md).
- *"Minecraft runs on OpenGL, so Protium is off"*: set the graphics API to *Default* or *Vulkan* in the video settings, update the NVIDIA driver and start again.
- Turn Protium off in its settings and restart. If the fault is still there, it is not from Protium.
- Report it with `logs/latest.log`, your graphics card, the Minecraft version, the shader pack and the steps that lead to it.

## Source code

You may read the code, learn from it, and change it for yourself to find and fix faults. You may **not** copy it into other projects or publish changed versions. The [license](LICENSE) says it exactly.

This repository holds the source of Protium 1.0.0 for Minecraft 26.4. The files for the other Minecraft versions have the same functions. To build it, install JDK 25 and run `gradlew build`; the mod is then in `build/libs`. Every download is pinned and checked by its hash.

[How it works](docs/ARCHITECTURE.md) · [Test results](docs/TEST-RESULTS.md) · [Work of others](docs/THIRD-PARTY.md) · [Changes](CHANGELOG.md)

Protium is not an official Minecraft product and not approved by or connected with Mojang or Microsoft.
