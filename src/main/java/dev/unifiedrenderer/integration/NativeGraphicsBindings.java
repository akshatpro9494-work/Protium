package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;

import dev.unifiedrenderer.compiler.ComputeShaderTranslator;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator.Stage;
import dev.unifiedrenderer.compiler.ShaderResourceUsage;
import dev.unifiedrenderer.compiler.SpirvReflection;
import java.util.*;
import java.util.regex.Pattern;
import static org.lwjgl.util.spvc.Spvc.*;
import static org.lwjgl.vulkan.EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT;
import static org.lwjgl.vulkan.VK10.*;

/** Checked native descriptor ABI, not an executor or a source of game resource values/handles. */
public final class NativeGraphicsBindings {
    public enum Kind {
        UNIFORM_BUFFER(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER), COMBINED_IMAGE_SAMPLER(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
        STORAGE_BUFFER(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER), STORAGE_IMAGE(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
        private final int vk; Kind(int vk){this.vk=vk;} public int vkDescriptorType(){return vk;}
    }
    public enum Dimension { D2,D3 }
    public enum Scalar { FLOAT,SINT,UINT }
    /** Caller-owned native view metadata. Layout, format support and lifetime remain native-owner responsibilities. */
    public record ImageMetadata(Dimension dimension,Scalar scalar,String format,boolean depthAspect,boolean comparisonSampler,
                                int width,int height,int depth,int layers,int samples) {
        public ImageMetadata {
            Objects.requireNonNull(dimension);Objects.requireNonNull(scalar);Objects.requireNonNull(format);
            if(width<1||height<1||depth<1||layers!=1||samples!=1||(dimension==Dimension.D2&&depth!=1))fail("Only positive single-layer/single-sample 2D/3D views are supported");
            if(dimension==Dimension.D3&&(depthAspect||comparisonSampler))fail("Depth comparison 3D views are unsupported");
            if(formatScalar(format)!=scalar)fail("View format and numeric scalar class differ");
            boolean depthFormat=DEPTH_FORMATS.contains(format);
            if(depthAspect!=depthFormat)fail("View aspect and sized depth/color format differ");
        }
    }
    public record BufferView(long allocationBytes,long offset,long range,long offsetAlignment) {
        public BufferView {
            if(allocationBytes<=0||offset<0||range<=0||offset>allocationBytes||range>allocationBytes-offset
                    ||offsetAlignment<=0||(offsetAlignment&(offsetAlignment-1))!=0||offset%offsetAlignment!=0)fail("Invalid native buffer capacity/range/actual alignment");
        }
    }
    /** Each Vulkan uint32 limit is represented as a nonnegative long, including native int -1. */
    public record Limits(long perStageUniformBuffers,long perStageSamplers,long perStageSampledImages,
                         long perStageStorageBuffers,long perStageStorageImages,long perStageResources,
                         long setUniformBuffers,long setSamplers,long setSampledImages,long setStorageBuffers,long setStorageImages,
                         long fragmentCombinedOutputs,long maxUniformBufferRange,long maxStorageBufferRange) {
        public Limits {
            for(long n:new long[]{perStageUniformBuffers,perStageSamplers,perStageSampledImages,perStageStorageBuffers,perStageStorageImages,perStageResources,
                    setUniformBuffers,setSamplers,setSampledImages,setStorageBuffers,setStorageImages,fragmentCombinedOutputs,maxUniformBufferRange,maxStorageBufferRange})
                if(n<0||n>0xffff_ffffL)fail("Device limit is not an unsigned 32-bit value");
        }
        public static Limits fromUnsigned(int ubo,int samplers,int sampled,int storageBuffers,int storageImages,int resources,
                                          int setUbo,int setSamplers,int setSampled,int setStorageBuffers,int setStorageImages,
                                          int fragmentOutputs,int maxUboRange,int maxSsboRange) {
            return new Limits(u(ubo),u(samplers),u(sampled),u(storageBuffers),u(storageImages),u(resources),u(setUbo),u(setSamplers),u(setSampled),u(setStorageBuffers),u(setStorageImages),u(fragmentOutputs),u(maxUboRange),u(maxSsboRange));
        }
        static Limits fromDevice(org.lwjgl.vulkan.VkPhysicalDeviceLimits l) {
            return fromUnsigned(l.maxPerStageDescriptorUniformBuffers(), l.maxPerStageDescriptorSamplers(),
                    l.maxPerStageDescriptorSampledImages(), l.maxPerStageDescriptorStorageBuffers(), l.maxPerStageDescriptorStorageImages(),
                    l.maxPerStageResources(), l.maxDescriptorSetUniformBuffers(), l.maxDescriptorSetSamplers(), l.maxDescriptorSetSampledImages(),
                    l.maxDescriptorSetStorageBuffers(), l.maxDescriptorSetStorageImages(), l.maxFragmentCombinedOutputResources(),
                    l.maxUniformBufferRange(), l.maxStorageBufferRange());
        }
        private static long u(int n){return Integer.toUnsignedLong(n);}
    }
    public record Descriptor(String name,int binding,Kind kind,Set<Stage> stages,Set<Stage> writableStages,
                             String glslType,String imageFormat,SpirvReflection.Type reflectedBufferType,long minimumBufferBytes) {
        public Descriptor {
            name=identity(name);Objects.requireNonNull(kind);stages=graphicsStages(stages);writableStages=Set.copyOf(writableStages);
            if(binding<0||binding>65535||stages.isEmpty()||!stages.containsAll(writableStages))fail("Invalid native graphics descriptor binding/stages");
            if(kind==Kind.UNIFORM_BUFFER||kind==Kind.STORAGE_BUFFER){if(reflectedBufferType==null||minimumBufferBytes<1||imageFormat!=null)fail("Buffer descriptor lacks exact reflected ABI");}
            else if(reflectedBufferType!=null||minimumBufferBytes!=0||glslType==null)fail("Opaque descriptor cannot carry a buffer range");
            if((kind==Kind.UNIFORM_BUFFER||kind==Kind.COMBINED_IMAGE_SAMPLER)&&!writableStages.isEmpty())fail("Read-only descriptor has writable stages");
        }
        public int stageFlags(){return (stages.contains(Stage.VERTEX)?VK_SHADER_STAGE_VERTEX_BIT:0)|(stages.contains(Stage.FRAGMENT)?VK_SHADER_STAGE_FRAGMENT_BIT:0);}
    }
    public static final class Plan {
        private final List<Descriptor> descriptors;
        private final LegacyShaderTranslator.UniformBlock requiredUniforms;
        private final String vertexSha256,fragmentSha256;
        private final Limits limits;
        private final boolean meshShader;
        private Plan(List<Descriptor> descriptors,LegacyShaderTranslator.UniformBlock requiredUniforms,String vertexSha256,String fragmentSha256,Limits limits,boolean meshShader){
            this.meshShader=meshShader;this.descriptors=List.copyOf(descriptors);this.requiredUniforms=requiredUniforms;this.vertexSha256=vertexSha256;this.fragmentSha256=fragmentSha256;this.limits=limits;
        }
        public List<Descriptor> descriptors(){return descriptors;}
        public LegacyShaderTranslator.UniformBlock requiredUniforms(){return requiredUniforms;}
        public String vertexSha256(){return vertexSha256;}
        public String fragmentSha256(){return fragmentSha256;}
        public Limits limits(){return limits;}
        /** The same for a pipeline with a mesh shader in place of the vertex shader. Others keep their layouts, and with them what the driver has cached. */
        public Plan withMeshShader(){return new Plan(descriptors,requiredUniforms,vertexSha256,fragmentSha256,limits,true);}
        public int stageFlags(Descriptor descriptor){return descriptor.stageFlags()|(meshShader&&descriptor.stages().contains(Stage.VERTEX)?VK_SHADER_STAGE_MESH_BIT_EXT:0);}
        public Descriptor descriptor(String name){return descriptors.stream().filter(d->d.name().equals(name)).findFirst().orElseThrow(()->new IllegalArgumentException("No active native descriptor: "+name));}
    }
    private record ImageSignature(Dimension dimension,Scalar scalar,boolean shadow){}
    private record Expected(String name,int binding,Kind kind,Set<Stage> declaredStages,Set<Stage> writableStages,String glslType,String imageFormat,ComputeShaderTranslator.Resource storage){}
    private static final Pattern IMAGE_TYPE=Pattern.compile("([iu]?)(sampler|image)(2D|3D)(Shadow)?");
    private static final Set<String> FORMATS=Set.of("rgba32f","rgba16f","r32f","rgba8","rgba8_snorm","rg32f","rg16f","r11f_g11f_b10f","r16f","rgba16","rgb10_a2","rg16","rg8","r16","r8","rgba16_snorm","rg16_snorm","rg8_snorm","r16_snorm","r8_snorm","rgba32i","rgba16i","rgba8i","r32i","rg32i","rg16i","rg8i","r16i","r8i","rgba32ui","rgba16ui","rgba8ui","r32ui","rgb10_a2ui","rg32ui","rg16ui","rg8ui","r16ui","r8ui","srgb8_alpha8");
    private static final Set<String> DEPTH_FORMATS=Set.of("d16_unorm","d32_sfloat","d24_unorm_s8_uint","d32_sfloat_s8_uint");
    private NativeGraphicsBindings(){}

    /** Input analyses must be detached evidence from the actual compiler-produced VS/FS binaries. */
    public static Plan compile(LegacyShaderTranslator.Contract contract,ShaderResourceUsage.Analysis vertex,ShaderResourceUsage.Analysis fragment,Limits limits){
        return compile(contract,vertex,fragment,limits,UniformLayout.EXACT);
    }
    public static Plan compile(LegacyShaderTranslator.Contract contract,ShaderResourceUsage.Analysis vertex,
                               ShaderResourceUsage.Analysis fragment,Limits limits,UniformLayout uniformLayout){
        Objects.requireNonNull(contract);Objects.requireNonNull(vertex);Objects.requireNonNull(fragment);Objects.requireNonNull(limits);
        var expected=expected(contract);var active=new TreeMap<Integer,Descriptor>();
        var reflectedTypes=new HashMap<String,SpirvReflection.Type>();
        var reflectedSizes=new HashMap<String,Long>();
        readStage(contract,vertex,Stage.VERTEX,expected,active,reflectedTypes,reflectedSizes,uniformLayout);
        readStage(contract,fragment,Stage.FRAGMENT,expected,active,reflectedTypes,reflectedSizes,uniformLayout);
        var required=ShaderResourceUsage.requiredUniforms(contract.uniformBlock(),uniformLayout,vertex,fragment);
        var result=new ArrayList<>(active.values());
        for(var d:result){
            if(d.kind()==Kind.UNIFORM_BUFFER&&d.minimumBufferBytes()>limits.maxUniformBufferRange())fail("Full uniform block exceeds actual uint32 descriptor range");
            if(d.kind()==Kind.STORAGE_BUFFER&&d.minimumBufferBytes()>limits.maxStorageBufferRange())fail("Reflected storage prefix exceeds actual uint32 descriptor range");
        }
        validateCounts(result,limits);
        return new Plan(result,required,vertex.spirvSha256(),fragment.spirvSha256(),limits,false);
    }
    private static Map<String,Expected> expected(LegacyShaderTranslator.Contract contract){
        if(contract.samplers().size()+contract.storageResources().size()>4096)fail("Native descriptor source budget exceeded");
        var result=new TreeMap<String,Expected>();var bindings=new HashMap<Integer,String>();
        var full=contract.uniformBlock();checkSetBinding(full.descriptorSet(),full.binding());
        if(!full.members().isEmpty())putExpected(result,bindings,new Expected(identity(full.name()),full.binding(),Kind.UNIFORM_BUFFER,Set.of(Stage.VERTEX,Stage.FRAGMENT),Set.of(),null,null,null));
        for(var sampler:contract.samplers()){
            checkSetBinding(sampler.descriptorSet(),sampler.binding());
            if(sampler.type().arrayLength()!=0||!sampler.type().opaque())fail("Combined sampler descriptor arrays/nonopaque source types are unsupported");
            signature(sampler.type().glslType(),true);
            putExpected(result,bindings,new Expected(identity(sampler.name()),sampler.binding(),Kind.COMBINED_IMAGE_SAMPLER,graphicsStages(sampler.declaredStages()),Set.of(),sampler.type().glslType(),null,null));
        }
        var stageNames=new HashSet<String>();
        for(var item:contract.storageResources()){
            Stage stage=item.stage();graphicsStages(Set.of(stage));var r=item.resource();checkSetBinding(r.descriptorSet(),r.binding());
            if(!stageNames.add(stage+":"+r.name()))fail("Duplicate stage storage declaration");
            Kind kind=switch(r.kind()){case STORAGE_BUFFER->Kind.STORAGE_BUFFER;case STORAGE_IMAGE->Kind.STORAGE_IMAGE;default->throw new IllegalArgumentException("Storage source cannot be a combined sampler");};
            if(kind==Kind.STORAGE_BUFFER){if(!r.std430()||!r.type().equals("buffer")||r.blockBodySha256()==null||!r.blockBodySha256().matches("[0-9a-f]{64}"))fail("Storage buffer requires retained std430 source/body proof");}
            else {var image=signature(r.type(),false);if(r.std430()||r.imageFormat()==null||!FORMATS.contains(r.imageFormat())||r.imageFormat().equals("srgb8_alpha8")||image.scalar()!=formatScalar(r.imageFormat()))fail("Storage image source format/scalar mismatch");}
            if(r.access()==null)fail("Storage resource lacks explicit source access semantics");
            var prior=result.get(r.name());
            var stages=EnumSet.of(stage);var writable=EnumSet.noneOf(Stage.class);if(r.access()!=ComputeShaderTranslator.Access.READ_ONLY)writable.add(stage);
            if(prior!=null){
                if(prior.kind()!=kind||prior.binding()!=r.binding()||!Objects.equals(prior.glslType(),r.type())||!Objects.equals(prior.imageFormat(),r.imageFormat())
                        ||prior.storage()==null||!Objects.equals(prior.storage().logicalBinding(),r.logicalBinding())||!Objects.equals(prior.storage().instanceName(),r.instanceName()))fail("Cross-stage source storage ABI conflict: "+r.name());
                stages.addAll(prior.declaredStages());writable.addAll(prior.writableStages());result.remove(r.name());bindings.remove(prior.binding());
            }
            putExpected(result,bindings,new Expected(identity(r.name()),r.binding(),kind,Set.copyOf(stages),Set.copyOf(writable),r.type(),r.imageFormat(),r));
        }
        return Collections.unmodifiableMap(result);
    }
    private static void putExpected(Map<String,Expected> result,Map<Integer,String> bindings,Expected e){
        if(e.declaredStages().isEmpty())fail("Descriptor has no declaring graphics stage");
        if(result.putIfAbsent(e.name(),e)!=null)fail("Source descriptor name collision: "+e.name());
        if(bindings.putIfAbsent(e.binding(),e.name())!=null)fail("Source descriptor binding collision: "+e.binding());
    }
    private static void readStage(LegacyShaderTranslator.Contract contract,ShaderResourceUsage.Analysis analysis,Stage stage,Map<String,Expected> expected,
                                  Map<Integer,Descriptor> active,Map<String,SpirvReflection.Type> bufferTypes,Map<String,Long> bufferSizes,
                                  UniformLayout uniformLayout){
        if(!analysis.spirvSha256().matches("[0-9a-f]{64}")||analysis.declared().resources().size()>16384||analysis.active().size()>16384)fail("Invalid/budget-exceeding detached shader evidence");
        var entry=analysis.declared().entryPoints();
        if(entry.size()!=1||!entry.getFirst().name().equals("main")||entry.getFirst().executionModel()!=(stage==Stage.VERTEX?0:4))fail("Compiled shader stage/entry point mismatch");
        var ids=new HashMap<Integer,SpirvReflection.Resource>();
        for(var d:analysis.declared().resources()){
            if(ids.putIfAbsent(d.id(),d)!=null)fail("Duplicate reflected resource ID");
            if(d.kind()==SpirvReflection.Kind.INPUT||d.kind()==SpirvReflection.Kind.OUTPUT)continue;
            Kind kind=kind(d.kind());var e=expected.get(d.name());
            if(e==null||e.kind()!=kind||!e.declaredStages().contains(stage)||!Objects.equals(d.descriptorSet(),0)||!Objects.equals(d.binding(),e.binding()))fail("Reflected descriptor differs from source/stage contract: "+d.name());
            if(!d.type().arrayDimensions().isEmpty())fail("Descriptor arrays are not implemented");
            if(kind==Kind.UNIFORM_BUFFER||kind==Kind.STORAGE_BUFFER){
                if(d.type().baseType()!=SPVC_BASETYPE_STRUCT||d.declaredStructSize()==null||d.declaredStructSize()<0)fail("Buffer reflection lacks a bounded struct ABI");
                if(kind==Kind.STORAGE_BUFFER)validateStorageLayout(d);
                // Each optimized UBO stage is checked against the same original byte layout below.
                if(kind==Kind.STORAGE_BUFFER||uniformLayout==UniformLayout.EXACT){
                    var previous=bufferTypes.putIfAbsent(d.name(),d.type());var size=bufferSizes.putIfAbsent(d.name(),d.declaredStructSize());
                    if(previous!=null&&(!previous.equals(d.type())||!Objects.equals(size,d.declaredStructSize())))fail("Reflected cross-stage buffer ABI mismatch: "+d.name());
                }
            }else if(d.type().baseType()!=(kind==Kind.COMBINED_IMAGE_SAMPLER?SPVC_BASETYPE_SAMPLED_IMAGE:SPVC_BASETYPE_IMAGE))fail("Reflected opaque descriptor type mismatch");
        }
        dev.unifiedrenderer.shader.ShaderCompilationAudit.verifyUniformLayout(contract.uniformBlock(),analysis.declared(),uniformLayout);
        var seen=new HashSet<Integer>();
        for(var usage:analysis.active()){
            var d=usage.declaration();if(!seen.add(d.id())||!d.equals(ids.get(d.id())))fail("Active resource has no unique matching declaration");
            if(d.kind()==SpirvReflection.Kind.INPUT||d.kind()==SpirvReflection.Kind.OUTPUT)continue;
            validateActiveRanges(usage);
            var e=expected.get(d.name());
            if(e==null)fail("Active resource lacks source ABI");
            long minimum=e.kind()==Kind.UNIFORM_BUFFER?contract.uniformBlock().byteSize():e.kind()==Kind.STORAGE_BUFFER?Math.max(1,d.declaredStructSize()):0;
            var writable=EnumSet.noneOf(Stage.class);if(e.writableStages().contains(stage))writable.add(stage);
            var next=new Descriptor(e.name(),e.binding(),e.kind(),Set.of(stage),writable,e.glslType(),e.imageFormat(),minimum>0?d.type():null,minimum);
            var previous=active.get(e.binding());
            if(previous!=null){
                if(!previous.name().equals(next.name())||previous.kind()!=next.kind()
                        ||previous.minimumBufferBytes()!=next.minimumBufferBytes())fail("Active descriptor binding aliases incompatible resources");
                var reflectedType=next.reflectedBufferType();
                if(next.kind()==Kind.UNIFORM_BUFFER&&uniformLayout==UniformLayout.OPTIMIZED_SUBSET)
                    reflectedType=combineUniformMembers(previous.reflectedBufferType(),reflectedType);
                else if(!Objects.equals(previous.reflectedBufferType(),reflectedType))fail("Active descriptor binding aliases incompatible resources");
                var stages=EnumSet.copyOf(previous.stages());stages.add(stage);writable.addAll(previous.writableStages());
                next=new Descriptor(next.name(),next.binding(),next.kind(),stages,writable,next.glslType(),next.imageFormat(),reflectedType,next.minimumBufferBytes());
            }
            active.put(e.binding(),next);
        }
    }
    private static SpirvReflection.Type combineUniformMembers(SpirvReflection.Type first,SpirvReflection.Type second){
        var members=new TreeMap<Integer,SpirvReflection.Member>();
        for(var type:List.of(first,second))for(var member:type.members()){
            var previous=members.putIfAbsent(member.offset(),member);
            if(previous!=null&&!previous.equals(member))fail("Optimized stages disagree on a uniform member at offset "+member.offset());
        }
        return new SpirvReflection.Type(first.baseType(),first.bitWidth(),first.vectorSize(),first.columns(),first.arrayDimensions(),List.copyOf(members.values()));
    }
    private static void validateActiveRanges(ShaderResourceUsage.Resource usage){
        var d=usage.declaration();
        if(d.kind()!=SpirvReflection.Kind.UNIFORM_BUFFER){if(!usage.members().isEmpty())fail("Non-uniform descriptor carries unsupported active member ranges");return;}
        if(usage.members().isEmpty())fail("Active uniform block has no proved member ranges");
        var indices=new HashSet<Integer>();
        for(var range:usage.members()){
            if(!indices.add(range.index())||range.index()>=d.type().members().size())fail("Invalid/duplicate active uniform member index");
            var member=d.type().members().get(range.index());long extent=d.declaredStructSize();
            if(member.offset()==null||range.offset()!=member.offset()||range.offset()>extent||range.bytes()>extent-range.offset())fail("Active uniform range exceeds the compiled block");
        }
    }
    private record BufferLayout(long alignment,long bytes,boolean runtime){}
    /** Bounded std430 32-bit numeric ABI only. Runtime arrays are supported solely as a root-block tail. */
    private static void validateStorageLayout(SpirvReflection.Resource resource){
        int[] budget={16384};var layout=storageStruct(resource.type(),true,0,budget);
        if(layout.bytes()>resource.declaredStructSize())fail("Storage reflected extent omits a numeric member/prefix");
    }
    private static BufferLayout storageStruct(SpirvReflection.Type type,boolean root,int depth,int[] budget){
        if(depth>=32||--budget[0]<0||type.baseType()!=SPVC_BASETYPE_STRUCT||type.members().isEmpty())fail("Unsupported/budget-exceeding storage struct layout");
        long end=0,alignment=1;boolean runtime=false;
        for(int i=0;i<type.members().size();i++){
            var member=type.members().get(i);var value=storageValue(member,root&&i==type.members().size()-1,depth+1,budget);
            if(member.offset()==null||member.offset()<0||member.offset()<end||member.offset()%value.alignment()!=0)fail("Storage member has missing/overlapping/misaligned offset");
            end=add(member.offset(),value.bytes());alignment=Math.max(alignment,value.alignment());runtime|=value.runtime();
        }
        return new BufferLayout(alignment,root?end:round(end,alignment),runtime);
    }
    private static BufferLayout storageValue(SpirvReflection.Member member,boolean runtimeAllowed,int depth,int[] budget){
        if(depth>=32||--budget[0]<0||member.rowMajor())fail("Unsupported/budget-exceeding row-major storage layout");
        var type=member.type();BufferLayout value;
        if(type.baseType()==SPVC_BASETYPE_STRUCT){
            if(member.matrixStride()!=null)fail("Struct has matrix stride decoration");
            value=storageStruct(type,false,depth,budget);
        }else{
            if(type.bitWidth()!=32||(type.baseType()!=SPVC_BASETYPE_FP32&&type.baseType()!=SPVC_BASETYPE_INT32&&type.baseType()!=SPVC_BASETYPE_UINT32)
                    ||!type.members().isEmpty()||type.vectorSize()<1||type.vectorSize()>4||type.columns()<1||type.columns()>4)fail("Storage supports only reflected 32-bit numeric scalar/vector/matrix members");
            long alignment=type.vectorSize()==3?16:type.vectorSize()*4L;long bytes=type.vectorSize()*4L;
            if(type.columns()>1){
                if(type.baseType()!=SPVC_BASETYPE_FP32||type.vectorSize()<2||member.matrixStride()==null||member.matrixStride()<bytes||member.matrixStride()%alignment!=0)fail("Unproved storage column-major matrix stride");
                bytes=multiply(member.matrixStride(),type.columns());
            }else if(member.matrixStride()!=null)fail("Non-matrix has matrix stride decoration");
            value=new BufferLayout(alignment,bytes,false);
        }
        if(type.arrayDimensions().isEmpty()){if(member.arrayStride()!=null)fail("Non-array has array stride decoration");return value;}
        if(type.arrayDimensions().size()!=1||value.runtime())fail("Multidimensional/nested-runtime storage arrays are unsupported");
        var array=type.arrayDimensions().getFirst();
        if(!array.literal()||array.value()<0||array.value()>0xffff_ffffL||member.arrayStride()==null||member.arrayStride()<value.bytes()||member.arrayStride()%value.alignment()!=0)fail("Unresolved/invalid storage array size or stride");
        if(array.value()==0&&!runtimeAllowed)fail("Runtime storage array must be the root block's last member");
        return new BufferLayout(value.alignment(),multiply(member.arrayStride(),array.value()),array.value()==0);
    }
    private static long add(long a,long b){try{return Math.addExact(a,b);}catch(ArithmeticException invalid){throw new IllegalArgumentException("Storage layout overflow",invalid);}}
    private static long multiply(long a,long b){try{return Math.multiplyExact(a,b);}catch(ArithmeticException invalid){throw new IllegalArgumentException("Storage layout overflow",invalid);}}
    private static long round(long size,long alignment){return multiply(add(size,alignment-1)/alignment,alignment);}
    private static Kind kind(SpirvReflection.Kind kind){return switch(kind){
        case UNIFORM_BUFFER->Kind.UNIFORM_BUFFER;case SAMPLED_IMAGE->Kind.COMBINED_IMAGE_SAMPLER;case STORAGE_BUFFER->Kind.STORAGE_BUFFER;case STORAGE_IMAGE->Kind.STORAGE_IMAGE;
        default->throw new IllegalArgumentException("Unimplemented native graphics descriptor kind: "+kind);
    };}
    private static void validateCounts(List<Descriptor> descriptors,Limits limits){
        if(descriptors.size()>4096)fail("Active native descriptor budget exceeded");
        checkCounts(descriptors,limits.setUniformBuffers(),limits.setSamplers(),limits.setSampledImages(),limits.setStorageBuffers(),limits.setStorageImages(),0xffff_ffffL,"set");
        for(Stage stage:List.of(Stage.VERTEX,Stage.FRAGMENT))checkCounts(descriptors.stream().filter(d->d.stages().contains(stage)).toList(),limits.perStageUniformBuffers(),limits.perStageSamplers(),limits.perStageSampledImages(),limits.perStageStorageBuffers(),limits.perStageStorageImages(),limits.perStageResources(),stage.name());
        long fragmentStorage=descriptors.stream().filter(d->d.stages().contains(Stage.FRAGMENT)&&(d.kind()==Kind.STORAGE_BUFFER||d.kind()==Kind.STORAGE_IMAGE)).count();
        if(fragmentStorage>limits.fragmentCombinedOutputs())fail("Fragment storage resources exceed actual combined output limit");
    }
    private static void checkCounts(List<Descriptor> values,long uniform,long samplers,long sampled,long buffers,long images,long total,String where){
        if(values.size()>total||count(values,Kind.UNIFORM_BUFFER)>uniform||count(values,Kind.COMBINED_IMAGE_SAMPLER)>samplers||count(values,Kind.COMBINED_IMAGE_SAMPLER)>sampled
                ||count(values,Kind.STORAGE_BUFFER)>buffers||count(values,Kind.STORAGE_IMAGE)>images)fail("Native descriptor counts exceed actual unsigned device limits at "+where);
    }
    private static long count(List<Descriptor> list,Kind kind){return list.stream().filter(d->d.kind()==kind).count();}
    public static void validateColorAttachmentCount(Plan plan,int actualColorAttachments){
        Objects.requireNonNull(plan);if(actualColorAttachments<0||actualColorAttachments>32)fail("Invalid actual color attachment count");
        long storage=plan.descriptors().stream().filter(d->d.stages().contains(Stage.FRAGMENT)&&(d.kind()==Kind.STORAGE_BUFFER||d.kind()==Kind.STORAGE_IMAGE)).count();
        if(storage+actualColorAttachments>plan.limits().fragmentCombinedOutputs())fail("Actual color attachments plus fragment storage exceed device combined output limit");
    }
    public static void validateBuffer(Descriptor descriptor,BufferView view,Limits limits){
        Objects.requireNonNull(descriptor);Objects.requireNonNull(view);Objects.requireNonNull(limits);
        if(descriptor.kind()!=Kind.UNIFORM_BUFFER&&descriptor.kind()!=Kind.STORAGE_BUFFER)fail("An image descriptor cannot bind a buffer");
        long maximum=descriptor.kind()==Kind.UNIFORM_BUFFER?limits.maxUniformBufferRange():limits.maxStorageBufferRange();
        if(view.range()<descriptor.minimumBufferBytes()||view.range()>maximum)fail("Native buffer range omits the full required ABI or exceeds the device range");
    }
    /** Type/format proof against explicitly supplied native-owner metadata, not missing SPIR-V image metadata or hardware support. */
    public static void validateImage(Descriptor descriptor,ImageMetadata view){
        Objects.requireNonNull(descriptor);Objects.requireNonNull(view);
        if(descriptor.kind()!=Kind.COMBINED_IMAGE_SAMPLER&&descriptor.kind()!=Kind.STORAGE_IMAGE)fail("A buffer descriptor cannot bind an image");
        boolean sampler=descriptor.kind()==Kind.COMBINED_IMAGE_SAMPLER;var signature=signature(descriptor.glslType(),sampler);
        if(view.dimension()!=signature.dimension()||view.scalar()!=signature.scalar())fail("Native view dimension/scalar class differs from exact source type");
        if(sampler){if(view.comparisonSampler()!=signature.shadow()||(signature.shadow()&&!view.depthAspect()))fail("Native comparison sampler/depth aspect differs from shadow source type");}
        else if(view.depthAspect()||view.comparisonSampler()||!Objects.equals(view.format(),descriptor.imageFormat()))fail("Native storage view differs from exact formatted color image ABI");
    }
    private static ImageSignature signature(String type,boolean sampler){
        if(type==null)throw new IllegalArgumentException("Missing exact image source type");var matcher=IMAGE_TYPE.matcher(type);
        if(!matcher.matches()||sampler!=matcher.group(2).equals("sampler"))fail("Unimplemented native image shape/type: "+type);
        boolean shadow=matcher.group(4)!=null;Scalar scalar=matcher.group(1).equals("i")?Scalar.SINT:matcher.group(1).equals("u")?Scalar.UINT:Scalar.FLOAT;
        Dimension dimension=matcher.group(3).equals("2D")?Dimension.D2:Dimension.D3;
        if(shadow&&(!sampler||scalar!=Scalar.FLOAT||dimension!=Dimension.D2))fail("Unsupported shadow image signature");
        return new ImageSignature(dimension,scalar,shadow);
    }
    private static Scalar formatScalar(String format){
        if(DEPTH_FORMATS.contains(format))return Scalar.FLOAT;
        if(!FORMATS.contains(format))throw new IllegalArgumentException("Unknown sized image format metadata: "+format);
        return format.endsWith("ui")?Scalar.UINT:format.endsWith("i")?Scalar.SINT:Scalar.FLOAT;
    }
    private static void checkSetBinding(int set,int binding){if(set!=0||binding<0||binding>65535)fail("Native graphics bindings require explicit set0 and bounded binding numbers");}
    private static String identity(String value){if(value==null||value.isBlank()||value.length()>4096||value.indexOf('\0')>=0)fail("Invalid native descriptor identity");return value;}
    private static Set<Stage> graphicsStages(Set<Stage> stages){Objects.requireNonNull(stages);if(stages.stream().anyMatch(s->s!=Stage.VERTEX&&s!=Stage.FRAGMENT))fail("Native descriptor has a non-graphics stage");return Set.copyOf(stages);}
    private static void fail(String message){throw new IllegalArgumentException(message);}
}
