package dev.unifiedrenderer.compiler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Bounded structural translation of preprocessed vertex/fragment GLSL with explicit fullscreen or scene entry points.
 * It does not implement a renderer, bind resources, or establish visual equivalence.
 * Expressions/functions are retained; unsupported resource/interface syntax fails closed.
 */
public final class LegacyShaderTranslator {
    /** Diagnostic: rasterize in GL framebuffer orientation (no clip-Y flip); render targets are then stored bottom-up. */
    public static final boolean GL_RASTER_ORIENTATION = Boolean.getBoolean("unifiedrenderer.glRasterOrientation");

    public enum Stage { VERTEX, FRAGMENT, COMPUTE }
    public enum SceneTarget { PACK_GBUFFERS, SHADOW_MAP }
    public record Limits(int maxSourceCharacters, int maxTokens, int maxDeclarations,
                         int maxUniformBytes, int maxArrayLength, int maxLocations) {
        public static Limits defaults() { return new Limits(8 << 20, 1_000_000, 2048, 64 << 10, 4096, 128); }
        public Limits {
            if (maxSourceCharacters < 1 || maxTokens < 1 || maxDeclarations < 1 || maxUniformBytes < 16
                    || maxArrayLength < 1 || maxLocations < 1) throw new IllegalArgumentException("Invalid translation limits");
        }
    }
    /** The caller supplies an explicit fragment output-location to pack-attachment mapping. */
    public record Options(int descriptorSet, int uniformBinding, int firstSamplerBinding,
                          int firstVaryingLocation, int firstAttributeLocation, List<Integer> renderTargets,
                          Map<String,String> exactImageFormats, boolean allowStorageResources, boolean reversedDepthReads) {
        public Options(int set,int uniform,int sampler,int varying,int attribute,List<Integer> targets){this(set,uniform,sampler,varying,attribute,targets,Map.of(),false);}
        public Options(int set,int uniform,int sampler,int varying,int attribute,List<Integer> targets,Map<String,String> formats){this(set,uniform,sampler,varying,attribute,targets,formats,true);}
        public Options(int set,int uniform,int sampler,int varying,int attribute,List<Integer> targets,
                       Map<String,String> formats, boolean storage) {
            this(set,uniform,sampler,varying,attribute,targets,formats,storage,false);
        }
        public Options {
            if (descriptorSet < 0 || descriptorSet > 31 || uniformBinding < 0 || firstSamplerBinding < 0
                    || uniformBinding > 65535 || firstSamplerBinding > 65535 || firstVaryingLocation < 0
                    || firstAttributeLocation < 0) throw new IllegalArgumentException("Invalid binding/location options");
            renderTargets = List.copyOf(renderTargets);exactImageFormats=Map.copyOf(exactImageFormats);
            if (renderTargets.size() > 32 || renderTargets.stream().anyMatch(value -> value < 0 || value > 31)
                    || new TreeSet<>(renderTargets).size() != renderTargets.size()) {
                throw new IllegalArgumentException("Render-target mapping must contain unique attachment indices 0..31");
            }
        }
    }
    /** Explicit caller-supplied lowering of renderer-injected scene values. Types only: no native binding or value/default is inferred. */
    public record SceneInterface(Map<String,String> vertexAttributes,Map<String,String> vertexUniforms,Map<String,String> fragmentUniforms){
        public SceneInterface{
            vertexAttributes=sceneInterfaceMap(vertexAttributes);vertexUniforms=sceneInterfaceMap(vertexUniforms);fragmentUniforms=sceneInterfaceMap(fragmentUniforms);
            if(vertexAttributes.keySet().stream().anyMatch(vertexUniforms::containsKey))throw new IllegalArgumentException("Scene value cannot be both a vertex attribute and a uniform");
        }
        public static SceneInterface empty(){return new SceneInterface(Map.of(),Map.of(),Map.of());}
    }
    private static Map<String,String> sceneInterfaceMap(Map<String,String> values){
        Objects.requireNonNull(values,"scene interface types");if(values.size()>64)throw new IllegalArgumentException("Scene interface declaration budget exceeded");
        var result=new TreeMap<String,String>();
        for(var entry:values.entrySet()){
            String name=Objects.requireNonNull(entry.getKey()),value=Objects.requireNonNull(entry.getValue());
            if(name.length()>128||!name.matches("[A-Za-z_][A-Za-z_0-9]*")||name.startsWith("gl_")||name.startsWith(PREFIX))throw new IllegalArgumentException("Invalid/reserved explicit scene interface name");
            if(!value.matches("float|int|uint|bool|[biu]?vec[234]|mat[234](?:x[234])?"))throw new IllegalArgumentException("Explicit scene interface must be a bounded numeric scalar/vector/matrix type");
            result.put(name,value);
        }
        return Collections.unmodifiableMap(result);
    }
    /** arrayLength=0 means non-array. Matrices are 32-bit and column-major. */
    public record ValueType(String glslType, int arrayLength, int rows, int columns, boolean integral, boolean opaque) {}
    public record UniformMember(String name, ValueType type, int offset, int size, int arrayStride,
                                int matrixStride, String initialValue, List<String> initialComponents, Set<Stage> declaredStages) {
        public UniformMember { initialComponents = List.copyOf(initialComponents); declaredStages = Set.copyOf(declaredStages); }
    }
    public record UniformBlock(String name, int descriptorSet, int binding, int byteSize, List<UniformMember> members) {
        public UniformBlock { members = List.copyOf(members); }
    }
    public record Sampler(String name, ValueType type, int descriptorSet, int binding, Set<Stage> declaredStages) {
        public Sampler { declaredStages = Set.copyOf(declaredStages); }
    }
    public record InterfaceVariable(String name, ValueType type, int location, int locations,
                                    String interpolation, boolean centroid) {}
    /** packAttachment is interpreted in Contract.outputDestination; final's 0 is not colortex0. Scene-only -1 means an explicit absent draw-buffer destination (GL_NONE). */
    public record FragmentOutput(String name, int location, int packAttachment) {}
    /** No defaults are supplied for any required host input/state. */
    public record HostRequirement(String semantic, String variable, ValueType type, String requirement) {}
    public record StageStorageResource(Stage stage,ComputeShaderTranslator.Resource resource) { }
    public record Contract(String program, UniformBlock uniformBlock, List<Sampler> samplers,
                           List<InterfaceVariable> varyings, List<InterfaceVariable> attributes,
                           List<FragmentOutput> outputs, String outputDestination, List<HostRequirement> hostRequirements,
                           List<StageStorageResource> storageResources) {
        public Contract(String program,UniformBlock block,List<Sampler> samplers,List<InterfaceVariable> varyings,List<InterfaceVariable> attributes,List<FragmentOutput> outputs,String destination,List<HostRequirement> host){this(program,block,samplers,varyings,attributes,outputs,destination,host,List.of());}
        public Contract {
            samplers = List.copyOf(samplers); varyings = List.copyOf(varyings); attributes = List.copyOf(attributes);
            outputs = List.copyOf(outputs); hostRequirements = List.copyOf(hostRequirements);storageResources=List.copyOf(storageResources);
        }
    }
    public record Translation(String vertexSource, String fragmentSource, Contract contract,
                              Map<Integer, String> vertexSourceIds, Map<Integer, String> fragmentSourceIds,
                              String vertexHash, String fragmentHash) {
        public Translation {
            vertexSourceIds = Collections.unmodifiableMap(new LinkedHashMap<>(vertexSourceIds));
            fragmentSourceIds = Collections.unmodifiableMap(new LinkedHashMap<>(fragmentSourceIds));
        }
    }
    public static final class TranslationException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        TranslationException(String message) { super(message); }
    }
    private static final String PREFIX = "urTranslator_";
    public static final String SHADOW_ALPHA_REFERENCE = PREFIX + "shadowAlphaReference";
    /** Per-instance inputs of a program translated with {@link #sectionOffsets}. */
    public static final String REGION_OFFSET = PREFIX + "regionOffset", SECTION_OFFSET = PREFIX + "sectionOffset";
    private static final Set<String> STORAGE = Set.of("uniform", "varying", "attribute", "in", "out");
    private static final Set<String> QUALIFIERS = Set.of("flat", "smooth", "noperspective", "centroid", "invariant", "highp");
    private static final Map<String, String> TEXTURE_FUNCTIONS = textureFunctions();
    private static final Set<String> CAMERA_DEPTH_SAMPLERS = Set.of("depthtex0", "depthtex1", "depthtex2", "gdepthtex");
    private static final Set<String> DEPTH_READS = Set.of("texture", "textureLod", "textureOffset", "textureLodOffset",
            "textureGrad", "textureGradOffset", "textureProj", "textureProjOffset", "textureProjLod", "textureProjLodOffset",
            "textureProjGrad", "textureProjGradOffset", "texelFetch", "texelFetchOffset", "textureGather", "textureGatherOffset",
            "textureGatherOffsets");
    private final Limits limits;
    public LegacyShaderTranslator() { this(Limits.defaults()); }
    public LegacyShaderTranslator(Limits limits) { this.limits = Objects.requireNonNull(limits); }
    private boolean glRasterOrientation = GL_RASTER_ORIENTATION;
    /**
     * Complementary's distance of an SSAO sample, by its tokens. The reference driver merges the 1 - depth of the sampled texel
     * into the product and rounds that product before the subtraction; the pixel's own distance is one fused operation.
     * On flat ground the difference decides whether a color loses a step when it is stored. Since r5.10 the pack keeps the length of
     * the range in a variable.
     */
    private static final List<List<String>> LINEAR_DEPTH = Stream.of("( far - near )", "farMinusNear").map(range ->
            List.of(("( float depth , float far , float near ) { return ( 2.0 * near ) / ( far + near - depth * " + range + " ) ; }").split(" "))).toList();
    private static final String LINEAR_DEPTH_HELPER = """
            float %1$slinearDepth(float stored,float far,float near){float range=far-near;precise float scaled=fma(-stored,range,range);
            precise float z=2.0*near/(far+near-scaled);return z;}
            """.formatted(PREFIX);
    private static final List<String> FLOATS = List.of("float", "vec2", "vec3", "vec4");
    /**
     * The reference OpenGL driver sums a dot product from the first component on, each step one fused multiply-add. The Vulkan
     * compiler picks another order for OpDot. The last bit decides the packs' sine hashes: with OpDot some stars change brightness.
     * Without precise the compiler reorders the sum again.
     */
    private static final String DOT = """
            float %1$sdot(float a,float b){return a*b;}
            float %1$sdot(vec2 a,vec2 b){precise float s=a.x*b.x;s=fma(a.y,b.y,s);return s;}
            float %1$sdot(vec3 a,vec3 b){precise float s=a.x*b.x;s=fma(a.y,b.y,s);s=fma(a.z,b.z,s);return s;}
            float %1$sdot(vec4 a,vec4 b){precise float s=a.x*b.x;s=fma(a.y,b.y,s);s=fma(a.z,b.z,s);s=fma(a.w,b.w,s);return s;}
            """.formatted(PREFIX);
    /**
     * Builtins whose results the two NVIDIA compilers build differently, written the way the reference OpenGL driver does it. All were
     * compared bit for bit on 65,536 values. The packs' last bits decide sine hashes and rounded colors. clamp decides more: of a value
     * that is not a number, such as the root of 1 - x*x - y*y in a steep normal map, OpenGL makes the upper limit and Vulkan the lower.
     */
    private static final Map<String, String> EXACT_BUILTINS = Map.of(
            "dot", DOT,
            "normalize", overloads("%1$s %2$snormalize(%1$s v){return v*inversesqrt(%2$sdot(v,v));}\n", FLOATS),
            "length", overloads("float %2$slength(%1$s v){return sqrt(%2$sdot(v,v));}\n", FLOATS),
            "distance", overloads("float %2$sdistance(%1$s a,%1$s b){%1$s v=a-b;return sqrt(%2$sdot(v,v));}\n", FLOATS),
            "reflect", overloads("%1$s %2$sreflect(%1$s i,%1$s n){precise %1$s p=n*(2.0*%2$sdot(n,i));return i-p;}\n", FLOATS),
            "clamp", overloads("%1$s %2$sclamp(%1$s x,%1$s low,%1$s high){return max(min(x,high),low);}\n",
                    List.of("float", "vec2", "vec3", "vec4", "int", "ivec2", "ivec3", "ivec4", "uint", "uvec2", "uvec3", "uvec4"))
                    + overloads("%1$s %2$sclamp(%1$s x,float low,float high){return max(min(x,high),low);}\n", FLOATS.subList(1, 4))
                    + overloads("%1$s %2$sclamp(%1$s x,int low,int high){return max(min(x,high),low);}\n", List.of("ivec2", "ivec3", "ivec4"))
                    + overloads("%1$s %2$sclamp(%1$s x,uint low,uint high){return max(min(x,high),low);}\n", List.of("uvec2", "uvec3", "uvec4")));
    private static String overloads(String function, List<String> types) {
        return types.stream().map(type -> function.formatted(type, PREFIX)).collect(Collectors.joining());
    }
    /**
     * color * (1 + f) as the reference OpenGL compiler builds it: one fused step, measured bit for bit. Vulkan rounds 1 + f first, which
     * leaves fewer values just below a step of the packed color targets, so the picture ends brighter.
     */
    private static final String SCALED = overloads("%1$s %2$sscaled(%1$s x,float f){return fma(x,%1$s(f),x);}\n", FLOATS);
    /** Rasterize in GL framebuffer orientation: no clip-Y negation, fragCoord and dFdy are native GL. */
    public LegacyShaderTranslator glRasterOrientation(boolean value) { glRasterOrientation = value; return this; }
    private boolean sectionOffsets;
    /**
     * gl_Vertex becomes the section-local vertex plus two per-instance offsets, so terrain can stay in GPU memory while
     * the pack still sees a camera-relative position. The additions keep the reference's left-to-right fp32 order.
     */
    public LegacyShaderTranslator sectionOffsets(boolean value) { sectionOffsets = value; return this; }
    private boolean packedTerrain;
    /**
     * {@link #sectionOffsets} for 32-byte terrain vertices: the pack's vertex inputs become variables that are unpacked before its
     * main runs. The inputs are then {@link #TERRAIN_POSITION}, gl_Color, {@link #TERRAIN_DATA} and {@link #TERRAIN_BLOCK}.
     */
    public LegacyShaderTranslator packedTerrain(boolean value) { packedTerrain = value; sectionOffsets |= value; return this; }
    public static final String TERRAIN_POSITION = PREFIX + "terrainPosition", TERRAIN_DATA = PREFIX + "terrainData",
            TERRAIN_BLOCK = PREFIX + "terrainBlock", TEXTURE_SHRINK = PREFIX + "textureShrink";
    /**
     * How each vertex input is unpacked, in terms of p, d and b. Everything but the normal and tangent is exact: the integers fit a
     * float and their scales are powers of two.
     */
    private static final Map<String, String> UNPACKED = Map.of(
            PREFIX + "vertex", "vec4(vec3((uvec3(p.x)>>uvec3(0,10,20)&1023u)<<10|(uvec3(p.y)>>uvec3(0,10,20)&1023u))*(1.0/32768.0)-8.0,1.0)",
            PREFIX + "texCoord0", "vec4(vec2(d.x&32767u,d.x>>16&32767u)*(1.0/32768.0)+vec2((d.x&32768u)==0u?-1.0:1.0,(d.x>>31)==0u?-1.0:1.0)*" + TEXTURE_SHRINK + ",0.0,1.0)",
            PREFIX + "texCoord1", "vec4(d.y&255u,d.y>>8&255u,0.0,1.0)",
            "mc_Entity", "vec4(float(d.y>>16)-1.0,p.x>>30&1u,0.0,1.0)",
            "mc_midTexCoord", "vec4(vec2(d.w&65535u,d.w>>16)*(1.0/32768.0),0.0,1.0)",
            "at_midBlock", "vec4(max(ivec4(b<<24,b<<16,b<<8,b)>>24,-127))",
            PREFIX + "normal", "vec4(n,0.0)",
            "at_tangent", "vec4(t,(p.x>>31)==0u?-1.0:1.0)");
    /** The steps of TerrainAttributeCodec.decodeBasis in the same order. */
    private static final String UNPACKED_BASIS = """
            precise vec2 e=vec2(ivec2(d.z<<8,d.z<<20)>>20)*(1.0/2047.0);precise vec3 n=vec3(e,(1.0-abs(e.x))-abs(e.y));
            if(n.z<0.0)n.xy=(1.0-abs(n.yx))*vec2(n.x>=0.0?1.0:-1.0,n.y>=0.0?1.0:-1.0);
            n*=1.0/sqrt(n.x*n.x+(n.y*n.y+n.z*n.z));
            precise float s=n.z>=0.0?1.0:-1.0,a=-1.0/(s+n.z),c=n.x*n.y*a,q=float(d.z>>24)*(1.0/256.0),du=1.0-4.0*abs(q-0.5),dv=(q>=0.5?1.0:-1.0)*(1.0-abs(du));
            precise vec3 t=du*vec3(1.0+s*n.x*n.x*a,s*c,-s*n.x)+dv*vec3(c,s+n.y*n.y*a,-n.y);t*=1.0/sqrt(t.x*t.x+(t.y*t.y+t.z*t.z));
            """;

    /** Records convention-sensitive tokens in preprocessed source, including code later optimized out. */
    public Map<String, Integer> conventionUses(String source) {
        Map<String, Integer> uses = new TreeMap<>();
        for (Token token : lex(source)) {
            if (token.kind != Kind.IDENTIFIER) continue;
            String name = token.text;
            if (name.startsWith("gl_") || name.startsWith("dFdx") || name.startsWith("dFdy")
                    || name.startsWith("fwidth") || name.startsWith("texture") || name.startsWith("texelFetch")
                    || name.equals("shadow2D") || name.equals("shadow2DProj") || name.equals("ftransform")
                    || CONVENTION_TOKENS.contains(name)) {
                uses.merge(name, 1, Integer::sum);
            }
        }
        return Collections.unmodifiableMap(uses);
    }

    private static final Set<String> CONVENTION_TOKENS = Set.of("invariant", "precise", "flat", "smooth", "noperspective",
            "centroid", "sample", "discard", "early_fragment_tests", "pixel_center_integer", "origin_upper_left",
            "depth_any", "depth_greater", "depth_less", "depth_unchanged");

    public Translation translatePair(String program, ShaderPreprocessor.Result vertex, ShaderPreprocessor.Result fragment,
                                     Options options) {
        return translate(program, vertex.source(), fragment.source(), vertex.sourceIds(), fragment.sourceIds(), options);
    }
    public Translation translatePair(String program, String vertex, String fragment, Options options) {
        return translate(program, vertex, fragment, Map.of(0, program + ".vsh"), Map.of(0, program + ".fsh"), options);
    }
    /** Explicit scene/shadow source translation only; no mesh, material, matrices or render states are fabricated. */
    public Translation translateScenePair(String program,ShaderPreprocessor.Result vertex,ShaderPreprocessor.Result fragment,Options options,SceneTarget target){
        Objects.requireNonNull(target,"target");return translate(program,vertex.source(),fragment.source(),vertex.sourceIds(),fragment.sourceIds(),options,target);
    }
    public Translation translateScenePair(String program,String vertex,String fragment,Options options,SceneTarget target){
        Objects.requireNonNull(target,"target");return translate(program,vertex,fragment,Map.of(0,program+".vsh"),Map.of(0,program+".fsh"),options,target);
    }
    public Translation translateScenePair(String program,ShaderPreprocessor.Result vertex,ShaderPreprocessor.Result fragment,Options options,SceneTarget target,SceneInterface sceneInterface){
        Objects.requireNonNull(target,"target");return translate(program,vertex.source(),fragment.source(),vertex.sourceIds(),fragment.sourceIds(),options,target,sceneInterface);
    }
    public Translation translateScenePair(String program,String vertex,String fragment,Options options,SceneTarget target,SceneInterface sceneInterface){
        Objects.requireNonNull(target,"target");return translate(program,vertex,fragment,Map.of(0,program+".vsh"),Map.of(0,program+".fsh"),options,target,sceneInterface);
    }
    public Translation translateShadowRasterPair(String program, ShaderPreprocessor.Result vertex, ShaderPreprocessor.Result fragment, Options options) {
        return translate(program, vertex.source(), fragment.source(), vertex.sourceIds(), fragment.sourceIds(), options,
                SceneTarget.SHADOW_MAP, SceneInterface.empty(), true);
    }
    public Translation translateTerrainRasterPair(String program, ShaderPreprocessor.Result vertex, ShaderPreprocessor.Result fragment,
                                                   Options options, SceneInterface sceneInterface) {
        return translateTerrainRasterPair(program, vertex, fragment, options, sceneInterface, true);
    }

    /** The disabled adapter is reserved for comparing the original captured terrain module. */
    public Translation translateTerrainRasterPair(String program, ShaderPreprocessor.Result vertex, ShaderPreprocessor.Result fragment,
                                                   Options options, SceneInterface sceneInterface, boolean forwardFragmentDepth) {
        return translate(program, vertex.source(), fragment.source(), vertex.sourceIds(), fragment.sourceIds(), options,
                SceneTarget.PACK_GBUFFERS, sceneInterface, true, forwardFragmentDepth);
    }

    private Translation translate(String program, String vertex, String fragment, Map<Integer, String> vertexIds,
                                  Map<Integer, String> fragmentIds, Options options) {
        return translate(program,vertex,fragment,vertexIds,fragmentIds,options,null);
    }
    private Translation translate(String program,String vertex,String fragment,Map<Integer,String> vertexIds,
                                  Map<Integer,String> fragmentIds,Options options,SceneTarget sceneTarget){
        return translate(program,vertex,fragment,vertexIds,fragmentIds,options,sceneTarget,SceneInterface.empty());
    }
    private Translation translate(String program,String vertex,String fragment,Map<Integer,String> vertexIds,
                                  Map<Integer,String> fragmentIds,Options options,SceneTarget sceneTarget,SceneInterface sceneInterface){
        return translate(program, vertex, fragment, vertexIds, fragmentIds, options, sceneTarget, sceneInterface, false);
    }
    private Translation translate(String program,String vertex,String fragment,Map<Integer,String> vertexIds,
                                  Map<Integer,String> fragmentIds,Options options,SceneTarget sceneTarget,SceneInterface sceneInterface,
                                  boolean shadowAlpha){
        return translate(program, vertex, fragment, vertexIds, fragmentIds, options, sceneTarget, sceneInterface, shadowAlpha, false);
    }

    private Translation translate(String program,String vertex,String fragment,Map<Integer,String> vertexIds,
                                  Map<Integer,String> fragmentIds,Options options,SceneTarget sceneTarget,SceneInterface sceneInterface,
                                  boolean shadowAlpha, boolean forwardFragmentDepth){
        Objects.requireNonNull(program); Objects.requireNonNull(options);Objects.requireNonNull(sceneInterface,"sceneInterface");
        String basename = program.substring(program.lastIndexOf('/') + 1);
        if(sceneTarget==null){
            if(!basename.matches("(?:prepare|deferred|composite)[0-9]*|final"))
                fail("Only fullscreen prepare/deferred/composite/final programs are supported");
        }else if(options.reversedDepthReads()&&!(sceneTarget==SceneTarget.PACK_GBUFFERS&&forwardFragmentDepth)){
            // Gbuffers given forward fragment depth must also read camera depth in the forward convention.
            fail("The audited camera depth adapter requires a fullscreen program or forward-depth gbuffers");
        }else if(sceneTarget==SceneTarget.SHADOW_MAP){
            if(!basename.matches("(?:clrwl_)?shadow(?:_[A-Za-z0-9_]+)?"))fail("Explicit shadow target requires a shadow scene program");
        }else if(!basename.matches("gbuffers_[A-Za-z0-9_]+|clrwl_gbuffers[A-Za-z0-9_]*|dh_(?:terrain|water)"))fail("Explicit gbuffers target requires a scene program");
        if (basename.equals("final") && !options.renderTargets().equals(List.of(0))) {
            fail("Final framebuffer requires an explicit single attachment 0 destination");
        }
        Unit vs = new Unit(Stage.VERTEX, vertex, vertexIds,options,sceneTarget!=null), fs = new Unit(Stage.FRAGMENT, fragment, fragmentIds,options,sceneTarget!=null);
        fs.forwardFragmentDepth = forwardFragmentDepth;
        vs.standardClipDepth = sceneTarget == SceneTarget.PACK_GBUFFERS;
        vs.multipliesMatrices = vs.standardClipDepth && MODEL_PROGRAM.matcher(basename).matches();
        vs.parse(); fs.parse();
        vs.addSceneInterface(sceneInterface.vertexAttributes(),sceneInterface.vertexUniforms());
        fs.addSceneInterface(Map.of(),sceneInterface.fragmentUniforms());
        if (shadowAlpha) fs.addSceneDeclaration(SHADOW_ALPHA_REFERENCE, "float", false);
        vs.rewriteBuiltins(options); fs.rewriteBuiltins(options);
        if (packedTerrain) vs.packTerrain();
        Map<String, Declaration> uniforms = merge(vs.uniforms, fs.uniforms, "uniform");
        Map<String, Declaration> samplers = new TreeMap<>();
        uniforms.entrySet().removeIf(entry -> {
            if (!entry.getValue().type.opaque()) return false;
            samplers.put(entry.getKey(), entry.getValue()); return true;
        });
        List<UniformMember> members = new ArrayList<>();
        int offset = 0;
        for (Declaration declaration : uniforms.values()) {
            Layout layout = layout(declaration.type);
            offset = align(offset, layout.alignment);
            int end = Math.addExact(offset, layout.size);
            if (end > limits.maxUniformBytes()) fail("Uniform block exceeds configured byte limit");
            members.add(new UniformMember(declaration.name, declaration.type, offset, layout.size,
                    layout.arrayStride, layout.matrixStride, declaration.initialValue,
                    declaration.initialComponents, declaration.stages));
            offset = end;
        }
        UniformBlock block = new UniformBlock(PREFIX + "Uniforms", options.descriptorSet(), options.uniformBinding(),
                align(offset, 16), members);
        List<Sampler> samplerBindings = new ArrayList<>();
        int binding = options.firstSamplerBinding();
        for (Declaration declaration : samplers.values()) {
            if (binding == options.uniformBinding()) binding++;
            if (binding > 65535) fail("Sampler binding range exhausted");
            samplerBindings.add(new Sampler(declaration.name, declaration.type, options.descriptorSet(), binding++, declaration.stages));
        }
        Map<String,ComputeShaderTranslator.Resource> storage=new TreeMap<>();
        Map<String,String> storageAbis=new TreeMap<>();
        for(Unit unit:List.of(vs,fs))for(var item:unit.storage.declarations()){
            var resource=item.resource();
            if(uniforms.containsKey(resource.name())||samplers.containsKey(resource.name()))fail("Storage resource collides with a uniform/sampler: "+resource.name());
            var prior=storage.putIfAbsent(resource.name(),resource);
            String abi=item.blockBody()==null?null:ComputeShaderTranslator.storageBodyAbiHash(item.blockBody());
            String priorAbi=abi==null?null:storageAbis.putIfAbsent(resource.name(),abi);
            if(prior!=null&&(!prior.kind().equals(resource.kind())||!prior.type().equals(resource.type())||!Objects.equals(prior.instanceName(),resource.instanceName())||!Objects.equals(prior.logicalBinding(),resource.logicalBinding())||!Objects.equals(prior.imageFormat(),resource.imageFormat())||!Objects.equals(priorAbi,abi)))fail("Storage resource stage ABI mismatch: "+resource.name());
        }
        Map<String,Integer> storageBindings=new TreeMap<>();
        for(String name:storage.keySet()){if(binding==options.uniformBinding())binding++;if(binding>65535)fail("Storage descriptor range exhausted");storageBindings.put(name,binding++);}
        List<StageStorageResource> stageStorage=new ArrayList<>();
        for(Unit unit:List.of(vs,fs))for(var item:unit.storage.declarations()){
            var resource=item.resource();var bound=new ComputeShaderTranslator.Resource(resource.kind(),resource.name(),resource.type(),resource.instanceName(),resource.logicalBinding(),options.descriptorSet(),storageBindings.get(resource.name()),resource.imageFormat(),resource.access(),resource.memoryQualifiers(),resource.std430(),resource.blockBodySha256());
            stageStorage.add(new StageStorageResource(unit.stage,bound));
        }
        List<InterfaceVariable> varyings = new ArrayList<>();
        Map<String, Declaration> allVaryings = merge(vs.outputs, fs.inputs, "varying");
        int location = options.firstVaryingLocation();
        for (Declaration declaration : allVaryings.values()) {
            if (fs.inputs.containsKey(declaration.name) && !vs.outputs.containsKey(declaration.name)) {
                fail("Fragment input has no matching vertex output: " + declaration.name);
            }
            int count = locations(declaration.type);
            checkLocation(location, count);
            varyings.add(new InterfaceVariable(declaration.name, declaration.type, location, count,
                    declaration.interpolation, declaration.centroid));
            location += count;
        }
        List<InterfaceVariable> attributes = new ArrayList<>();
        location = options.firstAttributeLocation();
        for (Declaration declaration : vs.inputs.values()) {
            int count = locations(declaration.type);
            checkLocation(location, count);
            attributes.add(new InterfaceVariable(declaration.name, declaration.type, location, count, "", false));
            location += count;
        }
        List<FragmentOutput> outputs = new ArrayList<>();
        if (!fs.outputs.isEmpty()) fail("Explicit modern fragment outputs require a separate location contract; use legacy outputs in this translator");
        if (fs.fragColor && !fs.fragData.isEmpty()) fail("Mixed gl_FragColor/gl_FragData outputs are unsupported");
        if (fs.fragColor && options.renderTargets().size() != 1) fail("gl_FragColor requires exactly one target; implicit OpenGL broadcast is unsupported");
        if (fs.fragColor) outputs.add(new FragmentOutput(PREFIX + "fragColor", 0, options.renderTargets().getFirst()));
        for (int index : fs.fragData) {
            if (index >= options.renderTargets().size()&&sceneTarget==null) fail("gl_FragData output " + index + " lacks an explicit render target");
            outputs.add(new FragmentOutput(PREFIX + "fragData" + index,index,index<options.renderTargets().size()?options.renderTargets().get(index):-1));
        }
        List<HostRequirement> requirements = new ArrayList<>();
        requirements.add(new HostRequirement("COORDINATES", "", null,
                "Positive-height Vulkan viewport at (0,0), depth range [0,1]. Vertex wrapper flips clip Y and maps GL clip Z [-W,W] to [0,W]. Match front-face state after this Y flip. Preserve pack texture orientation and filtering."));
        requirements.addAll(vs.requirements.values()); requirements.addAll(fs.requirements.values());
        for(var output:outputs)if(output.packAttachment()==-1)requirements.add(new HostRequirement("UNBOUND_FRAGMENT_OUTPUT",output.name(),type("vec4",0),"Explicit scene draw-buffer list has no destination at location "+output.location()+". Leave that location unbound (GL_NONE semantics); retain the shader write, never invent an attachment."));
        for(StageStorageResource item:stageStorage)requirements.add(new HostRequirement("EXPLICIT_STORAGE_DESCRIPTOR",item.resource().name(),null,
                "Bind the exact declared "+item.resource().kind()+" format/range and logical pack resource on the same device; stage="+item.stage()+", access="+item.resource().access()+". Writable vertex/fragment storage requires separately verified logical-device store/atomic feature enablement; compile success is not enablement."));
        for (InterfaceVariable attribute : attributes) if (!attribute.name().startsWith(PREFIX)) {
            requirements.add(new HostRequirement("PACK_VERTEX_ATTRIBUTE", attribute.name(), attribute.type(),
                    "Supply the original "+(sceneTarget==null?"fullscreen":"scene")+" vertex attribute; no value or vertex format is guessed"));
        }
        Contract contract = new Contract(program, block, samplerBindings, varyings, attributes, outputs,
                sceneTarget==SceneTarget.SHADOW_MAP?"SHADOW_COLOR_ATTACHMENTS":basename.equals("final") ? "FINAL_FRAMEBUFFER_ATTACHMENT_0" : "PACK_COLOR_ATTACHMENTS", requirements,stageStorage);
        if (shadowAlpha) fs.appendShadowAlphaTest(contract);
        String vertexOutput = vs.emit(contract), fragmentOutput = fs.emit(contract);
        return new Translation(vertexOutput, fragmentOutput, contract, withGeneratedSource(vertexIds,sceneTarget!=null), withGeneratedSource(fragmentIds,sceneTarget!=null),
                hash(vertexOutput), hash(fragmentOutput));
    }

    private static final java.util.regex.Pattern MODEL_PROGRAM = java.util.regex.Pattern.compile("gbuffers_(?:entities|block|hand|armor_glint|spidereyes).*");

    private final class Unit {
        final boolean scene;
        /** Gbuffers see a standard GL clip (as under Iris) and leave in reverse-Z, so additive gl_Position.z biases keep their sign. */
        boolean standardClipDepth;
        /** {@link #modelViewProjection} */
        boolean multipliesMatrices;
        final ComputeShaderTranslator.StorageExtraction storage;
        final Stage stage;
        final String source;
        final Map<Integer, String> sourceIds;
        final List<Token> tokens;
        private final String structures;
        final List<Edit> edits = new ArrayList<>();
        final Map<String, Declaration> uniforms = new TreeMap<>(), inputs = new TreeMap<>(), outputs = new TreeMap<>();
        final Map<String, HostRequirement> requirements = new TreeMap<>();
        final Set<Integer> fragData = new TreeSet<>();
        final List<String> extensions = new ArrayList<>();
        final Set<String> helpers = new TreeSet<>();
        final Set<String> declaredFunctions = new TreeSet<>();
        boolean linearDepth;
        boolean fragColor, mainFound, forwardFragmentDepth;
        int mainEnd = -1;
        Unit(Stage stage, String source, Map<Integer, String> sourceIds,Options options,boolean scene) {
            this.stage = stage;this.scene=scene; Objects.requireNonNull(source);
            this.sourceIds = Objects.requireNonNull(sourceIds);
            if (source.length() > limits.maxSourceCharacters()) fail("Shader source exceeds translation character budget");
            storage=options.allowStorageResources()?new ComputeShaderTranslator().extractStorage(source,sourceIds,new ComputeShaderTranslator.Options(options.descriptorSet(),options.uniformBinding(),options.firstSamplerBinding(),options.exactImageFormats())):new ComputeShaderTranslator.StorageExtraction(source,List.of());
            this.source=storage.source();tokens = lex(this.source);
            structures = takeStructures();
        }
        /** The blocks of the buffers are declared ahead of the source, so the pack's structures that they consist of have to be too. */
        private String takeStructures() {
            var blocks = storage.declarations().stream().map(ComputeShaderTranslator.StorageDeclaration::blockBody).filter(Objects::nonNull).toList();
            if (blocks.isEmpty()) return "";
            var found = new LinkedHashMap<String, TokenRange>();
            for (int i = 0, brace = 0; i + 2 < tokens.size(); i++) {
                String text = tokens.get(i).text;
                if (brace == 0 && text.equals("struct") && tokens.get(i + 1).kind == Kind.IDENTIFIER && tokens.get(i + 2).text.equals("{")) {
                    int end = i + 3;
                    while (end < tokens.size() && !tokens.get(end).text.equals("}")) end++;
                    // A structure that is declared together with a variable stays where it is.
                    if (end + 1 < tokens.size() && tokens.get(end + 1).text.equals(";"))
                        found.put(tokens.get(i + 1).text, new TokenRange(tokens.get(i).start, tokens.get(end + 1).end));
                    i = end;
                } else if (text.equals("{")) brace++;
                else if (text.equals("}")) brace--;
            }
            var text = new StringBuilder(String.join(" ", blocks));
            var taken = new ArrayList<String>();
            // GLSL wants a structure before its first use, so later ones can only consist of earlier ones.
            for (var structure : List.copyOf(found.entrySet()).reversed()) {
                if (!Pattern.compile("\\b" + structure.getKey() + "\\b").matcher(text).find()) continue;
                var range = structure.getValue();
                String body = source.substring(range.start, range.end);
                text.append(' ').append(body);
                taken.addFirst(body);
                edits.add(blank(range.start, range.end));
            }
            return taken.isEmpty() ? "" : String.join("\n", taken) + "\n#line 1 2147483646\n";
        }
        void parse() {
            int brace = 0, parentheses = 0, statement = 0, versions = 0;
            for (int i = 0; i < tokens.size(); i++) {
                Token token = tokens.get(i);
                if (token.kind == Kind.DIRECTIVE) {
                    String directive = token.text.strip();
                    if (directive.matches("#\\h*version\\h+\\d+(?:\\h+(?:core|compatibility))?\\h*")) {
                        if (++versions != 1) error(token, "Multiple version directives");
                        edits.add(blank(token.start, token.end));
                    } else if (directive.matches("#\\h*line\\h+\\d+\\h+\\d+\\h*")) {
                        String[] fields = directive.replaceFirst("^#\\h*line\\h+", "").strip().split("\\h+");
                        try {
                            int sourceLine = Integer.parseInt(fields[0]), sourceId = Integer.parseInt(fields[1]);
                            if (sourceLine < 1 || sourceId == 2147483646 || !sourceIds.containsKey(sourceId))
                                error(token, "Line directive must reference a known input source ID and positive line");
                        } catch (NumberFormatException invalid) {
                            error(token, "Line directive integer is out of range");
                        }
                    } else if (directive.startsWith("#extension")) {
                        // Extension requirements are preserved and checked by Shaderc, never silently removed.
                        extensions.add(token.text); edits.add(blank(token.start, token.end));
                    } else if (!directive.matches("#\\h*pragma\\h+(?:optimize|debug)\\h*\\(\\h*(?:on|off)\\h*\\)\\h*")) {
                        error(token, "Unprocessed or unsupported directive");
                    }
                    statement = i + 1;
                    continue;
                }
                if (token.kind == Kind.IDENTIFIER && token.text.startsWith(PREFIX)) error(token, "Reserved translator identifier prefix");
                if (brace == 0 && parentheses == 0 && token.kind == Kind.IDENTIFIER && i > 0
                        && tokens.get(i - 1).kind == Kind.IDENTIFIER && i + 1 < tokens.size() && tokens.get(i + 1).text.equals("(")) {
                    declaredFunctions.add(token.text);
                    if (token.text.equals("GetLinearDepth") && (follows(i + 1, LINEAR_DEPTH.getFirst()) || follows(i + 1, LINEAR_DEPTH.getLast()))) linearDepth = true;
                }
                if (brace == 0 && parentheses == 0 && STORAGE.contains(token.text)) {
                    int end = declaration(statement, i);
                    i = end; statement = end + 1; continue;
                }
                if (brace == 0 && token.text.equals("main") && i + 1 < tokens.size() && tokens.get(i + 1).text.equals("(")) {
                    if (mainFound) error(token, "Multiple main declarations");
                    mainFound = true;
                    if (stage == Stage.VERTEX) edits.add(new Edit(token.start, token.end, PREFIX + "legacyMain"));
                }
                switch (token.text) {
                    case "(" -> parentheses++;
                    case ")" -> { if (--parentheses < 0) error(token, "Unbalanced parentheses"); }
                    case "{" -> { if (++brace > 256) error(token, "Brace nesting limit"); }
                    case "}" -> {
                        if (--brace < 0) error(token, "Unbalanced braces");
                        if (brace == 0) {
                            if (mainFound && mainEnd < 0) mainEnd = token.start;
                            statement = i + 1;
                        }
                    }
                    case ";" -> { if (brace == 0 && parentheses == 0) statement = i + 1; }
                    default -> { }
                }
                if (brace == 0 && Set.of("buffer", "shared", "subroutine", "precision").contains(token.text)) {
                    error(token, "Unsupported global storage/precision construct");
                }
            }
            if (versions != 1) fail(stage + " requires one preprocessed desktop GLSL version directive");
            if (!mainFound || brace != 0 || parentheses != 0) fail(stage + " requires a balanced main function");
        }
        boolean follows(int index, List<String> expected) {
            if (index + expected.size() > tokens.size()) return false;
            for (int i = 0; i < expected.size(); i++) if (!tokens.get(index + i).text.equals(expected.get(i))) return false;
            return true;
        }
        /** A plain read of a camera depth texture's only component, as a whole first argument. */
        boolean readsDepth(DepthFlow flow, int index) {
            if (index + 3 >= tokens.size() || !tokens.get(index + 1).text.equals("(")) return false;
            String read = TEXTURE_FUNCTIONS.getOrDefault(tokens.get(index).text, tokens.get(index).text);
            if (!Set.of("texture", "texelFetch").contains(read) || !flow.isDepth(tokens.get(index + 2).text, index + 2)) return false;
            int end = closing(index + 1, "(", ")");
            return end + 3 < tokens.size() && tokens.get(end + 1).text.equals(".") && Set.of("r", "x").contains(tokens.get(end + 2).text)
                    && tokens.get(end + 3).text.equals(",");
        }
        void appendShadowAlphaTest(Contract contract) {
            if (mainEnd < 0) fail("Shadow fragment alpha test requires a main body");
            var color = contract.outputs().stream().filter(output -> output.location() == 0)
                    .findFirst().orElseThrow(() -> new TranslationException("Fragment alpha test requires draw location zero"));
            // A negative host reference denotes the Iris solid pass, whose alpha test is disabled.
            edits.add(new Edit(mainEnd, mainEnd, " if (" + SHADOW_ALPHA_REFERENCE + " >= 0.0 && !(" + color.name()
                    + ".a > " + SHADOW_ALPHA_REFERENCE + ")) discard; "));
        }
        int declaration(int begin, int storageIndex) {
            Token storageToken = tokens.get(storageIndex);
            String storage = storageToken.text, interpolation = "smooth";
            boolean centroid = false;
            List<Token> qualifiers = new ArrayList<>();
            for (int i = begin; i < storageIndex; i++) qualifiers.add(tokens.get(i));
            int cursor = storageIndex + 1;
            while (cursor < tokens.size() && QUALIFIERS.contains(tokens.get(cursor).text)) qualifiers.add(tokens.get(cursor++));
            for (Token qualifier : qualifiers) {
                if (!QUALIFIERS.contains(qualifier.text)) error(qualifier, "Unsupported declaration qualifier");
                if (Set.of("flat", "smooth", "noperspective").contains(qualifier.text)) interpolation = qualifier.text;
                if (qualifier.text.equals("centroid")) centroid = true;
                if (qualifier.text.equals("invariant")) error(qualifier, "Invariant interface declarations are unsupported by this bounded translator");
            }
            if (cursor >= tokens.size()) error(storageToken, "Incomplete declaration");
            String type = tokens.get(cursor++).text;
            int declarationEnd;
            while (true) {
                if (cursor >= tokens.size()) error(storageToken, "Incomplete declaration");
                Token name = tokens.get(cursor++);
                if (name.kind != Kind.IDENTIFIER || name.text.startsWith("gl_")) error(name, "Unsupported declaration identity");
                if (name.text.startsWith(PREFIX)) error(name, "Reserved translator identifier prefix");
                int arrayLength = 0;
                if (cursor < tokens.size() && tokens.get(cursor).text.equals("[")) {
                    cursor++;
                    if (cursor >= tokens.size() || !tokens.get(cursor).text.matches("[0-9]+")) error(name, "Only positive literal resource/interface array lengths are supported");
                    arrayLength = integer(tokens.get(cursor++), "Array length");
                    if (arrayLength < 1 || arrayLength > limits.maxArrayLength()) error(name, "Array length exceeds supported range");
                    if (cursor >= tokens.size() || !tokens.get(cursor++).text.equals("]")) error(name, "Malformed array declaration");
                }
                ValueType value = type(type, arrayLength);
                String initialValue = null;
                List<String> initialComponents = List.of();
                if (cursor < tokens.size() && tokens.get(cursor).text.equals("=")) {
                    if (!storage.equals("uniform") || value.opaque() || arrayLength != 0) {
                        error(name, "Only nonopaque non-array uniform literal initializers are supported");
                    }
                    cursor++;
                    int initializerStart = cursor;
                    boolean constructor = cursor + 1 < tokens.size() && tokens.get(cursor).text.equals(type) && tokens.get(cursor + 1).text.equals("(");
                    if (constructor) cursor += 2;
                    List<String> components = new ArrayList<>();
                    while (true) {
                        String sign = "";
                        if (cursor < tokens.size() && Set.of("+", "-").contains(tokens.get(cursor).text)) sign = tokens.get(cursor++).text;
                        if (cursor >= tokens.size()) error(name, "Missing uniform initializer");
                        components.add(scalarLiteral(value, sign + tokens.get(cursor++).text));
                        if (!constructor) break;
                        if (cursor >= tokens.size()) error(name, "Unclosed uniform initializer constructor");
                        String separator = tokens.get(cursor++).text;
                        if (separator.equals(")")) break;
                        if (!separator.equals(",") || components.size() >= 16) error(name, "Unsupported uniform initializer expression");
                    }
                    int required = value.rows() * value.columns();
                    if (components.size() == 1 && required > 1 && constructor) {
                        String scalar = components.getFirst();
                        components.clear();
                        for (int component = 0; component < required; component++) {
                            components.add(value.columns() == 1 || component / value.rows() == component % value.rows() ? scalar : "0.0");
                        }
                    }
                    if (components.size() != required) error(name, "Uniform initializer component count mismatch");
                    initialComponents = List.copyOf(components);
                    StringBuilder expression = new StringBuilder();
                    for (int part = initializerStart; part < cursor; part++) expression.append(tokens.get(part).text);
                    initialValue = expression.toString();
                }
                Declaration declaration = new Declaration(name.text, value, interpolation, centroid, initialValue, initialComponents, EnumSet.of(stage));
                if (storage.equals("uniform")) add(uniforms, declaration, name);
                else {
                    if (value.opaque()) error(name, "Opaque stage interface is unsupported");
                    if (value.integral() && !interpolation.equals("flat") && !(stage == Stage.VERTEX && (storage.equals("in") || storage.equals("attribute")))) {
                        error(name, "Integral stage varying must explicitly be flat");
                    }
                    if (storage.equals("attribute") && stage != Stage.VERTEX) error(name, "Fragment attribute is invalid");
                    boolean input = storage.equals("in") || storage.equals("attribute") || (storage.equals("varying") && stage == Stage.FRAGMENT);
                    add(input ? inputs : outputs, declaration, name);
                }
                if (cursor >= tokens.size()) error(name, "Unterminated declaration");
                Token delimiter = tokens.get(cursor++);
                if (delimiter.text.equals(";")) { declarationEnd = cursor - 1; break; }
                if (!delimiter.text.equals(",")) error(delimiter, "Uniform/interface initializer, block or multidimensional array is unsupported: " + name.text + " (" + delimiter.text + ")");
            }
            edits.add(blank(tokens.get(begin).start, tokens.get(declarationEnd).end));
            return declarationEnd;
        }
        void addSceneInterface(Map<String,String> attributes,Map<String,String> suppliedUniforms){
            if(!scene&&(!attributes.isEmpty()||!suppliedUniforms.isEmpty()))fail("Explicit scene interface is unavailable to fullscreen translation");
            for(var entry:attributes.entrySet())addSceneDeclaration(entry.getKey(),entry.getValue(),true);
            for(var entry:suppliedUniforms.entrySet())addSceneDeclaration(entry.getKey(),entry.getValue(),false);
        }
        void addSceneDeclaration(String name,String typeName,boolean attribute){
            var value=type(typeName,0);
            if(attribute&&stage!=Stage.VERTEX)fail("Injected scene attributes are vertex-stage-only");
            Map<String,Declaration> target=attribute?inputs:uniforms;
            if(outputs.containsKey(name)||(attribute?uniforms:inputs).containsKey(name))fail("Explicit scene interface conflicts with a source declaration: "+name);
            if(storage.declarations().stream().anyMatch(d->d.resource().name().equals(name)||Objects.equals(d.resource().instanceName(),name)))fail("Explicit scene interface conflicts with a storage declaration: "+name);
            var prior=target.get(name);
            if(prior!=null&&!prior.type.equals(value))fail("Explicit scene interface type differs from source: "+name);
            if(prior==null){
                if(uniforms.size()+inputs.size()+outputs.size()>=limits.maxDeclarations())fail("Scene declaration count limit");
                target.put(name,new Declaration(name,value,"",false,null,List.of(),EnumSet.of(stage)));
            }
            if(!attribute)requireHost(new HostRequirement("EXPLICIT_SCENE_UNIFORM",name,value,"Explicit caller-supplied scene declaration; supply its actual per-draw/reference value. No matrix, temporal value, native binding or default is fabricated."));
        }
        void add(Map<String, Declaration> map, Declaration declaration, Token token) {
            if (uniforms.size() + inputs.size() + outputs.size() >= limits.maxDeclarations()) error(token, "Declaration count limit");
            if (map.putIfAbsent(declaration.name, declaration) != null) error(token, "Duplicate declaration: " + declaration.name);
        }
        boolean removed(Token token) {
            for (Edit edit : edits) if (edit.start <= token.start && edit.end >= token.end) return true;
            return false;
        }
        /**
         * "x *= scale(...);" where scale only returns 1.0 + a product: the function is split into its product and a wrapper with the old
         * name, and x is scaled with the product directly. See {@link #SCALED}.
         */
        private void fuseScales() {
            Map<String, Integer> uses = new TreeMap<>();
            for (int i = 2; i + 3 < tokens.size(); i++) {
                String name = tokens.get(i + 1).text;
                if (tokens.get(i).text.equals("=") && tokens.get(i - 1).text.equals("*") && declaredFunctions.contains(name)
                        && tokens.get(i + 2).text.equals("(") && tokens.get(closing(i + 2, "(", ")") + 1).text.equals(";")
                        && variable(i - 2) && Set.of(";", "{", "}", ")").contains(tokens.get(i - 3).text)) {
                    if (uses.computeIfAbsent(name, this::splitScale) == 0) continue;
                    helpers.add("scaled");
                    edits.add(blank(tokens.get(i - 1).start, tokens.get(i - 1).end));
                    replace(tokens.get(i), "= " + PREFIX + "scaled(" + tokens.get(i - 2).text + ",");
                    replace(tokens.get(i + 1), PREFIX + "less1_" + name);
                    int end = tokens.get(closing(i + 2, "(", ")")).end;
                    edits.add(new Edit(end, end, ")"));
                }
            }
        }
        private boolean variable(int index) {
            return tokens.get(index).kind == Kind.IDENTIFIER && !tokens.get(index).text.startsWith("gl_");
        }
        /** 1 when the function was split, 0 when it does not have the exact shape. */
        private int splitScale(String name) {
            int declaration = -1;
            for (int i = 1; i + 1 < tokens.size(); i++) if (tokens.get(i).text.equals(name) && tokens.get(i - 1).text.equals("float")) {
                if (declaration >= 0) return 0;
                declaration = i;
            }
            if (declaration < 0) return 0;
            int parametersEnd = closing(declaration + 1, "(", ")"), open = parametersEnd + 1;
            if (!tokens.get(open).text.equals("{")) return 0;
            List<String> arguments = new ArrayList<>();
            for (int i = declaration + 2; i < parametersEnd; i += 3) {
                if (tokens.get(i).kind != Kind.IDENTIFIER || tokens.get(i + 1).kind != Kind.IDENTIFIER
                        || i + 2 != parametersEnd && !tokens.get(i + 2).text.equals(",")) return 0;
                arguments.add(tokens.get(i + 1).text);
            }
            int end = closing(open, "{", "}"), result = -1;
            for (int i = open; i < end; i++) if (tokens.get(i).text.equals("return")) {
                if (result >= 0) return 0;
                result = i;
            }
            if (result < 0 || !tokens.get(result + 1).text.equals("1.0") || !tokens.get(result + 2).text.equals("+")) return 0;
            for (int i = result + 3, depth = 0; !tokens.get(i).text.equals(";"); i++) {
                String text = tokens.get(i).text;
                if (text.equals("(") || text.equals("[")) depth++;
                else if (text.equals(")") || text.equals("]")) depth--;
                else if (depth == 0 && tokens.get(i).kind == Kind.SYMBOL && !Set.of("*", "/", ".").contains(text)) return 0;
            }
            String parameters = source.substring(tokens.get(declaration + 1).start, tokens.get(parametersEnd).end);
            replace(tokens.get(declaration), PREFIX + "less1_" + name);
            edits.add(blank(tokens.get(result + 1).start, tokens.get(result + 2).end));
            edits.add(new Edit(tokens.get(end).end, tokens.get(end).end, " float " + name + parameters + "{return 1.0+" + PREFIX + "less1_" + name
                    + "(" + String.join(",", arguments) + ");}"));
            return 1;
        }
        void rewriteBuiltins(Options options) {
            for (String function : declaredFunctions) if (TEXTURE_FUNCTIONS.containsKey(function)
                    || Set.of("shadow2D", "ftransform", "dFdy", "dFdyFine", "dFdyCoarse").contains(function)) {
                fail("User-defined overload of rewritten builtin is unsupported: " + function);
            }
            fuseScales();
            List<Edit> removals = edits.stream().sorted(Comparator.comparingInt(Edit::start)).toList();
            var depthFlow = options.reversedDepthReads() ? depthSamplerFlow() : null;
            int removal = 0;
            for (int i = 0; i < tokens.size(); i++) {
                Token token = tokens.get(i);
                while (removal < removals.size() && removals.get(removal).end <= token.start) removal++;
                if (removal < removals.size() && removals.get(removal).start <= token.start && removals.get(removal).end >= token.end) continue;
                if (token.kind == Kind.NUMBER) {
                    String exact = FloatLiterals.exact(token.text);
                    if (!exact.equals(token.text)) replace(token, exact);
                    continue;
                }
                if (token.kind != Kind.IDENTIFIER) continue;
                String name = token.text;
                boolean call = i + 1 < tokens.size() && tokens.get(i + 1).text.equals("(") && (i == 0 || !tokens.get(i - 1).text.equals("."));
                if (depthFlow != null && depthFlow.isDepth(name, i)) {
                    String consumer = i >= 2 && tokens.get(i - 1).text.equals("(") ? tokens.get(i - 2).text : "";
                    String normalized = TEXTURE_FUNCTIONS.getOrDefault(consumer, consumer);
                    if (!DEPTH_READS.contains(normalized) && !Set.of("textureSize", "textureQueryLevels", "textureQueryLod").contains(normalized)
                            && !depthFlow.calls().contains(i)) error(token, "Unsupported camera depth sampler flow");
                }
                if (depthFlow != null && linearDepth && call && name.equals("GetLinearDepth") && readsDepth(depthFlow, i + 2)) {
                    helpers.add("linearDepth"); replace(token, PREFIX + "linearDepth");
                    Token read = tokens.get(i + 2);
                    replace(read, TEXTURE_FUNCTIONS.getOrDefault(read.text, read.text));
                    i += 2; continue;
                }
                if (depthFlow != null && call && i + 3 < tokens.size() && tokens.get(i + 3).text.equals(",")) {
                    String sampler = tokens.get(i + 2).text;
                    String normalized = TEXTURE_FUNCTIONS.getOrDefault(name, name);
                    if (DEPTH_READS.contains(normalized) && depthFlow.isDepth(sampler, i + 2)) {
                        replace(token, "vec4(1.0 - " + normalized);
                        int end = tokens.get(closing(i + 1, "(", ")")).end;
                        edits.add(new Edit(end, end, normalized.startsWith("textureGather") ? ")" : ".x)"));
                        continue;
                    }
                }
                if (call && TEXTURE_FUNCTIONS.containsKey(name)) {
                    replace(token, TEXTURE_FUNCTIONS.get(name)); continue;
                }
                if (call && name.equals("shadow2D")) {
                    helpers.add("shadow2D"); replace(token, PREFIX + "shadow2D"); continue;
                }
                if (call && (name.equals("dFdy") || name.equals("dFdyFine") || name.equals("dFdyCoarse"))) {
                    helpers.add(name); replace(token, PREFIX + name); continue;
                }
                // A discarded pixel ends at once in NVIDIA's OpenGL, and its neighbors then read later textures from their largest level.
                // Vulkan's discard lets it go on as their helper.
                if (name.equals("discard") && stage == Stage.FRAGMENT) {
                    helpers.add("terminateInvocation"); replace(token, "terminateInvocation"); continue;
                }
                if (call && EXACT_BUILTINS.containsKey(name) && !declaredFunctions.contains(name)) {
                    helpers.add("dot"); helpers.add(name); replace(token, PREFIX + name); continue;
                }
                if (call && name.equals("ftransform")) {
                    if (stage != Stage.VERTEX) error(token, "ftransform is only supported in vertex shaders");
                    modelViewProjection();
                    hostAttribute("vertex", type("vec4", 0), "gl_Vertex", "Original "+(scene?"scene":"fullscreen")+" gl_Vertex value; no implicit constants or native-layout aliases");
                    sectionVertex();
                    helpers.add("ftransform"); replace(token, PREFIX + "ftransform"); continue;
                }
                if (!name.startsWith("gl_")) continue;
                switch (name) {
                    case "gl_Position" -> { if (stage != Stage.VERTEX) error(token, "gl_Position in fragment stage"); }
                    case "gl_FragDepth", "gl_FrontFacing" -> {
                        if (stage != Stage.FRAGMENT) error(token, "Fragment builtin in vertex stage");
                        if (forwardFragmentDepth && name.equals("gl_FragDepth"))
                            error(token, "Terrain gl_FragDepth requires a separately verified forward-depth write");
                    }
                    case "gl_FragCoord" -> {
                        if (stage != Stage.FRAGMENT) error(token, "Fragment coordinates in vertex stage");
                        hostUniform("viewportHeight", type("float", 0), "VIEWPORT_HEIGHT", "Positive framebuffer viewport height in pixels; viewport origin must be (0,0)");
                        helpers.add("fragCoord"); replace(token, PREFIX + "fragCoord()");
                    }
                    case "gl_FragColor" -> {
                        if (stage != Stage.FRAGMENT) error(token, "Fragment output in vertex stage");
                        fragColor = true; replace(token, PREFIX + "fragColor");
                    }
                    case "gl_FragData" -> {
                        if (stage != Stage.FRAGMENT) error(token, "Fragment output in vertex stage");
                        int index = indexed(i, token);
                        if (index > 31) error(token, "Fragment output location exceeds 31");
                        fragData.add(index);
                        edits.add(new Edit(token.start, tokens.get(i + 3).end, PREFIX + "fragData" + index)); i += 3;
                    }
                    case "gl_Vertex", "gl_Color", "gl_MultiTexCoord0", "gl_MultiTexCoord1" -> {
                        if (stage != Stage.VERTEX) error(token, "Legacy vertex input in fragment stage");
                        String suffix = switch (name) {
                            case "gl_Vertex" -> "vertex"; case "gl_Color" -> "color";
                            case "gl_MultiTexCoord0" -> "texCoord0"; default -> "texCoord1";
                        };
                        hostAttribute(suffix, type("vec4", 0), name, "Original "+(scene?"scene":"fullscreen")+" " + name + " value; no implicit constants or native-layout aliases");
                        replace(token, name.equals("gl_Vertex") ? sectionVertex() : PREFIX + suffix);
                    }
                    case "gl_VertexID"->{
                        if(!scene||stage!=Stage.VERTEX)error(token,"Unresolved builtin gl_VertexID requires explicit scene vertex translation");
                        requireHost(new HostRequirement("DRAW_VERTEX_INDEX","",type("int",0),"Preserve the original logical vertex ordering and first/base vertex. Vulkan gl_VertexIndex includes firstVertex for nonindexed draws and index plus vertexOffset for indexed draws; chunk rebasing or geometry reordering requires a verified adapter."));
                        replace(token,"gl_VertexIndex");
                    }
                    case "gl_Normal"->{
                        if(!scene||stage!=Stage.VERTEX)error(token,"Unresolved builtin gl_Normal requires explicit scene vertex translation");
                        hostAttribute("normal",type("vec3",0),"gl_Normal","Original scene normal in its original coordinate/quantization convention; derive/provide actual geometry data, never a constant substitute");replace(token,PREFIX+"normal");
                    }
                    case "gl_NormalMatrix"->{
                        if(!scene)error(token,"Unresolved builtin gl_NormalMatrix requires explicit scene translation");
                        hostUniform("normalMatrix",type("mat3",0),"NORMAL_MATRIX","Original per-draw inverse-transpose normal matrix; not an alias for a global camera rotation");replace(token,PREFIX+"normalMatrix");
                    }
                    case "gl_ModelViewProjectionMatrix" -> replace(token, modelViewProjection());
                    case "gl_ModelViewMatrix", "gl_ProjectionMatrix" -> {
                        String suffix = name.equals("gl_ModelViewMatrix") ? "modelView" : "projection";
                        hostUniform(suffix, type("mat4", 0), name, "Original GL matrix before Vulkan clip conversion");
                        replace(token, PREFIX + suffix);
                    }
                    case "gl_TextureMatrix" -> {
                        int index = indexed(i, token);
                        if (index > 7) error(token, "Texture matrix index exceeds supported host contract");
                        String suffix = "textureMatrix" + index;
                        hostUniform(suffix, type("mat4", 0), "TEXTURE_MATRIX_" + index, "Original GL texture matrix for this texture unit");
                        edits.add(new Edit(token.start, tokens.get(i + 3).end, PREFIX + suffix)); i += 3;
                    }
                    case "gl_Fog" -> {
                        if (i + 2 >= tokens.size() || !tokens.get(i + 1).text.equals(".")) error(token, "Whole gl_Fog aggregate is unsupported");
                        String member = tokens.get(i + 2).text;
                        if (!Set.of("color", "density", "start", "end", "scale").contains(member)) error(token, "Unsupported fog member");
                        String suffix = "fog_" + member;
                        hostUniform(suffix, type(member.equals("color") ? "vec4" : "float", 0), "FOG_" + member.toUpperCase(java.util.Locale.ROOT), "Original GL fog state member; no inferred default");
                        edits.add(new Edit(token.start, tokens.get(i + 2).end, PREFIX + suffix)); i += 2;
                    }
                    default -> error(token, "Unresolved builtin " + name);
                }
            }
        }

        /** A non-overloaded helper with one sampler parameter can share the conversion when every
         * call passes a literal camera depth binding. Mixed or forwarded sampler flows fail closed. */
        private DepthFlow depthSamplerFlow() {
            var definitions = new TreeMap<String, DepthParameter>();
            var callsByName = new TreeMap<String,List<List<TokenRange>>>();
            var ambiguous = new java.util.HashSet<String>();
            var signatures = new java.util.HashSet<String>();
            for (int i = 0; i + 2 < tokens.size(); i++) {
                String function = tokens.get(i).text;
                if (!declaredFunctions.contains(function) || !tokens.get(i + 1).text.equals("(")) continue;
                int end = closing(i + 1, "(", ")");
                var arguments = arguments(i + 1, end);
                if (end + 1 < tokens.size() && tokens.get(end + 1).text.equals("{")) {
                    if (!signatures.add(function)) ambiguous.add(function);
                    List<Integer> samplerIndexes = new ArrayList<>();
                    for (int j = 0; j < arguments.size(); j++) {
                        TokenRange range = arguments.get(j);
                        if (range.end() == range.start() + 2 && tokens.get(range.start()).text.equals("sampler2D")
                                && tokens.get(range.start() + 1).kind == Kind.IDENTIFIER) samplerIndexes.add(j);
                    }
                    if (samplerIndexes.size() == 1) {
                        int index = samplerIndexes.getFirst();
                        definitions.put(function, new DepthParameter(index, tokens.get(arguments.get(index).start() + 1).text,
                                end + 2, closing(end + 1, "{", "}")));
                    }
                } else callsByName.computeIfAbsent(function, key -> new ArrayList<>()).add(arguments);
            }
            var aliases = new ArrayList<DepthParameter>();
            var allowedCalls = new java.util.HashSet<Integer>();
            for (var entry : definitions.entrySet()) {
                if (ambiguous.contains(entry.getKey())) continue;
                var parameter = entry.getValue();
                var calls = callsByName.getOrDefault(entry.getKey(), List.of());
                if (calls.isEmpty()) continue;
                var direct = new ArrayList<Integer>();
                for (var call : calls) {
                    if (parameter.index() >= call.size()) break;
                    TokenRange arg = call.get(parameter.index());
                    if (arg.end() != arg.start() + 1 || !CAMERA_DEPTH_SAMPLERS.contains(tokens.get(arg.start()).text)) break;
                    direct.add(arg.start());
                }
                if (direct.size() == calls.size()) {
                    aliases.add(parameter);
                    allowedCalls.addAll(direct);
                }
            }
            return new DepthFlow(aliases, allowedCalls);
        }

        private List<TokenRange> arguments(int opening, int end) {
            var result = new ArrayList<TokenRange>();
            int start = opening + 1, nest = 0;
            for (int i = start; i < end; i++) {
                String symbol = tokens.get(i).text;
                if (symbol.equals("(") || symbol.equals("[")) nest++;
                else if (symbol.equals(")") || symbol.equals("]")) nest--;
                else if (nest == 0 && symbol.equals(",")) {
                    result.add(new TokenRange(start, i));
                    start = i + 1;
                }
            }
            if (start < end) result.add(new TokenRange(start, end));
            return result;
        }

        private int closing(int opening, String left, String right) {
            int depth = 0;
            for (int i = opening; i < tokens.size(); i++) {
                Token token = tokens.get(i);
                if (token.text.equals(left)) depth++;
                else if (token.text.equals(right) && --depth == 0) return i;
            }
            error(tokens.get(opening), "Unclosed camera depth expression");
            throw new AssertionError();
        }
        int indexed(int index, Token token) {
            if (index + 3 >= tokens.size() || !tokens.get(index + 1).text.equals("[")
                    || !tokens.get(index + 2).text.matches("[0-9]+") || !tokens.get(index + 3).text.equals("]")) {
                error(token, "Only literal indices are supported for " + token.text);
            }
            return integer(tokens.get(index + 2), "Builtin index");
        }
        /**
         * Model programs multiply the two matrices themselves, as Iris makes them do. Layers of one model at nearly the
         * same depth are ordered by the rounding, so a product from the CPU can show another layer. The other programs keep
         * the CPU's product: the stripes of the world border are closer to Iris with it (minecraft-det-p6fin7).
         */
        String modelViewProjection() {
            if (!multipliesMatrices) {
                hostUniform("modelViewProjection", type("mat4", 0), "gl_ModelViewProjectionMatrix", "Original GL matrix before Vulkan clip conversion");
                return PREFIX + "modelViewProjection";
            }
            hostUniform("projection", type("mat4", 0), "gl_ProjectionMatrix", "Original GL matrix before Vulkan clip conversion");
            hostUniform("modelView", type("mat4", 0), "gl_ModelViewMatrix", "Original GL matrix before Vulkan clip conversion");
            return "(" + PREFIX + "projection * " + PREFIX + "modelView)";
        }
        void hostUniform(String suffix, ValueType value, String semantic, String description) {
            String name = PREFIX + suffix;
            uniforms.putIfAbsent(name, new Declaration(name, value, "", false, null, List.of(), EnumSet.of(stage)));
            requireHost(new HostRequirement(semantic,name,value,description));
        }
        void hostAttribute(String suffix, ValueType value, String semantic, String description) {
            String name = PREFIX + suffix;
            inputs.putIfAbsent(name, new Declaration(name, value, "", false, null, List.of(), EnumSet.of(stage)));
            requireHost(new HostRequirement(semantic,name,value,description));
        }
        private final Map<String, Declaration> unpacked = new TreeMap<>();
        void packTerrain() {
            for (String name : UNPACKED.keySet()) {
                var input = inputs.remove(name);
                if (input == null) continue;
                unpacked.put(name, input);
                requirements.remove(name);
            }
            hostAttribute("terrainPosition", type("uvec2", 0), "TERRAIN_POSITION", "Packed section-local position and flags");
            hostAttribute("terrainData", type("uvec4", 0), "TERRAIN_DATA", "Packed texture, light, material, normal, tangent and midpoint");
            hostAttribute("terrainBlock", type("uint", 0), "TERRAIN_BLOCK", "Packed at_midBlock");
            hostAttribute("textureShrink", type("vec2", 0), "TERRAIN_TEXTURE_SHRINK", "Atlas-dependent inset of texture coordinates, one value per instance");
        }
        /** Declares the unpacked inputs and the function that fills them. */
        private void unpackTerrain(StringBuilder target) {
            for (var input : unpacked.values()) target.append(declare(input.type(), input.name())).append(";\n");
            target.append("void ").append(PREFIX).append("unpackTerrain(){uvec2 p=").append(TERRAIN_POSITION).append(";uvec4 d=").append(TERRAIN_DATA)
                    .append(";uint b=").append(TERRAIN_BLOCK).append(";\n");
            if (unpacked.containsKey(PREFIX + "normal") || unpacked.containsKey("at_tangent")) target.append(UNPACKED_BASIS);
            for (var input : unpacked.values()) {
                String size = switch (input.type().glslType()) {
                    case "vec4" -> "";
                    case "vec3" -> ".xyz";
                    case "vec2" -> ".xy";
                    case "float" -> ".x";
                    default -> { fail("Unsupported terrain input type " + input.type().glslType() + " " + input.name()); yield ""; }
                };
                target.append(input.name()).append('=').append(UNPACKED.get(input.name())).append(size).append(";\n");
            }
            target.append("}\n");
        }
        /** The expression that stands for gl_Vertex. */
        String sectionVertex() {
            if (!sectionOffsets) return PREFIX + "vertex";
            hostAttribute("regionOffset", type("vec3", 0), "TERRAIN_REGION_OFFSET", "Camera-relative origin of the section's region, one value per instance");
            hostAttribute("sectionOffset", type("vec3", 0), "TERRAIN_SECTION_OFFSET", "Section origin inside its region, one value per instance");
            helpers.add("sectionVertex");
            return PREFIX + "sectionVertex()";
        }
        void requireHost(HostRequirement requirement){
            var previous=requirements.putIfAbsent(requirement.variable(),requirement);
            if(previous!=null&&(!previous.semantic().equals(requirement.semantic())||!Objects.equals(previous.type(),requirement.type())))fail("Inconsistent generated host requirement: "+requirement.variable());
        }
        void replace(Token token, String replacement) { edits.add(new Edit(token.start, token.end, replacement)); }
        Edit blank(int start, int end) { return new Edit(start, end, blankPreservingComments(source.substring(start, end))); }
        void error(Token token, String message) { fail(stage + " at preprocessed line " + token.line + ": " + message); }
        String emit(Contract contract) {
            StringBuilder prefix = new StringBuilder(extensions.stream().anyMatch(line -> line.contains("GL_EXT_ray_query")) ? "#version 460\n" : "#version 450\n");
            if (helpers.contains("terminateInvocation")) prefix.append("#extension GL_EXT_terminate_invocation : require\n");
            for (String extension : extensions) prefix.append(extension).append('\n');
            prefix.append("#line 1 2147483646\n");
            UniformBlock block = contract.uniformBlock();
            if (!block.members().isEmpty()) {
                prefix.append("layout(std140, set=").append(block.descriptorSet()).append(", binding=").append(block.binding())
                        .append(") uniform ").append(block.name()).append(" {\n");
                for (UniformMember member : block.members()) prefix.append("layout(offset=").append(member.offset()).append(") ")
                        .append(declare(member.type(), member.name())).append(";\n");
                prefix.append("};\n");
            }
            for (Sampler sampler : contract.samplers()) if (sampler.declaredStages().contains(stage)) {
                prefix.append("layout(set=").append(sampler.descriptorSet()).append(", binding=").append(sampler.binding()).append(") uniform ")
                        .append(declare(sampler.type(), sampler.name())).append(";\n");
            }
            prefix.append(structures);
            for(StageStorageResource resource:contract.storageResources())if(resource.stage()==stage){
                String body=storage.declarations().stream().filter(item->item.resource().name().equals(resource.resource().name())).findFirst().orElseThrow().blockBody();
                prefix.append(ComputeShaderTranslator.storageDeclaration(resource.resource(),body));
                prefix.append("#line 1 2147483646\n");
            }
            for (InterfaceVariable varying : contract.varyings()) {
                if (!(stage == Stage.VERTEX ? outputs : inputs).containsKey(varying.name())) continue;
                prefix.append("layout(location=").append(varying.location()).append(") ");
                if (varying.centroid()) prefix.append("centroid ");
                prefix.append(varying.interpolation()).append(stage == Stage.VERTEX ? " out " : " in ")
                        .append(declare(varying.type(), varying.name())).append(";\n");
            }
            if (stage == Stage.VERTEX) for (InterfaceVariable attribute : contract.attributes()) {
                prefix.append("layout(location=").append(attribute.location()).append(") in ").append(declare(attribute.type(), attribute.name())).append(";\n");
            }
            if (packedTerrain && stage == Stage.VERTEX) unpackTerrain(prefix);
            if (stage == Stage.FRAGMENT) for (FragmentOutput output : contract.outputs()) {
                prefix.append("layout(location=").append(output.location()).append(") out vec4 ").append(output.name()).append(";\n");
            }
            if (helpers.contains("sectionVertex")) prefix.append("vec4 ").append(PREFIX).append("sectionVertex(){precise vec3 p=(")
                    .append(PREFIX).append("vertex.xyz+").append(REGION_OFFSET).append(")+").append(SECTION_OFFSET).append(";return vec4(p,")
                    .append(PREFIX).append("vertex.w);}\n");
            if (helpers.contains("ftransform")) prefix.append("vec4 ").append(PREFIX).append("ftransform(){return ")
                    .append(modelViewProjection()).append(" * ").append(sectionOffsets ? PREFIX + "sectionVertex()" : PREFIX + "vertex").append(";}\n");
            if (helpers.contains("fragCoord")) prefix.append("vec4 ").append(PREFIX).append("fragCoord(){return vec4(gl_FragCoord.x,")
                    .append(glRasterOrientation ? "0.0*" + PREFIX + "viewportHeight+gl_FragCoord.y," : PREFIX + "viewportHeight-gl_FragCoord.y,")
                    .append(forwardFragmentDepth ? "1.0-gl_FragCoord.z,gl_FragCoord.w" : "gl_FragCoord.zw").append(");}\n");
            if (helpers.contains("shadow2D")) {
                prefix.append("vec4 ").append(PREFIX).append("shadow2D(sampler2DShadow s,vec3 p){return vec4(texture(s,p));}\n");
                if (stage == Stage.FRAGMENT) prefix.append("vec4 ").append(PREFIX).append("shadow2D(sampler2DShadow s,vec3 p,float bias){return vec4(texture(s,p,bias));}\n");
            }
            for (String derivative : List.of("dFdy", "dFdyFine", "dFdyCoarse")) if (helpers.contains(derivative)) {
                for (String type : List.of("float", "vec2", "vec3", "vec4")) prefix.append(type).append(' ').append(PREFIX).append(derivative)
                        .append('(').append(type).append(glRasterOrientation ? " p){return " : " p){return -").append(derivative).append("(p);}\n");
            }
            if (helpers.contains("dot")) prefix.append(DOT); // First: the others use it.
            // Sorted: another order would be another shader to the driver cache.
            helpers.stream().filter(name -> EXACT_BUILTINS.containsKey(name) && !name.equals("dot")).sorted().map(EXACT_BUILTINS::get).forEach(prefix::append);
            if (helpers.contains("scaled")) prefix.append(SCALED);
            if (helpers.contains("linearDepth")) prefix.append(LINEAR_DEPTH_HELPER);
            prefix.append("#line 1 0\n");
            edits.sort(Comparator.comparingInt(Edit::start));
            int cursor = 0;
            for (Edit edit : edits) {
                if (edit.start < cursor) fail("Overlapping translation edits");
                prefix.append(source, cursor, edit.start).append(edit.replacement); cursor = edit.end;
            }
            prefix.append(source, cursor, source.length());
            if (stage == Stage.VERTEX) prefix.append("\n#line 1 2147483646\nvoid main(){").append(packedTerrain ? PREFIX + "unpackTerrain();" : "").append(PREFIX).append("legacyMain();")
                    .append(glRasterOrientation ? "" : "gl_Position.y=-gl_Position.y;").append(standardClipDepth ? "gl_Position.z=(gl_Position.w-gl_Position.z)*0.5;}\n" : "gl_Position.z=(gl_Position.z+gl_Position.w)*0.5;}\n");
            if (prefix.length() > limits.maxSourceCharacters() * 2L) fail("Translated output exceeds character budget");
            return prefix.toString();
        }
    }

    private record Declaration(String name, ValueType type, String interpolation, boolean centroid, String initialValue,
                               List<String> initialComponents, Set<Stage> stages) {}
    private record Layout(int alignment, int size, int arrayStride, int matrixStride) {}
    private record TokenRange(int start, int end) {}
    private record DepthParameter(int index, String name, int start, int end) {}
    private record DepthFlow(List<DepthParameter> parameters, Set<Integer> calls) {
        boolean isDepth(String name, int position) {
            return CAMERA_DEPTH_SAMPLERS.contains(name) || parameters.stream().anyMatch(p ->
                    position >= p.start() && position < p.end() && name.equals(p.name()));
        }
    }
    private record Edit(int start, int end, String replacement) {}
    private enum Kind { IDENTIFIER, NUMBER, SYMBOL, DIRECTIVE }
    private record Token(Kind kind, String text, int start, int end, int line) {}

    private List<Token> lex(String source) {
        List<Token> result = new ArrayList<>();
        int cursor = 0, line = 1;
        boolean lineStart = true;
        while (cursor < source.length()) {
            int start = cursor, tokenLine = line;
            char c = source.charAt(cursor);
            if (Character.isWhitespace(c)) { if (c == '\n') { line++; lineStart = true; } cursor++; continue; }
            if (c == '\0') fail("NUL in shader source");
            if (source.startsWith("//", cursor)) { int end = source.indexOf('\n', cursor); cursor = end < 0 ? source.length() : end; continue; }
            if (source.startsWith("/*", cursor)) {
                int end = source.indexOf("*/", cursor + 2);
                if (end < 0) fail("Unterminated shader comment");
                for (int i = cursor; i < end + 2; i++) if (source.charAt(i) == '\n') { line++; lineStart = true; }
                cursor = end + 2; continue;
            }
            Kind kind;
            if (c == '#' && lineStart) {
                kind = Kind.DIRECTIVE;
                int end = source.indexOf('\n', cursor); cursor = end < 0 ? source.length() : end;
            } else if (Character.isLetter(c) || c == '_') {
                kind = Kind.IDENTIFIER; cursor++;
                while (cursor < source.length() && (Character.isLetterOrDigit(source.charAt(cursor)) || source.charAt(cursor) == '_')) cursor++;
            } else if (Character.isDigit(c) || (c == '.' && cursor + 1 < source.length() && Character.isDigit(source.charAt(cursor + 1)))) {
                kind = Kind.NUMBER; cursor++;
                while (cursor < source.length()) {
                    char next = source.charAt(cursor), previous = source.charAt(cursor - 1);
                    if (Character.isLetterOrDigit(next) || next == '.' || next == '_' || ((next == '+' || next == '-') && (previous == 'e' || previous == 'E'))) cursor++;
                    else break;
                }
            } else {
                if (c == '"' || c == '\'' || c == '\\' || c == '#') fail("Unexpected token in preprocessed GLSL at line " + line);
                kind = Kind.SYMBOL; cursor++;
            }
            result.add(new Token(kind, source.substring(start, cursor), start, cursor, tokenLine));
            if (result.size() > limits.maxTokens()) fail("Translation token budget exceeded");
            lineStart = false;
        }
        return result;
    }
    private ValueType type(String name, int arrayLength) {
        if (name.matches("[iu]?sampler(?:1D|2D|3D|Cube|1DArray|2DArray|CubeArray|2DMS|2DMSArray)(?:Shadow)?")) {
            return new ValueType(name, arrayLength, 1, 1, false, true);
        }
        if (Set.of("float", "int", "uint", "bool").contains(name)) return new ValueType(name, arrayLength, 1, 1, !name.equals("float"), false);
        if (name.matches("[iub]?vec[234]")) return new ValueType(name, arrayLength, name.charAt(name.length() - 1) - '0', 1, !name.startsWith("vec"), false);
        if (name.matches("mat[234](?:x[234])?")) {
            int columns = name.charAt(3) - '0', rows = name.length() == 4 ? columns : name.charAt(5) - '0';
            return new ValueType(name, arrayLength, rows, columns, false, false);
        }
        fail("Unsupported resource/interface type: " + name); return null;
    }
    private Layout layout(ValueType type) {
        if (type.opaque()) fail("Opaque type cannot be placed in std140 block");
        int alignment = type.columns() > 1 ? 16 : type.rows() == 1 ? 4 : type.rows() == 2 ? 8 : 16;
        int size = type.columns() > 1 ? type.columns() * 16 : type.rows() * 4;
        int matrixStride = type.columns() > 1 ? 16 : 0, arrayStride = 0;
        if (type.arrayLength() > 0) {
            alignment = align(alignment, 16); arrayStride = align(size, alignment);
            size = Math.multiplyExact(arrayStride, type.arrayLength());
        }
        return new Layout(alignment, size, arrayStride, matrixStride);
    }
    private int locations(ValueType type) { return Math.multiplyExact(type.columns(), Math.max(1, type.arrayLength())); }
    private void checkLocation(int first, int count) {
        if ((long) first + count > limits.maxLocations()) fail("Stage interface exceeds configured location limit");
    }
    private static Map<String, Declaration> merge(Map<String, Declaration> first, Map<String, Declaration> second, String category) {
        Map<String, Declaration> result = new TreeMap<>(first);
        for (Declaration value : second.values()) {
            Declaration previous = result.get(value.name);
            if (previous == null) result.put(value.name, value);
            else {
                if (!previous.type.equals(value.type) || !previous.interpolation.equals(value.interpolation) || previous.centroid != value.centroid) {
                    fail("Mismatched " + category + " across stages: " + value.name);
                }
                if (previous.initialValue != null && value.initialValue != null && !previous.initialValue.equals(value.initialValue)) {
                    fail("Mismatched uniform initializers across stages: " + value.name);
                }
                Set<Stage> stages = EnumSet.copyOf(previous.stages); stages.addAll(value.stages);
                result.put(value.name, new Declaration(value.name, value.type, value.interpolation, value.centroid,
                        previous.initialValue != null ? previous.initialValue : value.initialValue,
                        previous.initialValue != null ? previous.initialComponents : value.initialComponents, stages));
            }
        }
        return result;
    }
    private static String declare(ValueType type, String name) { return type.glslType() + " " + name + (type.arrayLength() == 0 ? "" : "[" + type.arrayLength() + "]"); }
    private static String scalarLiteral(ValueType type, String value) {
        String base = type.glslType();
        boolean bool = base.equals("bool") || base.startsWith("bvec");
        boolean integer = base.equals("int") || base.startsWith("ivec");
        boolean unsigned = base.equals("uint") || base.startsWith("uvec");
        try {
            if (bool) {
                if (!value.equals("true") && !value.equals("false")) fail("Boolean uniform initializer must be a boolean literal");
                return value;
            }
            if (integer) {
                if (!value.matches("[+-]?(?:0|[1-9][0-9]*)")) fail("Integer uniform initializer must be a decimal literal without octal spelling");
                return Integer.toString(Integer.parseInt(value));
            }
            if (unsigned) {
                if (!value.matches("[+]?(?:0|[1-9][0-9]*)[uU]?")) fail("Unsigned uniform initializer must be a decimal literal without octal spelling");
                long number = Long.parseLong(value.replaceAll("[uU]$", ""));
                if (number > 0xffff_ffffL) fail("Unsigned uniform initializer exceeds 32 bits");
                return Long.toString(number);
            }
            if (!value.matches("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?[fF]?")) fail("Float uniform initializer must be a decimal literal");
            if (value.matches("[+-]?0[0-9]+")) fail("Float uniform initializer cannot use an octal integer spelling");
            float number = Float.parseFloat(value);
            if (!Float.isFinite(number)) fail("Float uniform initializer is not finite");
            return Float.toString(number);
        } catch (NumberFormatException error) {
            fail("Uniform initializer literal is out of range");
            return "";
        }
    }
    private static Map<Integer, String> withGeneratedSource(Map<Integer, String> sourceIds,boolean scene) {
        Map<Integer, String> result = new LinkedHashMap<>(sourceIds);
        if (result.putIfAbsent(2147483646, scene?"<generated-scene-translation>":"<generated-fullscreen-translation>") != null) fail("Generated source ID collides with input source mapping");
        return result;
    }
    private static int align(int value, int alignment) { return Math.multiplyExact(Math.floorDiv(Math.addExact(value, alignment - 1), alignment), alignment); }
    private static int integer(Token token, String description) {
        try { return Integer.parseInt(token.text); }
        catch (NumberFormatException error) { fail(description + " is out of range at line " + token.line); return 0; }
    }
    private static String blankPreservingComments(String source) {
        StringBuilder result = new StringBuilder(source.length());
        int cursor = 0;
        while (cursor < source.length()) {
            if (source.startsWith("/*", cursor)) {
                int end = source.indexOf("*/", cursor + 2);
                if (end < 0) fail("Unterminated declaration comment");
                result.append(source, cursor, end + 2); cursor = end + 2;
            } else if (source.startsWith("//", cursor)) {
                int end = source.indexOf('\n', cursor);
                if (end < 0) end = source.length();
                result.append(source, cursor, end); cursor = end;
            } else {
                char c = source.charAt(cursor++); result.append(c == '\n' || c == '\r' ? c : ' ');
            }
        }
        return result.toString();
    }
    private static Map<String, String> textureFunctions() {
        Map<String, String> result = new TreeMap<>();
        for (String dimension : List.of("1D", "2D", "3D", "Cube")) {
            result.put("texture" + dimension, "texture");
            result.put("texture" + dimension + "Lod", "textureLod");
            result.put("texture" + dimension + "Proj", "textureProj");
            result.put("texture" + dimension + "ProjLod", "textureProjLod");
        }
        return Map.copyOf(result);
    }
    private static String hash(String source) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static void fail(String message) { throw new TranslationException(message); }
}
