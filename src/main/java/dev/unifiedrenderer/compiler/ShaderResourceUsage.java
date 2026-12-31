package dev.unifiedrenderer.compiler;

import dev.unifiedrenderer.shader.ShaderCompilationAudit;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.SpvcBufferRange;
import org.lwjgl.util.spvc.SpvcReflectedResource;
import static org.lwjgl.util.spvc.Spvc.*;

/** Statically accessed resources/members of one compiled entry point. Never infers game semantics. */
public final class ShaderResourceUsage {
    public record MemberRange(int index, long offset, long bytes) {
        public MemberRange { if(index<0 || offset<0 || bytes<=0) throw new IllegalArgumentException("Invalid active member range"); }
    }
    public record Resource(SpirvReflection.Resource declaration, List<MemberRange> members) {
        public Resource { Objects.requireNonNull(declaration); members=List.copyOf(members); }
    }
    public record Analysis(String spirvSha256, SpirvReflection.Module declared, List<Resource> active) {
        public Analysis { Objects.requireNonNull(spirvSha256); Objects.requireNonNull(declared); active=List.copyOf(active); }
    }
    private ShaderResourceUsage() { }

    /** Compiler-produced binaries only; framing, entry count and bounded full reflection are checked first. */
    public static Analysis inspect(byte[] spirv) {
        Objects.requireNonNull(spirv); byte[] stable=spirv.clone();
        var declared=SpirvReflection.inspect(stable);
        long context=0; ByteBuffer binary=null;
        try(MemoryStack stack=MemoryStack.stackPush()) {
            var out=stack.mallocPointer(1); var count=stack.mallocPointer(1);
            if(spvc_context_create(out)!=SPVC_SUCCESS) throw new IllegalStateException("Cannot create usage reflection context");
            context=out.get(0);
            binary=MemoryUtil.memAlloc(stable.length).order(ByteOrder.LITTLE_ENDIAN).put(stable).flip();
            check(context,spvc_context_parse_spirv(context,binary.asIntBuffer(),stable.length/4,out),"parse");
            check(context,spvc_context_create_compiler(context,SPVC_BACKEND_NONE,out.get(0),SPVC_CAPTURE_MODE_TAKE_OWNERSHIP,out),"compiler");
            long compiler=out.get(0);
            check(context,spvc_compiler_get_active_interface_variables(compiler,out),"active interface");
            long variables=out.get(0);
            check(context,spvc_compiler_create_shader_resources_for_active_variables(compiler,out,variables),"active resources");
            long resources=out.get(0);
            var declarations=new HashMap<Integer,SpirvReflection.Resource>();
            for(var d:declared.resources()) declarations.put(d.id(),d);
            var result=new ArrayList<Resource>();
            for(var kind:SpirvReflection.Kind.values()) {
                check(context,spvc_resources_get_resource_list_for_type(resources,nativeKind(kind),out,count),"resource list");
                int n=bounded(count.get(0)); var list=SpvcReflectedResource.create(out.get(0),n);
                for(int i=0;i<n;i++) {
                    int id=list.get(i).id(); var declaration=declarations.get(id);
                    if(declaration==null || declaration.kind()!=kind) throw new IllegalArgumentException("Active/declaration identity mismatch");
                    var ranges=new ArrayList<MemberRange>();
                    if(kind==SpirvReflection.Kind.UNIFORM_BUFFER || kind==SpirvReflection.Kind.PUSH_CONSTANT) {
                        check(context,spvc_compiler_get_active_buffer_ranges(compiler,id,out,count),"buffer member ranges");
                        int size=bounded(count.get(0)); var nativeRanges=SpvcBufferRange.create(out.get(0),size);
                        var indices=new HashSet<Integer>();
                        for(int r=0;r<size;r++) {
                            var range=nativeRanges.get(r); int index=range.index();
                            if(index<0 || index>=declaration.type().members().size() || !indices.add(index))
                                throw new IllegalArgumentException("Invalid/duplicate active member index");
                            var member=declaration.type().members().get(index);
                            long offset=range.offset(), length=range.range();
                            if(member.offset()==null || offset!=member.offset() || offset<0 || length<=0
                                    || declaration.declaredStructSize()==null || offset>declaration.declaredStructSize()
                                    || length>declaration.declaredStructSize()-offset)
                                throw new IllegalArgumentException("Active range outside declared block");
                            ranges.add(new MemberRange(index,offset,length));
                        }
                        if(ranges.isEmpty()) throw new IllegalArgumentException("Active block has no provable member ranges");
                        ranges.sort(Comparator.comparingInt(MemberRange::index));
                    }
                    result.add(new Resource(declaration,ranges));
                    if(result.size()>16384) throw new IllegalArgumentException("Active resource budget exceeded");
                }
            }
            result.sort(Comparator.comparing((Resource r)->r.declaration().kind().ordinal()).thenComparingInt(r->r.declaration().id()));
            return new Analysis(hash(stable),declared,result);
        } finally { if(context!=0) spvc_context_destroy(context); MemoryUtil.memFree(binary); }
    }

