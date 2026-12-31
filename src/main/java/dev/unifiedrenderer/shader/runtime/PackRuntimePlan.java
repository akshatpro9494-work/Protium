package dev.unifiedrenderer.shader.runtime;

import com.mojang.renderpearl.api.GpuFormat;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.*;
import dev.unifiedrenderer.shader.ShaderDirectives;
import dev.unifiedrenderer.shader.ShaderDirectives.*;
import dev.unifiedrenderer.shader.ShaderProgramPlan.Family;
import dev.unifiedrenderer.shader.ShaderPrograms.Stage;
import java.util.*;
import java.util.regex.Pattern;

/** Original bounded pack image/schedule adapter; never allocates, submits, or fabricates scene data. */
public final class PackRuntimePlan {
    private static final int MAX_ITEMS = 16_384;
    private static final Pattern ID = Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,63}");
    private static final Pattern INTEGER = Pattern.compile("[0-9]+");
    private static final Pattern DECIMAL = Pattern.compile("[0-9]+\\.[0-9]+(?:[eE][+-]?[0-9]+)?");
    private static final List<String> ALIASES = List.of("gcolor","gdepth","gnormal","composite","gaux1","gaux2","gaux3","gaux4");
    public enum ClearKind { FOG, CONSTANT }
    public record Issue(String code, String subject, String message) { }
    public record Clear(ClearKind kind, ColorClear value) {
        public Clear { Objects.requireNonNull(kind); if ((kind == ClearKind.CONSTANT) != (value != null)) throw new IllegalArgumentException("Constant clear needs a value; fog is supplied at execution"); }
        public ColorClear resolve(ColorClear actualFog) { if(kind==ClearKind.FOG&&actualFog==null)throw new IllegalStateException("Actual scene fog clear is required"); return kind == ClearKind.FOG ? actualFog : value; }
    }
    public record Buffer(int index, TextureFormat requestedFormat, Optional<GpuFormat> format,
                         int width, int height, int mipLevels, boolean clearEveryFrame, Clear clear) {
        public Buffer { target(index); Objects.requireNonNull(requestedFormat); Objects.requireNonNull(format); Objects.requireNonNull(clear); }
        public String id() { return "colortex" + index; }
        public boolean temporal() { return !clearEveryFrame; }
        /** Graphics cards draw into no three-channel format, so such a target has a fourth channel that programs read as one. */
        public boolean opaque() { return requestedFormat.name().matches("RGB(8|16|32).*"); }
    }
    /** Fragment metadata and sampled names must be from the actual active/translated program contract. */
    public record Fullscreen(String id, Family family, Result fragment, List<String> sampledNames, boolean computeCompanion) {
        public Fullscreen {
            identifier(id); Objects.requireNonNull(family); Objects.requireNonNull(fragment);
            if(!id.equals(family.prefix())&&!id.matches(family.prefix()+"[1-9][0-9]?"))throw new IllegalArgumentException("Pass ID must be a canonical family basename: "+id);
            if(family==Family.FINAL&&!id.equals("final"))throw new IllegalArgumentException("Final cannot be numbered");
            if (fragment.stage() != Stage.FRAGMENT) throw new IllegalArgumentException("Fullscreen directives must describe fragment source");
            sampledNames = List.copyOf(sampledNames);
            if (sampledNames.size() > RenderGraphPlan.MAX_READS) throw new IllegalArgumentException("Too many samplers");
            Set<String> seen = new HashSet<>();
            for (String name : sampledNames) { identifier(name); if (!seen.add(name)) throw new IllegalArgumentException("Duplicate sampler: " + name); }
        }
    }
    /** The part of its targets a fullscreen pass draws on: a size and a lower left corner, each as a share of the target. */
    public record Viewport(float scale, float x, float y) {
        public static final Viewport FULL = new Viewport(1, 0, 0);
        /** Iris takes "scale" or "scale x y" and leaves out a line that it cannot read. */
        static Viewport parse(String text) {
            try {
                String[] parts = text.split(" ");
                float scale = Float.parseFloat(parts[0]);
                return parts.length == 1 ? new Viewport(scale, 0, 0) : new Viewport(scale, Float.parseFloat(parts[1]), Float.parseFloat(parts[2]));
            } catch (NumberFormatException | ArrayIndexOutOfBoundsException unreadable) {
                return FULL;
            }
        }
        /** The pixels on a target whose first row is the top one. */
        public Area on(int width, int height) {
            int tall = (int) (height * scale);
            return new Area((int) (width * x), height - (int) (height * y) - tall, (int) (width * scale), tall);
        }
    }
    public record Area(int x, int y, int width, int height) {
        public Area { if (width <= 0 || height <= 0) throw new IllegalArgumentException("A fullscreen pass draws on no pixels"); }
    }
    public record PassPlan(String id, Family family, List<Integer> outputs, Map<String,Integer> colorReads,
                           List<String> externalReads, Set<Integer> mipmapsBefore, Map<Integer,Boolean> explicitFlips,
                           Set<Integer> implicitWrittenFlips, Set<Integer> additionalTrueFlips, Viewport viewport) {
        public PassPlan {
            Objects.requireNonNull(viewport);
            outputs=List.copyOf(outputs); colorReads=immutable(colorReads); externalReads=List.copyOf(externalReads);
            mipmapsBefore=Collections.unmodifiableSet(new TreeSet<>(mipmapsBefore)); explicitFlips=immutable(explicitFlips);
            implicitWrittenFlips=Collections.unmodifiableSet(new TreeSet<>(implicitWrittenFlips));
            additionalTrueFlips=Collections.unmodifiableSet(new TreeSet<>(additionalTrueFlips));
        }
    }
    /** Both physical sides need defined pixels. Null clear means import the actual final destination pixels, never zero-fill. Full reset includes clear=false temporal targets too. */
    public record Initialization(String resource, boolean everyFrame, Clear clear, int physicalSides) { }
    public record GraphTemplate(RenderGraphPlan graph, List<Initialization> initialization,
                                Map<String,List<String>> externalReads, String finalOutput, boolean resetBeforeFrame) {
        public GraphTemplate { initialization=List.copyOf(initialization); externalReads=immutable(externalReads); }
    }
    public record Plan(int width,int height,GpuFormat finalFormat,Map<Integer,Buffer> buffers,
                       List<PassPlan> passes,List<Issue> issues) {
        public Plan { buffers=immutable(buffers); passes=List.copyOf(passes); issues=List.copyOf(issues); }
        public boolean lowerable() { return issues.isEmpty(); }
        public GraphTemplate lower() {
            if (!lowerable()) throw new IllegalStateException("Pack graph is not lowerable: " + issues);
            if (passes.stream().anyMatch(pass -> !pass.viewport().equals(Viewport.FULL))) throw new IllegalStateException("The graph has no pass on a part of its targets");
            List<ResourceSpec> resources=new ArrayList<>(); List<Initialization> initialization=new ArrayList<>();
            for (Buffer buffer:buffers.values()) {
                resources.add(new ResourceSpec(buffer.id(),buffer.format().orElseThrow(),buffer.width(),buffer.height(),buffer.mipLevels(),HistoryPolicy.HISTORY));
                initialization.add(new Initialization(buffer.id(),buffer.clearEveryFrame(),buffer.clear(),2));
            }
            boolean finalPresent=passes.stream().anyMatch(pass->pass.family()==Family.FINAL);
            if(finalPresent) resources.add(new ResourceSpec("packFinal",finalFormat,width,height,1,HistoryPolicy.HISTORY));
            List<RenderGraphPlan.Pass> graphPasses=new ArrayList<>(); Map<String,List<String>> externals=new LinkedHashMap<>();
            String previous=null;
            for(PassPlan pass:passes) {
                List<Read> reads=pass.colorReads().entrySet().stream().map(entry->new Read(entry.getKey(),"colortex"+entry.getValue(),0)).toList();
                List<Attachment> colors=new ArrayList<>();
                if(pass.family()==Family.FINAL) {
                    colors.add(new Attachment("packFinal",0,LoadOp.LOAD,StoreOp.STORE,null,false,true,false));
                } else for(int index:pass.outputs()) {
                    // Iris records implicit written flips and then applies explicit true flips a second time.
                    boolean flip=pass.implicitWrittenFlips().contains(index) ^ pass.additionalTrueFlips().contains(index);
                    colors.add(new Attachment("colortex"+index,0,LoadOp.LOAD,StoreOp.STORE,null,false,flip,false));
                }
                graphPasses.add(new RenderGraphPlan.Pass(pass.id(),previous==null?List.of():List.of(previous),reads,colors,Optional.empty()));
                externals.put(pass.id(),pass.externalReads()); previous=pass.id();
            }
            if(finalPresent) initialization.add(new Initialization("packFinal",true,null,2));
            return new GraphTemplate(RenderGraphPlan.compile(resources,graphPasses),initialization,externals,finalPresent?"packFinal":null,true);
        }
    }
    private static final class Fields {
        TextureFormat format=TextureFormat.RGBA; boolean clear=true; Vec4 color;
        void merge(BufferSettings settings) { if(settings.format()!=null)format=settings.format(); if(settings.clear()!=null)clear=settings.clear(); if(settings.clearColor()!=null)color=settings.clearColor(); }
    }
    private PackRuntimePlan() { }

    /** The caller supplies verified global directive visitation order and actual execution order separately. */
    public static Plan compile(List<Result> directiveVisitOrder,List<Fullscreen> schedule,Set<Integer> sceneTargets,
                               Map<String,String> effectiveProperties,Map<String,String> optionMacros,
                               int width,int height,GpuFormat finalFormat) {
        Objects.requireNonNull(directiveVisitOrder);Objects.requireNonNull(schedule);Objects.requireNonNull(sceneTargets);
        Objects.requireNonNull(effectiveProperties);Objects.requireNonNull(optionMacros);Objects.requireNonNull(finalFormat);
        if(width<=0||height<=0||width>32768||height>32768) throw new IllegalArgumentException("Invalid planning viewport");
        if(directiveVisitOrder.size()>MAX_ITEMS||schedule.size()>RenderGraphPlan.MAX_PASSES||schedule.isEmpty()
                ||effectiveProperties.size()>32768||optionMacros.size()>32768) throw new IllegalArgumentException("Planning budget exceeded");
        if(finalFormat!=GpuFormat.RGBA8_UNORM&&finalFormat!=GpuFormat.RGBA16_FLOAT&&finalFormat!=GpuFormat.RGBA32_FLOAT)
            throw new IllegalArgumentException("Final destination must be an explicit supported color format");
        List<Issue> issues=new ArrayList<>(); Map<Integer,Fields> fields=new TreeMap<>(); Set<Integer> used=new TreeSet<>();
        for(int index:sceneTargets){target(index);used.add(index);}
        Set<String> sourceIds=new HashSet<>();
        for(Result source:directiveVisitOrder) {
            Objects.requireNonNull(source);if(source.stage()!=Stage.FRAGMENT)throw new IllegalArgumentException("Global target defaults require fragment directive visitation"); if(!sourceIds.add(source.resource())) throw new IllegalArgumentException("Duplicate directive source: "+source.resource());
            if(source.buffers().size()>64)throw new IllegalArgumentException("Too many directive buffer entries");
            if(source.hasErrors()) issues.add(new Issue("DIRECTIVE_ERRORS",source.resource(),"Reject active source directive errors before allocation"));
            for(var entry:source.buffers().entrySet()) {
                OptionalInt index=colorIndex(entry.getKey());
                if(index.isPresent()) fields.computeIfAbsent(index.getAsInt(),ignored->new Fields()).merge(entry.getValue());
            }
        }
        List<PassPlan> passes=new ArrayList<>(); Set<String> passIds=new HashSet<>(); Set<Integer> mipTargets=new TreeSet<>();
        int previousFamily=-1,previousIndex=-1; boolean finalSeen=false;
        for(Fullscreen pass:schedule) {
            if(!passIds.add(pass.id())) throw new IllegalArgumentException("Duplicate scheduled pass: "+pass.id());
            if(finalSeen) issues.add(new Issue("AFTER_FINAL",pass.id(),"Final must terminate the supplied schedule"));
            if(!Set.of(Family.DEFERRED,Family.COMPOSITE,Family.FINAL).contains(pass.family())) issues.add(new Issue("PROGRAM_FAMILY",pass.id(),"Only deferred/composite/final graphics lowering is implemented"));
            if(pass.family().ordinal()<previousFamily) issues.add(new Issue("FAMILY_ORDER",pass.id(),"Fullscreen families must not move backwards"));
            int numericIndex=pass.id().equals(pass.family().prefix())?0:Integer.parseInt(pass.id().substring(pass.family().prefix().length()));
            if(pass.family().ordinal()==previousFamily&&numericIndex<=previousIndex)issues.add(new Issue("NUMERIC_ORDER",pass.id(),"Pass numeric suffixes must increase within a family"));
            previousIndex=numericIndex;previousFamily=pass.family().ordinal(); finalSeen=pass.family()==Family.FINAL;
            if(pass.computeCompanion()) issues.add(new Issue("COMPUTE_COMPANION",pass.id(),"Required compute work cannot be omitted"));
            if(pass.fragment().hasErrors()) issues.add(new Issue("DIRECTIVE_ERRORS",pass.id(),"Scheduled fragment directives contain errors"));
            List<Integer> outputs=pass.family()==Family.FINAL?List.of():pass.fragment().renderTargets();
            if(pass.family()!=Family.FINAL&& !pass.fragment().explicitRenderTargets()) {
                if(pass.fragment().renderTargetOrigin()==TargetOrigin.DEFAULT_UNRESOLVED) outputs=List.of(0);
                else issues.add(new Issue("INVALID_OUTPUTS",pass.id(),"Invalid fragment output mapping"));
            }
            if(pass.family()!=Family.FINAL&&outputs.isEmpty()) issues.add(new Issue("EMPTY_OUTPUTS",pass.id(),"Current game graph requires color slot zero; explicit empty pack writes cannot be substituted"));
            Map<String,Integer> reads=new LinkedHashMap<>(); List<String> external=new ArrayList<>();
            for(String sampler:pass.sampledNames()) {
                OptionalInt index=colorIndex(sampler); if(index.isPresent()){reads.put(sampler,index.getAsInt());used.add(index.getAsInt());} else external.add(sampler);
            }
            Set<Integer> mips=new TreeSet<>();
            for(var entry:pass.fragment().buffers().entrySet()) if(Boolean.TRUE.equals(entry.getValue().mipmap())) {
                OptionalInt index=colorIndex(entry.getKey());if(index.isPresent()){mips.add(index.getAsInt());used.add(index.getAsInt());mipTargets.add(index.getAsInt());}
            }
            if(!mips.isEmpty()) issues.add(new Issue("MIPMAP_GENERATION",pass.id(),"Actual pre-pass mip generation is required for "+mips+"; current graph lowering cannot omit it"));
            Map<Integer,Boolean> explicit=flips(effectiveProperties,pass.id(),issues); Set<Integer> implicit=new TreeSet<>(),additional=new TreeSet<>();
            if(pass.family()!=Family.FINAL) for(int index:outputs) {used.add(index);if(!Boolean.FALSE.equals(explicit.get(index)))implicit.add(index);}
            for(var entry:explicit.entrySet()) if(entry.getValue()) {additional.add(entry.getKey());used.add(entry.getKey());}
            if(pass.family()==Family.FINAL&&!explicit.isEmpty()) issues.add(new Issue("FINAL_FLIP",pass.id(),"Final-pass flip properties need a separate verified final runtime"));
            if(!new HashSet<>(outputs).containsAll(additional)) issues.add(new Issue("UNWRITTEN_FLIP",pass.id(),"A standalone flip of an unwritten target needs an explicit routing operation"));
            for(String prefix:List.of("blend.","alphaTest.")) if(effectiveProperties.keySet().stream().anyMatch(key->key.equals(prefix+pass.id())||key.startsWith(prefix+pass.id()+".")))
                issues.add(new Issue("PASS_STATE",pass.id(),"Explicit "+prefix+" state is not lowered by this graphics subset"));
            String scale=effectiveProperties.get("scale."+pass.id());
            var viewport=scale==null||pass.family()==Family.FINAL?Viewport.FULL:Viewport.parse(scale);
            if(!(viewport.scale()>0)||!Float.isFinite(viewport.scale())) issues.add(new Issue("PASS_STATE",pass.id(),"A pass needs a size above zero: "+scale));
            passes.add(new PassPlan(pass.id(),pass.family(),outputs,reads,external,mips,explicit,implicit,additional,
                    viewport));
        }
        for(var entry:effectiveProperties.entrySet()) {
            String key=Objects.requireNonNull(entry.getKey());String value=Objects.requireNonNull(entry.getValue());
            if(key.length()>4096||value.length()>65536)throw new IllegalArgumentException("Property text exceeds bounds");
            if(key.startsWith("image.")||key.startsWith("bufferObject."))issues.add(new Issue("STORAGE_RESOURCE",key,"Active custom image/SSBO allocation and access cannot be dropped"));
            if(key.startsWith("size.buffer.")) {
                String targetName=key.substring("size.buffer.".length());
                OptionalInt index=colorIndex(targetName);
                if(index.isEmpty())issues.add(new Issue("SIZE_TARGET",key,"Only canonical colortex/legacy color targets are planned"));
            }
        }
        Map<Integer,Buffer> buffers=new TreeMap<>();
        for(int index:used) {
            Fields settings=fields.getOrDefault(index,new Fields()); Optional<GpuFormat> format=format(settings.format);
            if(format.isEmpty()) issues.add(new Issue("UNSUPPORTED_FORMAT","colortex"+index,"Exact native mapping for "+settings.format+" is not implemented; no format substitution permitted"));
            int bw=width,bh=height;
            String canonical="size.buffer.colortex"+index;
            String alias=index<ALIASES.size()?"size.buffer."+ALIASES.get(index):null;
            String size=alias!=null&&effectiveProperties.containsKey(alias)?effectiveProperties.get(alias):effectiveProperties.get(canonical);
            if(size!=null) {
                try {String[] axes=size.strip().split("\\s+");if(axes.length!=2)throw new IllegalArgumentException("Expected two size axes");bw=axis(axes[0],optionMacros,width);bh=axis(axes[1],optionMacros,height);}
                catch(IllegalArgumentException invalid){issues.add(new Issue("INVALID_SIZE","colortex"+index,invalid.getMessage()));bw=width;bh=height;}
            }
            Clear clear=settings.color==null ? defaultClear(index) : new Clear(ClearKind.CONSTANT,new ColorClear(settings.color.x(),settings.color.y(),settings.color.z(),settings.color.w()));
            if(!settings.clear)issues.add(new Issue("TEMPORAL_BOUNDARY","colortex"+index,"clear=false requires verified post-frame copy-back and canonical next-frame routing; the current lowering cannot invent it"));
            int levels=mipTargets.contains(index)?32-Integer.numberOfLeadingZeros(Math.max(bw,bh)):1;
            buffers.put(index,new Buffer(index,settings.format,format,bw,bh,levels,settings.clear,clear));
        }
        for(PassPlan pass:passes) {
            int pw=-1,ph=-1;
            for(int index:pass.outputs()) {
                Buffer buffer=buffers.get(index);
                if(pw!=-1&&(pw!=buffer.width()||ph!=buffer.height()))issues.add(new Issue("ATTACHMENT_EXTENTS",pass.id(),"Simultaneous output images have different dimensions"));
                pw=buffer.width();ph=buffer.height();
            }
        }
        return new Plan(width,height,finalFormat,buffers,passes,issues);
    }
    private static Map<Integer,Boolean> flips(Map<String,String> properties,String pass,List<Issue> issues) {
        Map<Integer,Boolean> result=new TreeMap<>(); String prefix="flip."+pass+".";
        for(var entry:new TreeMap<>(properties).entrySet()) if(entry.getKey().startsWith(prefix)) {
            String name=entry.getKey().substring(prefix.length());OptionalInt index=colorIndex(name);
            if(index.isEmpty()){issues.add(new Issue("FLIP_TARGET",pass,"Unknown color flip target: "+name));continue;}
            if(!entry.getValue().equals("true")&&!entry.getValue().equals("false")){issues.add(new Issue("FLIP_VALUE",pass,"Flip value must be an exact boolean: "+entry.getKey()));continue;}
            boolean value=Boolean.parseBoolean(entry.getValue());Boolean old=result.putIfAbsent(index.getAsInt(),value);
            if(old!=null&&old!=value)issues.add(new Issue("FLIP_ALIAS_CONFLICT",pass,"Aliases declare conflicting flips for "+index.getAsInt()));
        }
        return result;
    }
    private static int axis(String token,Map<String,String> options,int base) {
        // No arbitrary expression evaluation: macro values must already be selected saved option literals.
        String value=options.getOrDefault(token,token);
        if(value==null||value.length()>128)throw new IllegalArgumentException("Invalid size token");
        long size;
        if(INTEGER.matcher(value).matches()) {try{size=Integer.parseInt(value);}catch(NumberFormatException invalid){throw new IllegalArgumentException("Absolute size overflows int32");}}
        else if(DECIMAL.matcher(value).matches()) {
            float factor=Float.parseFloat(value),product=(float)base*factor;
            if(!Float.isFinite(factor)||!Float.isFinite(product)||product>32768)throw new IllegalArgumentException("Relative size is nonfinite or exceeds planning limit");
            size=(int)product; // Actual Iris uses float multiplication then truncation, not double or rounding.
        }else throw new IllegalArgumentException("Size requires an integer absolute or decimal relative literal; unresolved token: "+token);
        if(size<=0||size>32768)throw new IllegalArgumentException("Resolved size must be in [1,32768]");
        return (int)size;
    }
    private static Optional<GpuFormat> format(TextureFormat format) {
        return Optional.ofNullable(switch(format){case RGBA8,RGB8->GpuFormat.RGBA8_UNORM;case RGBA16,RGB16->GpuFormat.RGBA16_UNORM;case RGBA16F,RGB16F->GpuFormat.RGBA16_FLOAT;case RGBA32F,RGB32F->GpuFormat.RGBA32_FLOAT;case R11F_G11F_B10F->GpuFormat.RG11B10_FLOAT;case RGBA8_SNORM,RGB8_SNORM->GpuFormat.RGBA8_SNORM;case R8->GpuFormat.R8_UNORM;default->null;});
    }
    private static Clear defaultClear(int index) {
        return index==0?new Clear(ClearKind.FOG,null):new Clear(ClearKind.CONSTANT,index==1?new ColorClear(1,1,1,1):new ColorClear(0,0,0,0));
    }
    /** Every sampler name of a color target. */
    public static List<String> colorNames(int index) {
        return index < ALIASES.size() ? List.of("colortex" + index, ALIASES.get(index)) : List.of("colortex" + index);
    }
    public static OptionalInt colorIndex(String name) {
        Objects.requireNonNull(name);int alias=ALIASES.indexOf(name);if(alias>=0)return OptionalInt.of(alias);
        if(!name.startsWith("colortex"))return OptionalInt.empty();String suffix=name.substring(8);
        if(!suffix.matches("0|[1-9][0-9]*"))throw new IllegalArgumentException("Noncanonical color target: "+name);
        int index;try{index=Integer.parseInt(suffix);}catch(NumberFormatException invalid){throw new IllegalArgumentException("Color index overflow");}target(index);return OptionalInt.of(index);
    }
    private static void target(int index){if(index<0||index>31)throw new IllegalArgumentException("Color target outside [0,31]");}
    private static void identifier(String id){Objects.requireNonNull(id);if(!ID.matcher(id).matches())throw new IllegalArgumentException("Invalid pass/sampler identity: "+id);}
    private static <K,V> Map<K,V> immutable(Map<K,V> values){return Collections.unmodifiableMap(new LinkedHashMap<>(values));}
}
