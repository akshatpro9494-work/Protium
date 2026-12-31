package dev.unifiedrenderer.integration.features.look;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.unifiedrenderer.integration.mixin.features.GuiGraphicsAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.resources.Identifier;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;

/**
 * Windows, buttons, sliders and text fields as glass, over a copy of the picture behind them that is only made while there is glass.
 * The light one is clear like a drop and bends what is behind its rim, the dark one is frosted smoke with a fine bright edge.
 */
public final class Glass {
    private static final Identifier SHADER = Identifier.fromNamespaceAndPath("protium", "glass");
    private static final RenderPipeline LIGHT = pipeline("glass_light", false), DARK = pipeline("glass_dark", true);
    private static final int WHITE = 0xFFFFFFFF;
    /** How much of its own color the glass has, from 0 to 255. */
    private static final int NORMAL = 70, STANDS_OUT = 150, OFF = 25, FIELD = 120;

    /** What the glass shows, and the picture while the game blurs it only for the glass. */
    private static GpuTexture copy, spare;
    private static GpuTextureView view;
    private static boolean wanted, dark;
    /** Whether the game blurs the whole picture behind this screen. */
    static boolean menu;

    private Glass() {}

    private static RenderPipeline pipeline(String name, boolean dark) {
        var builder = RenderPipeline.builder().withLocation(Identifier.fromNamespaceAndPath("protium", name))
                .withVertexShader(SHADER).withFragmentShader(SHADER)
                .withBindGroupLayout(BindGroupLayouts.PROJECTION).withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS).withBindGroupLayout(BindGroupLayouts.SAMPLER0)
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP).withPrimitiveTopology(PrimitiveTopology.QUADS);
        if (dark) builder.withShaderDefine("DARK");
        return builder.build();
    }

    /** @return false for parts that are no glass */
    static boolean draw(GuiGraphicsExtractor graphics, String part, int x, int y, int width, int height, int color, boolean dark, ScreenRectangle scissor) {
        boolean field = part.startsWith("text_field");
        if (!field && !part.startsWith("button") && !part.startsWith("slider")) return false;
        int strength = part.endsWith("disabled") ? OFF : part.endsWith("highlighted") ? STANDS_OUT : field ? FIELD : part.startsWith("slider_handle") ? STANDS_OUT - 30 : NORMAL;
        add(graphics, x, y, width, height, strength << 16 | strength | color & 0xFF000000, dark, scissor);
        return true;
    }

    /** The glass of a whole window. */
    static void pane(GuiGraphicsExtractor graphics, int x, int y, int width, int height, boolean dark, ScreenRectangle scissor) { add(graphics, x, y, width, height, 0xFF00FF00, dark, scissor); }

    /** @param color red is how much it stands out, and green says that it is a window */
    private static void add(GuiGraphicsExtractor graphics, int x, int y, int width, int height, int color, boolean dark, ScreenRectangle scissor) {
        resize(Minecraft.getInstance().gameRenderer.mainRenderTarget());
        wanted = true;
        Glass.dark = dark;
        var pose = new Matrix3x2f(graphics.pose());
        var bounds = new ScreenRectangle(x, y, width, height).transformMaxBounds(pose);
        var setup = TextureSetup.singleTexture(view, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        ((GuiGraphicsAccess) graphics).unifiedRenderer$elements().addGuiElement(new Pane(dark ? DARK : LIGHT, pose, x, y, width, height, color,
                setup, scissor, scissor == null ? bounds : scissor.intersection(bounds)));
    }

    private static void resize(RenderTarget target) {
        if (copy != null && copy.getWidth(0) == target.width && copy.getHeight(0) == target.height) return;
        if (copy != null) {
            view.close();
            copy.close();
            spare.close();
        }
        var device = RenderSystem.getDevice();
        copy = device.createTexture("Protium glass", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, target.getColorTexture().getFormat(), target.width, target.height, 1, 1);
        spare = device.createTexture("Protium glass spare", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC, target.getColorTexture().getFormat(), target.width, target.height, 1, 1);
        view = device.createTextureView(copy);
    }

    /** Before anything of the interface is drawn: a window has the world behind it, which only the dark glass blurs. */
    public static void world() {
        if (!wanted || menu) return;
        wanted = false;
        var game = Minecraft.getInstance().gameRenderer;
        var picture = game.mainRenderTarget().getColorTexture();
        if (!dark) copy(picture, copy);
        else {
            copy(picture, spare);
            game.processBlurEffect();
            copy(picture, copy);
            copy(spare, picture);
        }
    }

    /** Around the game's own blur behind a menu. */
    public static void menu(boolean blurred) {
        if (!wanted || !menu || blurred != dark) return;
        wanted = false;
        copy(Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture(), copy);
    }

    private static void copy(GpuTexture from, GpuTexture to) {
        int width = from.getWidth(0), height = from.getHeight(0);
        // Another size is the first frame of another window, and the next one has it right.
        if (to.getWidth(0) == width && to.getHeight(0) == height) RenderSystem.getDevice().createCommandEncoder().copyTextureToTexture(from, to, 0, 0, 0, 0, 0, width, height);
    }

    private record Pane(RenderPipeline drawn, Matrix3x2fc pose, int x, int y, int width, int height, int color, TextureSetup textureSetup, ScreenRectangle scissorArea, ScreenRectangle bounds) implements GuiElementRenderState { @Override public net.minecraft.client.gui.GuiPipeline pipeline() { return net.minecraft.client.gui.GuiPipeline.of(() -> drawn); }
        @Override public void buildVertices(VertexConsumer vertices) {
            corner(vertices, 0, 0);
            corner(vertices, 0, 1);
            corner(vertices, 1, 1);
            corner(vertices, 1, 0);
        }

        /** With its place from the middle and the size of the pane. */
        private void corner(VertexConsumer vertices, int right, int down) {
            vertices.addVertexWith2DPose(pose, x + right * width, y + down * height).setColor(color).setUv((right - .5f) * width, (down - .5f) * height).setUv2(width, height);
        }
    }

    /** The source of its shaders, null for every other. */
    public static String source(Identifier id, ShaderType type) { return !id.equals(SHADER) ? null : type == ShaderType.VERTEX ? VERTEX : FRAGMENT; }

    private static final String VERTEX = """
            #version 330
            #extension GL_ARB_separate_shader_objects : require
            layout(std140) uniform DynamicTransforms {
                mat4 ModelViewMat;
                mat4 TextureMat;
                vec4 ColorModulator;
                vec3 ModelOffset;
            };
            layout(std140) uniform Projection {
                mat4 ProjMat;
            };
            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in vec2 UV0;
            layout(location = 3) in ivec2 UV2;
            layout(location = 0) out vec4 tone;
            layout(location = 1) out vec2 place;
            layout(location = 2) flat out vec2 size;
            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                tone = Color;
                place = UV0;
                size = vec2(UV2);
            }
            """;

    private static final String FRAGMENT = """
            #version 330
            #extension GL_ARB_separate_shader_objects : require
            uniform sampler2D Sampler0;
            layout(location = 0) in vec4 tone;
            layout(location = 1) in vec2 place;
            layout(location = 2) flat in vec2 size;
            layout(location = 0) out vec4 fragColor;

            // How far inside the pane with round corners.
            float inside(vec2 at, float corner) {
                vec2 away = abs(at) - size * 0.5 + corner;
                return corner - length(max(away, 0.0)) - min(max(away.x, away.y), 0.0);
            }

            // A little soft, with the colors apart where the glass is steep, as in a drop.
            vec3 through(vec2 at, vec2 bend, float soft, vec2 whole) {
                vec3 result = vec3(0.0);
                float sum = 0.0;
                for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) {
                    float weight = exp(-float(x * x + y * y) * 0.3);
                    vec2 from = at + vec2(x, y) * soft;
                    result.r += texture(Sampler0, (from - bend * 0.96) / whole).r * weight;
                    result.g += texture(Sampler0, (from - bend) / whole).g * weight;
                    result.b += texture(Sampler0, (from - bend * 1.04) / whole).b * weight;
                    sum += weight;
                }
                return result / sum;
            }

            void main() {
                bool window = tone.g > 0.5;
                float small = min(size.x, size.y) * 0.5;
            #ifdef DARK
                float corner = min(window ? 7.0 : 6.0, small), width = 5.0, strength = 4.0;
            #else
                float corner = min(10.0, small), width = window ? 10.0 : min(7.0, small), strength = window ? 22.0 : 12.0;
            #endif
                float deep = inside(place, corner), pixel = fwidth(place.x);
                float shape = clamp(deep / pixel + 0.5, 0.0, 1.0);
                if (shape <= 0.0) discard;
                const vec2 STEP = vec2(0.5, 0.0);
                vec2 outwards = vec2(inside(place - STEP.xy, corner) - inside(place + STEP.xy, corner), inside(place - STEP.yx, corner) - inside(place + STEP.yx, corner));
                // The rim is round, so it bends the more the closer it is to the edge.
                float slope = 1.0 - clamp(deep / width, 0.0, 1.0), round = 1.0 - sqrt(max(1.0 - slope * slope, 0.0));
                // The picture has its first row at the bottom of the screen where the fragment has it.
                vec2 bend = outwards * vec2(1.0, UP) * round * strength / pixel;
                vec2 whole = vec2(textureSize(Sampler0, 0));
                // Light falls in from the upper left and leaves at the lower right.
                float shine = max(dot(outwards, normalize(vec2(-0.6, -1.0))), 0.0) + 0.45 * max(dot(outwards, normalize(vec2(0.6, 1.0))), 0.0);
                float edge = smoothstep(1.3, 0.5, deep);
            #ifdef DARK
                vec3 behind = through(gl_FragCoord.xy, bend, 0.5 / pixel, whole);
                vec3 color = mix(behind * 0.7, vec3(0.055, 0.06, 0.08), window ? 0.55 : 0.4) + tone.r * 0.15;
                color += 0.035 * (0.5 - place.y / size.y) + edge * (0.13 + 0.22 * shine);
            #else
                vec3 behind = through(gl_FragCoord.xy, bend, (window ? 0.45 : 0.6) / pixel, whole);
                float light = dot(behind, vec3(0.299, 0.587, 0.114));
                // Richer colors, and never so bright that white text gets lost on it.
                vec3 color = max(mix(vec3(light), behind, 1.2), 0.0) * min(1.0, 0.55 / max(light, 0.001)) * (window ? 0.86 : 0.95) + tone.r * 0.17 + 0.025;
                color += edge * (0.10 + 0.55 * shine) + 0.10 * round * shine - 0.07 * round * (1.0 - shine);
            #endif
                fragColor = vec4(clamp(color, 0.0, 1.0), shape * tone.a);
            }
            """.replace("UP", "-1.0");
}
