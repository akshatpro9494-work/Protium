package dev.unifiedrenderer.shader.runtime;

import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.settings.Setting;

import java.util.regex.Pattern;

/**
 * Lets the ray tracing cores find the block that a reflection of the pack meets. The pack walks through its grid from block to
 * block; here the search is done with a ray through the same blocks, and everything that the pack does with the block it found
 * stays its own code. Where the ray cannot tell for sure, the pack walks as before. A pack that searches in another way than the
 * known one keeps its code.
 */
public final class TracedReflections {
    /** Whether the player's settings want it. */
    public static final boolean WANTED = RenderMode.feature("unifiedrenderer.tracedReflections") && Setting.RAY_TRACING.on();
    /** The structure's address and what leads from the camera's block to its origin. */
    public static final String STRUCTURE = "urRayStructure", OFFSET = "urRayOffset";

    private static final String EXTENSIONS = "#extension GL_EXT_ray_query : require\n#extension GL_EXT_ray_tracing : enable\n#extension GL_EXT_buffer_reference_uvec2 : enable\n";
    private static final Pattern SEARCH = Pattern.compile("vec4\\s+voxelRayTrace\\s*\\(\\s*vec3\\s+playerPos\\s*,\\s*vec3\\s+voxelPos\\s*,\\s*vec3\\s+rayDir\\s*,"
            + "\\s*float\\s+RVdotU\\s*,\\s*float\\s+RVdotS\\s*,\\s*float\\s+dither\\s*,\\s*out\\s+float\\s+traceLength\\s*\\)\\s*\\{");
    private static final Pattern FOUND = Pattern.compile("uint\\s+mat\\s*=\\s*texelFetch\\s*\\(\\s*wsr_sampler\\s*,\\s*ivec3\\s*\\(\\s*voxelPosRT0\\s*\\)\\s*,\\s*0\\s*\\)\\s*\\.r\\s*;\\s*if\\s*\\(\\s*mat\\s*>\\s*0u\\s*\\)\\s*\\{");
    /** Everything of the pack that the code before {@link #FOUND} relies on, without spaces. */
    private static final String[] KNOWN = {"vec3stepAxis=vec3(0.0);vec3stepDir=sign(rayDir);", "vec3voxelPosRT1=voxelPos*0.25;",
            "while(CheckInsideLodVoxelVolume(voxelPosRT1)){if(texelFetch(wsr_lod_sampler,ivec3(voxelPosRT1),0).r>0u){",
            "traceLength=4.0*dist1+dist0;", "vec3normal=-stepAxis*stepDir;", "getShadedReflection(ivec3(voxelPosRT0),playerPos,intersection,rayDir,normal,mat,dither)"};

    private static volatile boolean possible, used = true;

    private TracedReflections() {}

    /** Told once the graphics card's features are known. */
    public static void possible(boolean now) { possible = now; }
    /** Whether programs are made with it and blocks are collected for it. */
    public static boolean active() { return WANTED && possible; }
    /** Turns it off and on while the game runs: a ray without a structure leaves the search to the pack. */
    public static void use(boolean now) { used = now; }
    public static boolean used() { return used; }

    /** @param source a preprocessed fragment shader; comes back unchanged when it does not search or in an unknown way */
    public static String apply(String source) {
        var search = SEARCH.matcher(source);
        if (!search.find()) return source;
        int end = blockEnd(source, search.end() - 1);
        String body = source.substring(search.end(), end);
        String dense = body.replaceAll("//[^\\n]*|/\\*(?s:.*?)\\*/", "").replaceAll("\\s+", "");
        for (String known : KNOWN) if (!dense.contains(known)) return source;
        var found = FOUND.matcher(body);
        if (!found.find()) return source;
        String shade = body.substring(found.end() - 1, blockEnd(body, found.end() - 1) + 1);
        String before = afterVersion(source.substring(0, search.start()), EXTENSIONS) + "uniform ivec2 " + STRUCTURE + ";\nuniform ivec3 " + OFFSET + ";\n" + CELL;
        if (Boolean.getBoolean("unifiedrenderer.tracedReflections.compare"))
            return compared(before, source.substring(search.start(), search.end()), TRACE.replace("@SHADE@", shade), body, source.substring(end + 1));
        return before + source.substring(search.start(), search.end())
                + TRACE.replace("@SHADE@", shade) + source.substring(search.end());
    }

    /** Test only: both ways, and a loud color wherever they find another place, or for the reason why the ray gave up. */
    private static String compared(String before, String head, String trace, String body, String after) {
        String call = "(playerPos, voxelPos, rayDir, RVdotU, RVdotS, dither, ";
        String told = trace.replace("if (mat == 0u) break;", "if (mat == 0u) { traceLength = -2.0; return vec4(0.0); }")
                .replace("if (urGroup < 3) break;", "if (urGroup < 3) { traceLength = -3.0; return vec4(0.0); }");
        return before + head.replace("voxelRayTrace", "urTraced") + told + "traceLength = texelFetch(wsr_sampler, ivec3(voxelPos), 0).r == 0u ? -4.0 : -1.0; return vec4(0.0); }\n"
                + head.replace("voxelRayTrace", "urWalked") + body + "}\n" + head
                + "float traced; vec4 a = urTraced" + call + "traced); vec4 b = urWalked" + call + "traceLength);"
                // The camera or the start is inside of a block; a block that is missing in the grid; a hole; anything else.
                + " if (traced < 0.0) return vec4(traced == -1.0 ? vec3(0.0, 0.0, 40.0) : traced == -2.0 ? vec3(0.0, 40.0, 0.0) : traced == -3.0 ? vec3(0.0, 40.0, 40.0) : vec3(40.0, 40.0, 0.0), 1.0);"
                + " return abs(traced - traceLength) > 0.01 ? vec4(80.0, 0.0, traced > traceLength ? 80.0 : 0.0, 1.0) : b; }\n" + after;
    }

