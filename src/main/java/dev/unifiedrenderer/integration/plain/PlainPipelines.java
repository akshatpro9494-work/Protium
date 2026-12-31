package dev.unifiedrenderer.integration.plain;

import dev.unifiedrenderer.game.Gpu;
import dev.unifiedrenderer.game.Terrain;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;

import java.util.IdentityHashMap;
import java.util.Map;

/** The game's terrain pipelines with small vertices. The game compiles and keeps them like its own, so a reload renews them. */
public final class PlainPipelines {
    private static final String NAMESPACE = "protium", FOLDER = "plain/";
    private static final Map<RenderPipeline, RenderPipeline> SMALL = new IdentityHashMap<>();

    private PlainPipelines() {}

    /** The variant of {@code game} that reads small vertices; everything else about it is the same. */
    public static RenderPipeline of(RenderPipeline game) { return SMALL.computeIfAbsent(game, PlainPipelines::small); }

    private static RenderPipeline small(RenderPipeline game) {
        var shaders = game.getShaders();
        var builder = RenderPipeline.builder()
                .withLocation(small(game.getLocation()))
                .withVertexShader(small(shaders.get(ShaderType.VERTEX)))
                .withFragmentShader(shaders.get(ShaderType.FRAGMENT))
                .withDepthStencilState(java.util.Optional.ofNullable(game.getDepthStencilState()))
                .withPolygonMode(game.getPolygonMode())
                .withCull(game.isCull())
                .withPrimitiveTopology(game.getPrimitiveTopology())
                .withPushConstantSize(game.pushConstantSize());
        Terrain.bind(builder, game, PlainVertex.FORMAT);
        defines(builder, game.getShaderDefines());
        game.getBindGroupLayouts().forEach(builder::withBindGroupLayout);
        var targets = game.getColorTargetStates();
        for (int i = 0; i < targets.size(); i++) {
            if (targets.get(i) == null) builder.withUnusedColorTargetState(i);
            else builder.withColorTargetState(i, targets.get(i));
        }
        return builder.build();
    }

    private static void defines(RenderPipeline.Builder builder, ShaderDefines defines) {
        defines.flags().forEach(builder::withShaderDefine);
        ((DefineAccess) builder).unifiedRenderer$define(defines.values());
    }

    /** The builder takes numbers only, the finished pipeline holds text. */
    public interface DefineAccess { void unifiedRenderer$define(Map<String, String> values); }

    private static Identifier small(Identifier game) {
        return Identifier.fromNamespaceAndPath(NAMESPACE, FOLDER + game.getNamespace() + '/' + game.getPath());
    }

    /** The source of one of these shaders, made from the game's current one; null for every other shader. */
    public static String source(ShaderSource sources, Identifier id, ShaderType type) {
        if (type != ShaderType.VERTEX || !id.getNamespace().equals(NAMESPACE) || !id.getPath().startsWith(FOLDER)) return null;
        var path = id.getPath().substring(FOLDER.length());
        int slash = path.indexOf('/');
        var shader = Identifier.fromNamespaceAndPath(path.substring(0, slash), path.substring(slash + 1));
        if (PlainTerrain.CLUSTERS && shader.equals(Gpu.shader(Terrain.opaque().getFirst(), ShaderType.VERTEX)))
            PlainTerrain.shaders(PlainMeshShader.sources(sources, shader));
        var source = sources.getShader(shader, type);
        return source == null ? null : Terrain.small(source);
    }
}
