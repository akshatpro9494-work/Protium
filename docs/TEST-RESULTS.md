# Test results for 1.0

Computer: RTX 4060 Laptop 8 GB, i7-13700H, 16 GB of memory, Windows 11, 2560 x 1440. [How each test works](#how-a-release-is-tested). Only this card was tested.

## The release files

| Check | 26.2 | 26.3 | 26.4.1 |
|---|---|---|---|
| Clean strict build with the unit tests | PASS, 97 of 97 | PASS, 97 of 97 | PASS, 97 of 97 |
| Tour with validation | PASS, 24 steps | PASS, all 142 steps, 74,155 frames checked | PASS, 24 steps |
| Validation and synchronization errors | 0 | 0 | 0 |
| First start as a player: no Fabric API, no settings, no launch options | PASS, Vulkan and Protium on by itself | PASS, Vulkan and Protium on by itself | PASS, Vulkan and Protium on by itself |
| The loader refuses the start and names the mod: Sodium, a file for another version | PASS | PASS, also with Iris | PASS |
| OpenGL chosen in the video settings: the mod stays off, says why, the world loads | PASS | PASS | PASS |
| Unsupported graphics card (Intel Iris Xe, with Vulkan and with OpenGL): the same | NOT RUN | PASS | NOT RUN |

## Picture against Iris

Every option of the pack at its highest value, the worst of eight frames: share of pixels within 2 of 255, in brackets the largest differing patch in pixels where it matters. The limits are 99.9 % and 63 pixels.

| Scene and pack | 26.2 | 26.3 | 26.4.1 |
|---|---|---|---|
| Main scene, Unbound r5.10.1 | PASS 99.963 | PASS 99.971 | PASS 99.926 |
| Main scene, Reimagined r5.10.1 | PASS 99.947 | PASS 99.966 | PASS 99.938 |
| Main scene, Unbound with Euphoria Patches 1.11.8 | FAIL 99.450 | FAIL 99.448 | FAIL 99.025 |
| Main scene, Reimagined with 1.11.8 | FAIL 99.506 | FAIL 99.505 | FAIL 99.128 |
| Forest, Unbound with 1.11.8 | FAIL 99.891 | PASS 99.923 | PASS 99.923 |
| Cave, Unbound with 1.11.8 | FAIL 99.791 [287] | FAIL 99.770 [93] | FAIL 99.725 |
| Nether, Unbound with 1.11.8 | FAIL 99.753 | FAIL 99.778 | FAIL 99.716 |
| End, Unbound with 1.11.8 | FAIL 97.216 [2140] | FAIL 97.272 [2120] | FAIL 96.649 [2137] |
| Night, Reimagined with 1.11.8 | PASS 99.920 | PASS 99.919 | PASS 99.909 |
| Pond, Reimagined with 1.11.8 | PASS 99.935 | PASS 99.943 | PASS 99.942 |

The FAILs were looked at and accepted, the limits were not changed. Side by side the pictures look the same. [What the differences are](KNOWN-ISSUES.md#small-differences-from-iris).

## Shader packs

All releases of Complementary Unbound and Reimagined from r5.8.1 to r5.10.1, alone and with every Euphoria Patches release from 1.9.3 to 1.11.8 made for them, drawn in the game at their default settings: 46 of 46 on 26.2 and 26.3, 34 of 46 on 26.4. The other 12, Euphoria Patches 1.11.0 to 1.11.5, have an error of their own on 26.4.

## Speed

Frames per second as average / slowest 1 % / slowest 0.1 %, 60 seconds a run on mains power, two to four runs each in turns.

With Complementary Unbound r5.9.3 and Euphoria Patches 1.10.5:

| Minecraft, chunks | Protium 1.0 | Iris and Sodium |
|---|---|---|
| 26.3, 8 | 67.4 / 58.8 / 57.4 | 47.4 / 42.1 / 41.2 |
| 26.3, 12 | 59.2 / 51.0 / 48.3 | 40.7 / 35.4 / 34.7 |
| 26.3, 16 | 55.0 / 47.0 / 42.8 | 37.0 / 30.9 / 28.6 |
| 26.3, 32 | 45.0 / 38.2 / 33.9 | 31.3 / 25.8 / 25.3 |
| 26.2, 16 | 54.1 / 44.7 / 40.2 | 41.9 / 35.5 / 34.1 |
| 26.4.1, 16 | 54.6 / 46.5 / 42.7 | 38.3 / 32.5 / 31.6 |

Without shaders:

| Minecraft, chunks | Protium 1.0 | Sodium on Vulkan | Sodium and Nvidium (one run) |
|---|---|---|---|
| 26.3, 8 | 1,844 / 870 / 605 | 1,716 / 794 / 512 | 944 / 535 / 378 |
| 26.3, 12 | 1,479 / 734 / 500 | 1,396 / 679 / 416 | 849 / 460 / 318 |
| 26.3, 16 | 1,205 / 629 / 431 | 1,124 / 552 / 306 | 775 / 389 / 245 |
| 26.3, 32 | 679 / 336 / 217 | 520 / 264 / 155 | 577 / 236 / 152 |
| 26.2, 16 | 1,136 / 553 / 361 | 1,142 / 503 / 264 | – |
| 26.4.1, 16 | 1,109 / 602 / 415 | 1,054 / 530 / 300 | – |

At 96 chunks with simpler distant terrain: about 320 without shaders and 29 to 35 with them.

## Not tested

- Any graphics card but the RTX 4060 Laptop, any system but Windows 11
- Large mod packs
- Full detail at 96 chunks, which needs far more than 8 GB of video memory
- A computer that writes numbers in Persian or Arabic digits (only a unit test)
- Dimensions of mods with shaders on 26.2 and 26.4 (on 26.3 all seven tried were right)

## How a release is tested

1. **Unit tests** on each version. One of them checks every hook against the classes of that Minecraft version.
2. **Tour**: 142 steps through menus, dimensions, weather, resource reloads, resizing and failures on purpose, with the Vulkan validation layers. Every frame is read back; a black, blank or broken one fails the step.
3. **Image gate.** The same scene, with time stopped, in Iris and in Protium, eight frames each. At least 99.9 % of the pixels may differ by at most 2 of 255, no connected patch may be larger than 63 pixels, and PSNR must reach 50 dB. A scene that misses this stays a FAIL, also when the difference cannot be seen.
4. **Speed.** The same world, route and settings for every renderer, in turns, with averages and the slowest 1 % and 0.1 % of all frames.

## The public copy

The repository on GitHub is made from this one and holds only the finished mod for the newest Minecraft version:

```powershell
.\gradlew.bat build -Pminecraft=26.4
node publish\make.cjs ..\protium-public
```

`make.cjs` leaves out tests, test tools, plans, other versions and history, and stops when something of them is left. The mod built there must have the same hash as the release file. This repository itself is never pushed; the hook `pre-push` in `.git/hooks` refuses it.
