package dev.unifiedrenderer.integration;

/**
 * Halves a picture whose width or height is odd exactly as {@code glGenerateMipmap} of the NVIDIA driver does. Iris leaves this step
 * to the driver, and packs build their bloom on the result. Both were compared at 3,601 sizes.
 * <p>
 * The odd side takes three pixels, weighted by the area they cover. On an even side next to an odd one the driver rounds down a
 * position that lies exactly between two pixels, so the last bit of the interpolated value decides whether the result moves by a
 * whole pixel. That bit cannot be calculated here. It comes from the same triangle with the same coordinates in pixels.
 * <p>
 * Pictures of this mod start with the top row, those of OpenGL with the bottom row. So the triangle stands on its head.
 */
public final class OddMipShader {
    private OddMipShader() {}

    public static String vertex(boolean vulkan) {
        return """
                #version 450
                SAMPLER_LAYOUT uniform sampler2D parentMip;
                layout(location=0) out vec2 parentPosition;
                void main() {
                    vec2 corner = vec2((VERTEX << 1) & 2, VERTEX & 2);
                    gl_Position = vec4(corner.x * 2.0 - 1.0, 1.0 - corner.y * 2.0, 0.0, 1.0);
                    parentPosition = corner * vec2(textureSize(parentMip, 0));
                }
                """.replace("SAMPLER_LAYOUT", samplerLayout(vulkan)).replace("VERTEX", vulkan ? "gl_VertexIndex" : "gl_VertexID");
    }

    public static String fragment(boolean vulkan) {
        return """
                #version 450
                SAMPLER_LAYOUT uniform sampler2D parentMip;
                layout(location=0) in vec2 parentPosition;
                layout(location=0) out vec4 result;
                /** Two places to read, counted from the first pixel of OpenGL, and their weights. */
                vec4 axis(int extent, int p, float position) {
                    if ((extent & 1) == 0) return vec4(floor(position) / float(extent), 0.5 / float(extent), 1.0, 0.0);
                    if (extent == 1) return vec4(0.5, 0.5, 1.0, 0.0);
                    float begin = float(2 * p);
                    precise float shrink = float(extent) / float(extent >> 1);
                    precise float invShrink = float(extent >> 1) / float(extent);
                    precise float remainder = (shrink - 2.0) * invShrink;
                    precise float last = float(p + 1) * remainder;
                    precise float first = 1.0 - last;
                    return vec4((begin + 0.5 + invShrink / first) / float(extent),
                                 (begin + 2.5) / float(extent), first, last);
                }
                void main() {
                    ivec2 shape = textureSize(parentMip, 0);
                    ivec2 pixel = ivec2(gl_FragCoord.xy);
                    vec4 x = axis(shape.x, pixel.x, parentPosition.x);
                    vec4 y = axis(shape.y, max(1, shape.y >> 1) - 1 - pixel.y, parentPosition.y);
                    y.xy = 1.0 - y.xy;
                    vec4 a = textureLod(parentMip, vec2(x.x, y.x), 0.0);
                    vec4 b = textureLod(parentMip, vec2(x.y, y.x), 0.0);
                    vec4 c = textureLod(parentMip, vec2(x.x, y.y), 0.0);
                    vec4 d = textureLod(parentMip, vec2(x.y, y.y), 0.0);
                    precise vec4 low = a * x.z + b * x.w;
                    precise vec4 high = c * x.z + d * x.w;
                    precise vec4 blended = low * y.z + high * y.w;
                    result = blended;
                }
                """.replace("SAMPLER_LAYOUT", samplerLayout(vulkan));
    }

    private static String samplerLayout(boolean vulkan) {
        return vulkan ? "layout(set=0,binding=0)" : "layout(binding=0)";
    }
}