    private static String afterVersion(String source, String lines) {
        if (!source.stripLeading().startsWith("#version")) return lines + source;
        int at = source.indexOf('\n', source.indexOf("#version")) + 1;
        return source.substring(0, at) + lines + source.substring(at);
    }

    /** The place of the bracket that closes the one at {@code open}. */
    private static int blockEnd(String source, int open) {
        int depth = 0;
        for (int at = open; at < source.length(); at++) {
            char next = source.charAt(at);
            if (next == '{') depth++;
            else if (next == '}' && --depth == 0) return at;
        }
        throw new IllegalArgumentException("A block of the shader does not end");
    }

    /** The cell of the grid behind a face, from the axis that it lies across and the distance at which the ray meets it. */
    private static final String CELL = """
            ivec3 urCellBehind(vec3 voxelPos, vec3 rayDir, int axis, float t, out float exact) {
                vec3 at = voxelPos + t * rayDir;
                float plane = round(at[axis]);
                exact = (plane - voxelPos[axis]) / rayDir[axis];
                ivec3 cell = ivec3(floor(voxelPos + exact * rayDir));
                cell[axis] = int(plane) - (rayDir[axis] > 0.0 ? 0 : 1);
                return cell;
            }
            bool urOutside(ivec3 cell) { return any(lessThan(cell, ivec3(0))) || any(greaterThanEqual(cell, sceneVoxelVolumeSize)); }
            """;
    private static final String TRACE = """

                // The pack looks into the cell from which it starts, and its walk starts a little further back. Far surfaces can start inside of their own block.
                // In the lowest layer of the grid blocks can lie one too high: the pack moves snow down by one, and rounding brings it back.
                if (urRayStructure != ivec2(0) && voxelPos.y >= 1.0 && (texelFetch(wsr_sampler, ivec3(voxelPos), 0).r | texelFetch(wsr_sampler, ivec3(voxelPos - 0.001 * rayDir), 0).r) == 0u && all(notEqual(rayDir, vec3(0.0)))) {
                    vec3 stepDir = sign(rayDir), urInverse = 1.0 / rayDir, urAhead = max(stepDir, vec3(0.0));
                    vec3 urLeave = (max(urAhead * vec3(sceneVoxelVolumeSize), vec3(0.0, 1.0, 0.0)) - voxelPos) * urInverse;
                    float urEnd = min(min(urLeave.x, urLeave.y), urLeave.z), urFrom = 0.0, dist1 = 0.0;
                    vec3 urStart = voxelPos + vec3(urRayOffset - sceneVoxelVolumeSize / 2);
                    bool urDown = rayDir.y < 0.0 && urEnd == urLeave.y;
                    rayQueryEXT urRay;
                    for (int urTry = 0; urTry < 64; urTry++) {
                        float urExact;
                        rayQueryInitializeEXT(urRay, accelerationStructureEXT(uvec2(urRayStructure)), 0u, 255u, urStart, urFrom, rayDir, urEnd);
                        while (rayQueryProceedEXT(urRay)) {
                            ivec3 urCell = urCellBehind(voxelPos, rayDir, rayQueryGetIntersectionGeometryIndexEXT(urRay, false) % 3, rayQueryGetIntersectionTEXT(urRay, false), urExact);
                            if (!urOutside(urCell) && texelFetch(wsr_sampler, urCell, 0).r > 0u) rayQueryConfirmIntersectionEXT(urRay);
                        }
                        if (rayQueryGetIntersectionTypeEXT(urRay, true) == 0u) {
                            if (urDown) break;
                            traceLength = 999999.0;
                            return vec4(0.0);
                        }
                        int urGroup = rayQueryGetIntersectionGeometryIndexEXT(urRay, true);
                        ivec3 urCell = urCellBehind(voxelPos, rayDir, urGroup % 3, rayQueryGetIntersectionTEXT(urRay, true), urExact);
                        if (urOutside(urCell)) {
                            if (urDown) break;
                            traceLength = 999999.0;
                            return vec4(0.0);
                        }
                        uint mat = texelFetch(wsr_sampler, urCell, 0).r;
                        // The pack left out a block that it should have. What is behind may have no face towards it, so the pack looks itself.
                        if (mat == 0u) break;
                        vec3 stepAxis = vec3(equal(ivec3(0, 1, 2), ivec3(urGroup % 3))), voxelPosRT0 = vec3(urCell) + 0.5;
                        float dist0 = urExact + 0.001;
                        @SHADE@
                        // The ray goes through a hole in the block.
                        if (urGroup < 3) break;
                        vec3 urNext = (vec3(urCell) + urAhead - voxelPos) * urInverse;
                        urFrom = min(min(min(urNext.x, urNext.y), urNext.z) - 0.0005, urEnd);
                    }
                }
            """;
}
