package dev.unifiedrenderer.compiler;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Turns the translated terrain vertex shader of a pack into a mesh shader. The pack's code stays as it is: its inputs become
 * variables that are read from the terrain buffer, and its {@code main} runs once for each corner of a cluster.
 *
 * <p>Set 1 belongs to the renderer: terrain vertices, section rows, draws, the view and {@link #depthReduction the farthest depths}.
 * A draw has four words: first quad, quads, row and the place of its first box. A box lies behind the quads of its layer; the
 * two bytes after it say whether the shader may move the cluster (lowest bit) and in which frame it was last seen.
 */
public final class TerrainMeshShader {
    /** Quads that a mesh shader draws at once: 32 corners, one bundle of threads. More take much longer with the outputs of a pack. */
    public static final int CLUSTER_QUADS = 8;
    /** Clusters that a task shader looks at. */
    public static final int TASK_CLUSTERS = 32, COMMAND_QUADS = CLUSTER_QUADS * TASK_CLUSTERS, COMMAND_WORDS = 4, BOX_BYTES = 8;
    public static final int SET = 1, QUADS = 0, ROWS = 1, COMMANDS = 2, VIEW = 3, FARTHEST = 4, BINDINGS = 5;
    /** The view: clip matrix, size of the picture, room for moving corners, this frame and the one before as 15-bit numbers. */
    public static final int VIEW_BYTES = 64 + 5 * Integer.BYTES;
    /**
     * What a task shader passes on: everything; what was seen in the last frame; what is seen now but was not then, which also
     * notes what is seen; or what is seen now.
     */
    public static final int ALL = 0, SEEN_BEFORE = 1, NEWLY_SEEN = 2, SEEN = 3;
    /** Pixels along the side of the smallest square with a farthest depth, and sizes of squares, each twice the last. */
    private static final int SQUARE = 8, LEVELS = 4;

    /** Goes from the task to the mesh shader. */
    public static final String PAYLOAD = fill("""
            struct TerrainTask{uint firstQuad,quads,row;uint clusters[%d];};
            taskPayloadSharedEXT TerrainTask terrainTask;
            """, TASK_CLUSTERS);

    private static final Pattern INPUT = Pattern.compile("(?m)^layout\\(location=\\d+\\) in (.*);$"),
            OUTPUT = Pattern.compile("(?m)^layout\\(location=(\\d+)\\) ((?:centroid )?)(flat|smooth|noperspective|) ?out (\\w+) (\\w+);$"),
            MAIN = Pattern.compile("\\bvoid main\\(\\)\\{"), VERSION = Pattern.compile("(?m)^#version.*$");

    private TerrainMeshShader() {}

    /** Puts numbers into a source. Without a language: Persian and Arabic have digits of their own, which no compiler reads. */
    public static String fill(String source, Object... numbers) { return String.format(Locale.ROOT, source, numbers); }

    public static String mesh(String vertex, List<LegacyShaderTranslator.InterfaceVariable> inputs) {
        String corners = "terrainCorners", source = INPUT.matcher(vertex).replaceAll("$1;");
        var results = new StringBuilder();
        var outputs = OUTPUT.matcher(source);
        var plain = new StringBuilder();
        while (outputs.find()) {
            String name = outputs.group(5);
            results.append(corners).append('_').append(name).append("[gl_LocalInvocationIndex]=").append(name).append(";\n");
            outputs.appendReplacement(plain, "$4 $5;\nlayout(location=$1) $2$3 out $4 " + corners + "_$5[];");
        }
        source = outputs.appendTail(plain).toString();
        if (source.contains("gl_InstanceIndex") || Pattern.compile("(?m)^layout\\(location=\\d+\\)[^;]* out \\w+ \\w+;").matcher(source).find())
            throw new IllegalArgumentException("The terrain shader has an interface that a mesh shader cannot give");
        source = source.replaceAll("\\bgl_Position\\b", "terrainCorner").replaceAll("\\bgl_VertexIndex\\b", "terrainIndex");
        source = MAIN.matcher(source).replaceFirst("void terrainMain(){");
        var version = VERSION.matcher(source);
        if (!version.find()) throw new IllegalArgumentException("The terrain shader names no version");
        var fetch = new StringBuilder();
        for (var input : inputs) fetch.append(input.name()).append('=').append(read(input.name())).append(";\n");
        String header = fill("""
                #version 460
                #extension GL_EXT_mesh_shader : require
                layout(local_size_x=%d) in;
                layout(triangles,max_vertices=%d,max_primitives=%d) out;
                layout(std430,set=%d,binding=%d) readonly buffer TerrainQuads{uvec4 terrainWords[];};
                layout(std430,set=%d,binding=%d) readonly buffer TerrainRows{float terrainRows[];};
                vec4 terrainCorner;int terrainIndex;
                """, CLUSTER_QUADS * 4, CLUSTER_QUADS * 4, CLUSTER_QUADS * 2, SET, QUADS, SET, ROWS) + PAYLOAD;
        // The corners of a quad and of its two triangles come in the order of the index buffer.
        String main = fill("""

                #line 1 2147483646
                void main(){
                uint cluster=terrainTask.clusters[gl_WorkGroupID.x],quads=min(%dU,terrainTask.quads-cluster*%dU);
                SetMeshOutputsEXT(quads*4u,quads*2u);
                uint i=gl_LocalInvocationIndex;
                if(i<quads*2u)gl_PrimitiveTriangleIndicesEXT[i]=(i>>1)*4u+((i&1u)==0u?uvec3(0,1,2):uvec3(2,3,0));
                if(i>=quads*4u)return;
                terrainIndex=int((terrainTask.firstQuad+cluster*%dU)*4u+i);
                uvec4 a=terrainWords[terrainIndex*2],b=terrainWords[terrainIndex*2+1];
                uint row=terrainTask.row*9u;
                """, CLUSTER_QUADS, CLUSTER_QUADS, CLUSTER_QUADS).replace("U", "u") + fetch
                + "terrainMain();\ngl_MeshVerticesEXT[i].gl_Position=terrainCorner;\n" + results + "}\n";
        return header + source.substring(0, version.start()) + source.substring(version.end()) + main;
    }

    /** What {@code ResidentTerrain.attributes} gives a vertex shader, from the words a and b of the vertex and its section row. */
    private static String read(String input) {
        return switch (input) {
            case LegacyShaderTranslator.TERRAIN_POSITION -> "a.xy";
            case "urTranslator_color" -> "unpackUnorm4x8(a.z)";
            case LegacyShaderTranslator.TERRAIN_DATA -> "uvec4(a.w,b.xyz)";
            case LegacyShaderTranslator.TERRAIN_BLOCK -> "b.w";
            case LegacyShaderTranslator.REGION_OFFSET -> "vec3(terrainRows[row],terrainRows[row+1u],terrainRows[row+2u])";
            case LegacyShaderTranslator.SECTION_OFFSET -> "vec3(terrainRows[row+3u],terrainRows[row+4u],terrainRows[row+5u])";
            case "mc_chunkFade" -> "terrainRows[row+6u]";
            case LegacyShaderTranslator.TEXTURE_SHRINK -> "vec2(terrainRows[row+7u],terrainRows[row+8u])";
            default -> throw new IllegalArgumentException("Unknown terrain vertex input " + input);
        };
    }

    /**
     * What a task shader needs to know about the renderer it belongs to.
     *
     * @param quads     in a cluster
     * @param interfaces declares terrainWords, terrainCommands, farthest, size, room, frame, lastFrame, firstCommand and mode
     * @param clip      the matrix from a place relative to the camera to the picture
     * @param place     the origin of the section with this {@code row}, relative to the camera
     * @param near      the depth of the corner {@code p}, 1 at the camera and 0 far away, never too small
     */
    public record Host(int quads, String interfaces, String clip, String place, String near) {}

    /** Passes on the clusters of a draw that can be seen, in their order. */
    public static String task() {
        return task(new Host(CLUSTER_QUADS, fill("""
                layout(std430,set=%d,binding=%d) buffer TerrainWords{uint terrainWords[];};
                layout(std430,set=%d,binding=%d) readonly buffer TerrainRows{float terrainRows[];};
                layout(std430,set=%d,binding=%d) readonly buffer TerrainCommands{uvec4 terrainCommands[];};
                layout(std430,set=%d,binding=%d) readonly buffer TerrainView{mat4 clip;ivec2 size;float room;uint frame,lastFrame;};
                layout(std430,set=%d,binding=%d) readonly buffer TerrainFarthest{float farthest[];};
                layout(push_constant) uniform TerrainPush{uint firstCommand,mode;};
                """, SET, QUADS, SET, ROWS, SET, COMMANDS, SET, VIEW, SET, FARTHEST), "clip",
                "vec3(terrainRows[row*9u],terrainRows[row*9u+1u],terrainRows[row*9u+2u])+vec3(terrainRows[row*9u+3u],terrainRows[row*9u+4u],terrainRows[row*9u+5u])",
                "((p.w-p.z)*0.5+0.00002)/p.w"));
    }

    /** The same for any renderer that keeps the boxes of its clusters like this one. */
    public static String task(Host host) {
        return fill("""
                #version 460
                #extension GL_EXT_mesh_shader : require
                layout(local_size_x=%d) in;
                """, TASK_CLUSTERS) + host.interfaces() + PAYLOAD + fill("""
                shared uint shown;
                mat4 toPicture;

                // Whether the box may be on the screen and, with depths, not behind what is drawn already.
                bool visible(vec3 low,vec3 high,bool depths){
                    vec2 from=vec2(1e9),to=vec2(-1e9);float near=0.0;bool behind=true,through=false;
                    vec3 size3=high-low;vec4 start4=toPicture*vec4(low,1.0),x=toPicture[0]*size3.x,y=toPicture[1]*size3.y,z=toPicture[2]*size3.z;
                    for(int i=0;i<8;i++){
                        vec4 p=start4+x*float(i&1)+y*float(i>>1&1)+z*float(i>>2);
                        if(p.w<0.06){through=true;continue;}
                        behind=false;vec2 at=p.xy/p.w;from=min(from,at);to=max(to,at);
                        near=max(near,NEAR);
                    }
                    if(behind)return false;
                    if(through)return true;
                    // The picture is shifted by less than a pixel for smooth edges.
                    vec2 pixels=vec2(size);from=(from*0.5+0.5)*pixels-1.0;to=(to*0.5+0.5)*pixels+1.0;
                    if(any(lessThan(to,vec2(0.0)))||any(greaterThan(from,pixels)))return false;
                    if(!depths)return true;
                    ivec2 a=ivec2(clamp(from,vec2(0.0),pixels-1.0))/%d,b=ivec2(clamp(to,vec2(0.0),pixels-1.0))/%d,cells=(size+%d)/%d;
                    int start=0;
                    for(int level=0;level<%d;level++){
                        if(all(lessThanEqual(b-a,ivec2(1)))){
                            float far=min(min(farthest[start+a.y*cells.x+a.x],farthest[start+a.y*cells.x+b.x]),
                                min(farthest[start+b.y*cells.x+a.x],farthest[start+b.y*cells.x+b.x]));
                            return near>=far;
                        }
                        start+=cells.x*cells.y;cells=(cells+1)/2;a/=2;b/=2;
                    }
                    return true;
                }

                void main(){
                    uvec4 command=terrainCommands[firstCommand+gl_WorkGroupID.x];
                    uint i=gl_LocalInvocationIndex,clusters=(command.y+%du)/%du;
                    if(i==0u)shown=0u;
                    toPicture=CLIP;
                    barrier();
                    if(i<clusters){
                        bool show=true;
                        if(mode!=%du){
                            uint box=(command.w+i)*2u,first=terrainWords[box],second=terrainWords[box+1u],row=command.z;
                            vec3 place=PLACE-8.0;
                            float around=(second>>16&1u)!=0u?room:0.0;
                            vec3 low=vec3(first&255u,first>>8&255u,first>>16&255u)*0.125+place-around,high=vec3(first>>24,second&255u,second>>8&255u)*0.125+place+around;
                            bool before=(second>>17)==lastFrame;
                            if(mode==%du)show=before&&visible(low,high,false);
                            else{
                                show=visible(low,high,true);
                                if(mode==%du){
                                    if(show)terrainWords[box+1u]=second&131071u|frame<<17;
                                    show=show&&!before;
                                }
                            }
                        }
                        if(show)atomicOr(shown,1u<<i);
                    }
                    barrier();
                    if(i==0u){terrainTask.firstQuad=command.x;terrainTask.quads=command.y;terrainTask.row=command.z;}
                    if((shown>>i&1u)!=0u)terrainTask.clusters[bitCount(shown&((1u<<i)-1u))]=i;
                    EmitMeshTasksEXT(bitCount(shown),1,1);
                }
                """, SQUARE, SQUARE, SQUARE - 1, SQUARE, LEVELS, host.quads() - 1, host.quads(), ALL, SEEN_BEFORE, NEWLY_SEEN)
                .replace("CLIP", host.clip()).replace("PLACE", host.place()).replace("NEAR", host.near());
    }

    /** Numbers in the buffer of farthest depths for a picture of this size. */
    public static int depths(int width, int height) {
        int result = 0, w = (width + SQUARE - 1) / SQUARE, h = (height + SQUARE - 1) / SQUARE;
        for (int level = 0; level < LEVELS; level++, w = (w + 1) / 2, h = (h + 1) / 2) result += w * h;
        return result;
    }

    /** Thread groups of {@link #depthReduction}: each finds all levels of its part of the picture. */
    public static int[] groups(int width, int height) {
        int side = SQUARE << LEVELS - 1;
        return new int[]{(width + side - 1) / side, (height + side - 1) / side};
    }

    /**
     * Finds the farthest depth of each square of the picture, all sizes at once, from the depth image (binding 0) into one
     * buffer (binding 1). Pushed: the size of the picture. Near is 1 and far is 0. A box larger than two of the largest squares
     * counts as visible, so no larger ones are needed.
     */
    public static String depthReduction() {
        return fill("""
                #version 460
                layout(local_size_x=%d,local_size_y=%d) in;
                layout(set=0,binding=0) uniform sampler2D depth;
                layout(std430,set=0,binding=1) writeonly buffer TerrainFarthest{float farthest[];};
                layout(push_constant) uniform Push{ivec2 size;};
                const int SIDE=%d,LEVELS=%d;
                shared float squares[SIDE][SIDE];
                void main(){
                    ivec2 at=ivec2(gl_LocalInvocationID.xy),group=ivec2(gl_WorkGroupID.xy),cells=(size+%d)/%d,cell=group*SIDE+at;
                    float far=1.0;
                    if(all(lessThan(cell,cells))){
                        for(int y=0;y<%d;y+=2)for(int x=0;x<%d;x+=2){
                            vec4 four=textureGather(depth,vec2(min(cell*%d+ivec2(x,y)+1,size))/vec2(size));
                            far=min(far,min(min(four.x,four.y),min(four.z,four.w)));
                        }
                        farthest[cell.y*cells.x+cell.x]=far;
                    }
                    squares[at.y][at.x]=far;
                    int start=0,side=SIDE;
                    for(int level=1;level<LEVELS;level++){
                        start+=cells.x*cells.y;cells=(cells+1)/2;side/=2;
                        barrier();
                        // Each square takes the place of the first of the four it consists of; the threads of the others are done.
                        int step=1<<level,half_=step/2;
                        if((at.x&step-1)!=0||(at.y&step-1)!=0)continue;
                        far=min(min(squares[at.y][at.x],squares[at.y][at.x+half_]),min(squares[at.y+half_][at.x],squares[at.y+half_][at.x+half_]));
                        squares[at.y][at.x]=far;
                        cell=group*side+(at>>level);
                        if(all(lessThan(cell,cells)))farthest[start+cell.y*cells.x+cell.x]=far;
                    }
                }
                """, 1 << LEVELS - 1, 1 << LEVELS - 1, 1 << LEVELS - 1, LEVELS, SQUARE - 1, SQUARE, SQUARE, SQUARE, SQUARE);
    }
}
