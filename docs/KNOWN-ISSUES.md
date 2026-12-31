# Known issues

## What you can notice

- **Euphoria Patches 1.11.0 to 1.11.5 do not work on Minecraft 26.4.** Their code for the new ice caves has a typing error. Protium says so and draws without shaders. Use 1.11.6 or newer.
- **The first visit to a dimension waits 9 to 12 seconds for its shaders.** Later visits, also after a restart, do not.
- **Resource packs with 1024 x 1024 pictures do not fit into 8 GB with shaders.** Material maps are left out first; if that is not enough, the game draws the world itself and a message says why. Packs up to 512 work.
- **Terrain can be missing for a moment when the graphics card and the computer's memory are both full**, for example after a teleport, until it is read from the SSD. *Terrain to the SSD* in the settings turns that off.
- **Some particles of other mods are missing with shaders**: those with a texture file of their own. The log names them once.
- **Dimensions of mods** are drawn with the pack's programs for the overworld, unless the pack names them. Euphoria Patches has slightly changed programs for a few mods, such as Ad Astra and the Twilight Forest; they are not used.
- **Improved Transparency** in the video settings keeps the game's own renderer.
- **After a failure** the game draws the world for 13 to 15 seconds, then Protium tries again once. F3+T tries again at any time.

### Distant terrain

- Only in worlds on this computer, because a server does not send land beyond its own distance. Not in the Nether and other dimensions with a ceiling.
- Beyond 32 chunks there are no creatures, chests or signs, and no shadows. Places without light from the sky are filled in, so digging into them from far away shows a wall.
- Land that nobody has seen has to be made first: all land up to 96 chunks took about 2:40 minutes, and the world on the disk grows by it.
- A simulation distance of 64 keeps about 25,000 chunks loaded. On new land the server falls behind until all of it is made.

## Seen once, cause unknown

- On Minecraft 26.2 with OpenGL no land appeared in one of 17 starts. With OpenGL Protium draws nothing; whether the game does this alone is not known.

## Small differences from Iris

None of these stands out while playing. They were found by comparing pictures pixel by pixel ([results](TEST-RESULTS.md#picture-against-iris)).

- **Fine noise with Euphoria Patches at the highest options.** Single pixels on ice, water, leaves and in the sky differ by a few of 255. OpenGL and Vulkan compilers round some formulas differently, and OpenGL draws from the bottom, Vulkan from the top.
- **The black hole in the End** stands about one pixel away, for the same reason.
- **The Nether** gives one of two pictures from launch to launch, which differ in the light on one patch of floor by at most 20 of 255.
- **Names of creatures.** Minecraft draws them a second time, dimmed and through walls. Iris 1.11.4 and 1.12.5 leave that out, Protium does not.
- **The sky in rain** on 26.4 is about 0.1 of 255 brighter than in Iris 1.12.5.
- **Water under a glass lid** shows its surface from below, as in Minecraft without mods. Sodium leaves it out.

On purpose Protium does not copy these faults:

- Iris 1.11.7 lights dropped diamonds and emeralds of some resource packs wrongly.
- Iris 1.11.4 blurs everything far away with the depth of field of the packs, whatever you look at.
- Sodium hides the glowing layer that Continuity adds to leaves, and picks some random textures on slanted faces differently.

## Faults of Minecraft that Protium avoids while it draws

A stop when a world is left soon after joining, black frames for spectators in a new world, a loading screen that never ends when a world closes during a reload, sections of terrain that stay invisible after a teleport or a reload, and a crash when the game is closed while it loads. Without Protium, or with it switched off, the game still has them.
