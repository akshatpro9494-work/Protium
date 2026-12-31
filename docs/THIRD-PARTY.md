# Work of others

## In the mod file

| Component | Version | License |
|---|---|---|
| [JCPP](https://www.anarres.org/projects/jcpp/) by Anarres, the preprocessor for shader files, unchanged | 1.4.14 | Apache-2.0; license and notice in `META-INF/licenses` and [third-party](../third-party) |

Everything else in the file belongs to this project ([license](../LICENSE)). It contains no part of Minecraft and no shader pack.

## Used, not contained

| Component | For | License |
|---|---|---|
| Minecraft and its libraries (LWJGL, Shaderc, SPIRV-Cross) | The game that the mod runs in | Mojang's terms; the libraries come with the game |
| Fabric Loader, Mixin, MixinExtras | Loading the mod | Apache-2.0, MIT |
| Fabric Loom, Gradle | Building; the Gradle wrapper is in this repository | MIT, Apache-2.0 ([notices](../third-party)) |

`gradle.lockfile` pins the versions. `gradle/verification-metadata.xml` holds the checksum of every download. One file is left out there on purpose: the merged Minecraft JAR, which Loom makes on each computer with the time in it, after checking Mojang's files against Mojang's hashes.

## No copied code

The mod does work that other mods do too, so this was checked before the release (2026-12-31):

- 11,291 methods in the compiled mod were compared, without their names, with those of Sodium 0.9.2, Iris 1.11.7, Nvidium, Lithium, Continuity, Bobby, FerriteCore, Sodium Extra, EuphoriaPatcher, Fabric API and Minecraft. Equal were only what the compiler makes by itself, everyday patterns of a few instructions, and one standard formula of four lines.
- 635 lines of the mod's own shaders were compared with those of the mods, the game and the shader packs. Equal were only lines that every shader for Minecraft needs and short texts that the mod looks for in a pack.

How these mods behave was studied by running them and by reading their published files, so that the picture is the same as with Iris. The code was then written new.
