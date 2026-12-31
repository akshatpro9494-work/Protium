package dev.unifiedrenderer.shader.runtime;

import dev.unifiedrenderer.shader.options.SavedShaderOptions;

import java.nio.file.Path;

/**
 * Everything a program of a pack is compiled from, for one dimension.
 *
 * @param macros the environment of {@link ShaderEnvironment}; its dimension macro always follows {@code dimension}
 */
public record PackSource(Path pack, Path settings, SavedShaderOptions macros, PackDimension dimension) {
    public PackSource { macros = ShaderEnvironment.forDimension(macros, dimension); }

    public static PackSource overworld(Path pack, Path settings, SavedShaderOptions macros) {
        return new PackSource(pack, settings, macros, PackDimension.OVERWORLD);
    }

    /** Full name of a program of this dimension, such as {@code world0/gbuffers_terrain}. */
    public String program(String name) { return dimension.folder() + '/' + name; }
}