    /** Retains original byte offsets/extent. Inactive bytes are padding, never supplied as required values. */
    public static LegacyShaderTranslator.UniformBlock requiredUniforms(LegacyShaderTranslator.UniformBlock full, Analysis... stages) {
        return requiredUniforms(full, UniformLayout.EXACT, stages);
    }
    public static LegacyShaderTranslator.UniformBlock requiredUniforms(LegacyShaderTranslator.UniformBlock full,
                                                                        UniformLayout layout, Analysis... stages) {
        Objects.requireNonNull(full); if(stages.length==0) throw new IllegalArgumentException("No compiled stage evidence");
        var positions=new HashMap<String,Integer>();
        for(int index=0;index<full.members().size();index++)positions.put(full.members().get(index).name(),index);
        var required=new TreeSet<Integer>();
        for(var stage:stages) {
            Objects.requireNonNull(stage);
            ShaderCompilationAudit.verifyUniformLayout(full,stage.declared(),layout);
            for(var resource:stage.active()) {
                var d=resource.declaration();
                if(d.kind()!=SpirvReflection.Kind.UNIFORM_BUFFER) continue;
                if(!Objects.equals(d.descriptorSet(),full.descriptorSet()) || !Objects.equals(d.binding(),full.binding())
                        || !d.name().equals(full.name())) throw new IllegalArgumentException("Unexpected active uniform block");
                for(var range:resource.members()) {
                    if(range.index()>=d.type().members().size())throw new IllegalArgumentException("Active member index exceeds reflection");
                    Integer index=positions.get(d.type().members().get(range.index()).name());
                    if(index==null || (layout==UniformLayout.EXACT && index!=range.index())
                            || range.offset()!=full.members().get(index).offset())
                        throw new IllegalArgumentException("Active member differs from original uniform contract");
                    required.add(index);
                }
            }
        }
        var members=required.stream().map(full.members()::get).toList();
        return new LegacyShaderTranslator.UniformBlock(full.name(),full.descriptorSet(),full.binding(),members.isEmpty()?0:full.byteSize(),members);
    }
    private static int nativeKind(SpirvReflection.Kind kind) {
        return switch(kind) {
            case UNIFORM_BUFFER -> SPVC_RESOURCE_TYPE_UNIFORM_BUFFER;
            case STORAGE_BUFFER -> SPVC_RESOURCE_TYPE_STORAGE_BUFFER;
            case INPUT -> SPVC_RESOURCE_TYPE_STAGE_INPUT;
            case OUTPUT -> SPVC_RESOURCE_TYPE_STAGE_OUTPUT;
            case SUBPASS_INPUT -> SPVC_RESOURCE_TYPE_SUBPASS_INPUT;
            case STORAGE_IMAGE -> SPVC_RESOURCE_TYPE_STORAGE_IMAGE;
            case SAMPLED_IMAGE -> SPVC_RESOURCE_TYPE_SAMPLED_IMAGE;
            case ATOMIC_COUNTER -> SPVC_RESOURCE_TYPE_ATOMIC_COUNTER;
            case PUSH_CONSTANT -> SPVC_RESOURCE_TYPE_PUSH_CONSTANT;
            case SEPARATE_IMAGE -> SPVC_RESOURCE_TYPE_SEPARATE_IMAGE;
            case SEPARATE_SAMPLER -> SPVC_RESOURCE_TYPE_SEPARATE_SAMPLERS;
            case ACCELERATION_STRUCTURE -> SPVC_RESOURCE_TYPE_ACCELERATION_STRUCTURE;
        };
    }
    private static int bounded(long value) { if(value<0 || value>16384) throw new IllegalArgumentException("Usage reflection item budget"); return (int)value; }
    private static void check(long context,int status,String step) { if(status!=SPVC_SUCCESS) throw new IllegalArgumentException("Usage reflection "+step+": "+spvc_context_get_last_error_string(context)); }
    private static String hash(byte[] value) { try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));} catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);} }
}
