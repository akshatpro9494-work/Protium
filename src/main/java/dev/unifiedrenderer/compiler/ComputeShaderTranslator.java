package dev.unifiedrenderer.compiler;

import dev.unifiedrenderer.compiler.LegacyShaderTranslator.*;
import dev.unifiedrenderer.shader.ShaderDirectives;
import dev.unifiedrenderer.shader.ShaderPrograms;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/** Original structural compute ABI adapter. Body, algorithms, shared storage and workgroup declarations remain intact. */
public final class ComputeShaderTranslator {
    public enum Kind { SAMPLER, STORAGE_IMAGE, STORAGE_BUFFER }
    public enum Access { READ_ONLY, WRITE_ONLY, READ_WRITE }
    public record Limits(int maxCharacters,int maxTokens,int maxResources,int maxUniformBytes,int maxArrayLength) {
        public Limits { if(maxCharacters<1||maxTokens<1||maxResources<1||maxUniformBytes<16||maxArrayLength<1)throw new IllegalArgumentException("Invalid compute translation limits"); }
        public static Limits defaults(){return new Limits(16<<20,1_000_000,2048,64<<10,4096);}
    }
    public record Options(int descriptorSet,int uniformBinding,int firstResourceBinding,Map<String,String> exactImageFormats) {
        public Options { if(descriptorSet<0||descriptorSet>31||uniformBinding<0||uniformBinding>65535||firstResourceBinding<0||firstResourceBinding>65535)throw new IllegalArgumentException("Invalid descriptor allocation range");exactImageFormats=Map.copyOf(exactImageFormats); }
    }
    public record Resource(Kind kind,String name,String type,String instanceName,Integer logicalBinding,
                           int descriptorSet,int binding,String imageFormat,Access access,List<String> memoryQualifiers,
                           boolean std430,String blockBodySha256) {
        public Resource { memoryQualifiers=List.copyOf(memoryQualifiers); }
    }
    public record Contract(String program,UniformBlock uniformBlock,List<Resource> resources,
                           ShaderDirectives.ComputeSettings dispatch,List<String> requiredHostUniforms) {
        public Contract { resources=List.copyOf(resources);requiredHostUniforms=List.copyOf(requiredHostUniforms); }
    }
    public record Translation(String source,Contract contract,Map<Integer,String> sourceIds,String originalSha256,String translatedSha256) {
        public Translation { sourceIds=Collections.unmodifiableMap(new LinkedHashMap<>(sourceIds)); }
    }
    public static final class TranslationException extends IllegalArgumentException {
        private static final long serialVersionUID=1L;
        private TranslationException(String message){super(message);}
    }
    private record Token(String text,int start,int end,int line,boolean directive) { }
    private record Edit(int start,int end,String replacement) { }
    private record Layout(int alignment,int size,int arrayStride,int matrixStride) { }
    private record Declaration(String name,ValueType type,String initialValue,List<String> components) { }
    private record Prefix(Map<String,String> layout,List<String> memory) { }
    private static final Map<String,String> TEXTURES=textureFunctions();
    private static final String PREFIX="urCompute_";
    private static final int GENERATED_ID=2147483645;
    private static final Set<String> MEMORY=Set.of("readonly","writeonly","coherent","volatile","restrict");
    private static final Set<String> IMAGE_FORMATS=Set.of("rgba32f","rgba16f","r32f","rgba8","rgba8_snorm","rg32f","rg16f","r11f_g11f_b10f","r16f","rgba16","rgb10_a2","rg16","rg8","r16","r8","rgba16_snorm","rg16_snorm","rg8_snorm","r16_snorm","r8_snorm","rgba32i","rgba16i","rgba8i","r32i","rg32i","rg16i","rg8i","r16i","r8i","rgba32ui","rgba16ui","rgba8ui","r32ui","rgb10_a2ui","rg32ui","rg16ui","rg8ui","r16ui","r8ui");
    private final Limits limits;
    public ComputeShaderTranslator(){this(Limits.defaults());}
    public ComputeShaderTranslator(Limits limits){this.limits=Objects.requireNonNull(limits);}
    public Translation translate(String program,ShaderPreprocessor.Result input,Options options){return translate(program,input.source(),input.sourceIds(),options);}
    public Translation translate(String program,String source,Options options){return translate(program,source,Map.of(0,program+".csh"),options);}
    /** Shared bounded storage-declaration parser for explicit graphics translation; never rewrites a stage body. */
    public record StorageDeclaration(Resource resource,String blockBody){ }
    public record StorageExtraction(String source,List<StorageDeclaration> declarations){
        public StorageExtraction{declarations=List.copyOf(declarations);}
    }
    public StorageExtraction extractStorage(String source,Map<Integer,String> sourceIds,Options options){
        Objects.requireNonNull(source);Objects.requireNonNull(sourceIds);Objects.requireNonNull(options);
        if(source.length()>limits.maxCharacters()||sourceIds.size()>8192)fail("Storage extraction source/map budget exceeded");
        if(sourceIds.containsKey(GENERATED_ID)||sourceIds.containsKey(2147483646))fail("Storage extraction generated source ID collision");
        Unit unit=new Unit(source,sourceIds,options,true);unit.parse();
        StringBuilder result=new StringBuilder();int cursor=0;
        for(Edit edit:unit.edits.stream().sorted(Comparator.comparingInt(Edit::start)).toList()){
            if(edit.start()<cursor)fail("Overlapping storage declaration edits");result.append(source,cursor,edit.start()).append(edit.replacement());cursor=edit.end();
        }
        result.append(source,cursor,source.length());
        return new StorageExtraction(result.toString(),unit.resources.values().stream().map(resource->new StorageDeclaration(resource,unit.blockBodies.get(resource.name()))).toList());
    }
    /** Diagnostic line IDs, comments and whitespace do not define a cross-stage block ABI. Raw body hash stays in Resource. */
    static String storageBodyAbiHash(String body){
        var parser=new ComputeShaderTranslator();
        StringBuilder canonical=new StringBuilder();
        for(Token token:parser.lex(body))if(!token.directive())canonical.append(token.text()).append('\0');
        return hash(canonical.toString());
    }
    public static String storageDeclaration(Resource resource,String blockBody){
        if(resource.kind()==Kind.SAMPLER)throw new IllegalArgumentException("Storage declaration cannot be a sampler");
        StringBuilder out=new StringBuilder("layout(");
        if(resource.kind()==Kind.STORAGE_BUFFER)out.append("std430,");else out.append(resource.imageFormat()).append(',');
        out.append("set=").append(resource.descriptorSet()).append(",binding=").append(resource.binding()).append(") ");
        if(!resource.memoryQualifiers().isEmpty())out.append(String.join(" ",resource.memoryQualifiers())).append(' ');
        if(resource.kind()==Kind.STORAGE_BUFFER){out.append("buffer ").append(resource.name()).append(' ').append(Objects.requireNonNull(blockBody));if(resource.instanceName()!=null)out.append(' ').append(resource.instanceName());}
        else out.append("uniform ").append(resource.type()).append(' ').append(resource.name());
        return out.append(";\n").toString();
    }
    private Translation translate(String program,String source,Map<Integer,String> sourceIds,Options options){
        Objects.requireNonNull(program);Objects.requireNonNull(source);Objects.requireNonNull(sourceIds);Objects.requireNonNull(options);
        if(program.isBlank()||program.length()>4096||program.indexOf('\0')>=0)fail("Invalid compute program identity");
        if(source.length()>limits.maxCharacters())fail("Compute source character budget exceeded");
        if(sourceIds.containsKey(GENERATED_ID)||sourceIds.size()>8192)fail("Compute generated source ID collision or source-map budget exceeded");
        Unit unit=new Unit(source,sourceIds,options);unit.parse();return unit.emit(program);
    }
    private final class Unit {
        final String source;final Map<Integer,String> sourceIds;final Options options;final List<Token> tokens;
        final List<Edit> edits=new ArrayList<>();final List<String> extensions=new ArrayList<>();
        final Map<String,Declaration> uniforms=new TreeMap<>();final Map<String,Resource> resources=new TreeMap<>();
        final Map<Integer,Token> retainedLines=new HashMap<>();
        final Map<String,String> blockBodies=new HashMap<>();final Set<String> functions=new HashSet<>();int version,mainCount;
        final boolean storageOnly;
        Unit(String source,Map<Integer,String> sourceIds,Options options){this(source,sourceIds,options,false);}
        Unit(String source,Map<Integer,String> sourceIds,Options options,boolean storageOnly){this.source=source;this.sourceIds=sourceIds;this.options=options;this.storageOnly=storageOnly;tokens=lex(source);}
        boolean storageUniform(int index){
            int cursor=index+1;while(cursor<tokens.size()&&(MEMORY.contains(tokens.get(cursor).text())||tokens.get(cursor).text().equals("highp")))cursor++;
            return cursor<tokens.size()&&tokens.get(cursor).text().matches("[iu]?image(?:1D|2D|3D|Cube|1DArray|2DArray|CubeArray|2DMS|2DMSArray|Buffer)");
        }
        void parse(){
            int braces=0,parentheses=0,statement=0;
            for(int i=0;i<tokens.size();i++){
                Token token=tokens.get(i);
                if(token.directive()){directive(token);statement=i+1;continue;}
                if(!storageOnly&&token.text().startsWith(PREFIX))error(token,"Reserved generated identifier prefix");
                if(braces==0&&parentheses==0&&(token.text().equals("buffer")||(token.text().equals("uniform")&&(!storageOnly||storageUniform(i))))){i=declaration(statement,i);statement=i+1;continue;}
                if(braces==0&&parentheses==0&&i>0&&tokens.get(i-1).text().matches("[A-Za-z_][A-Za-z_0-9]*")&&i+1<tokens.size()&&tokens.get(i+1).text().equals("("))functions.add(token.text());
                if(braces==0&&parentheses==0&&token.text().equals("main")&&i+1<tokens.size()&&tokens.get(i+1).text().equals("("))mainCount++;
                if(!storageOnly&&braces==0&&parentheses==0&&Set.of("attribute","varying","subroutine","precision").contains(token.text()))error(token,"Unsupported global compute interface construct");
                switch(token.text()){
                    case "("->parentheses++;
                    case ")"->{if(--parentheses<0)error(token,"Unbalanced parentheses");}
                    case "{"->{if(++braces>256)error(token,"Brace nesting limit exceeded");}
                    case "}"->{if(--braces<0)error(token,"Unbalanced braces");if(braces==0)statement=i+1;}
                    case ";"->{if(braces==0&&parentheses==0)statement=i+1;}
                    default->{ }
                }
            }
            if(version==0||mainCount!=1||braces!=0||parentheses!=0)fail("Compute translation requires exactly one desktop GLSL version and balanced main function");
            for(String name:functions)if(!storageOnly&&TEXTURES.containsKey(name))fail("User-defined overload of rewritten texture builtin is unsupported: "+name);
            List<Edit> removals=List.copyOf(edits);
            for(int i=0;!storageOnly&&i+1<tokens.size();i++){Token token=tokens.get(i);if(token.directive())continue;
                String replacement=tokens.get(i+1).text().equals("(")?TEXTURES.get(token.text()):null;
                char first=token.text().charAt(0);if(first=='.'||first>='0'&&first<='9'){replacement=FloatLiterals.exact(token.text());if(replacement.equals(token.text()))continue;}
                if(replacement!=null&&removals.stream().noneMatch(edit->edit.start()<=token.start()&&edit.end()>=token.end()))edits.add(new Edit(token.start(),token.end(),replacement));}
        }
        void directive(Token token){
            String text=token.text().strip();
            if(storageOnly){
                var versionLine=Pattern.compile("#\\h*version\\h+([0-9]{3})(?:\\h+(?:core|compatibility))?\\h*").matcher(text);
                if(versionLine.matches()){if(version!=0)error(token,"Multiple version directives");version=Integer.parseInt(versionLine.group(1));return;}
                if(text.matches("#\\h*extension.*")||text.matches("#\\h*pragma\\h+(?:optimize|debug)\\h*\\(\\h*(?:on|off)\\h*\\)\\h*"))return;
                if(text.matches("#\\h*line\\h+[0-9]+\\h+[0-9]+\\h*")){validateLine(token);return;}
                error(token,"Storage extraction requires fully preprocessed graphics input");
            }
            var versionMatcher=Pattern.compile("#\\h*version\\h+(430|440|450|460)(?:\\h+(?:core|compatibility))?\\h*").matcher(text);
            if(versionMatcher.matches()){if(version!=0)error(token,"Multiple version directives");version=Integer.parseInt(versionMatcher.group(1));blank(token.start(),token.end());return;}
            var line=Pattern.compile("#\\h*line\\h+([0-9]+)\\h+([0-9]+)\\h*").matcher(text);
            if(line.matches()){
                validateLine(token);return;
            }
            if(text.matches("#\\h*extension\\h+[A-Za-z_0-9]+\\h*:\\h*(?:enable|require)\\h*")){extensions.add(text);blank(token.start(),token.end());return;}
            if(text.matches("#\\h*pragma\\h+(?:optimize|debug)\\h*\\(\\h*(?:on|off)\\h*\\)\\h*"))return;
            error(token,"Input must be fully preprocessed; unsupported directive or extension mode");
        }
        void validateLine(Token token){
            var fields=Pattern.compile("#\\h*line\\h+([0-9]+)\\h+([0-9]+)\\h*").matcher(token.text().strip());
            if(!fields.matches())error(token,"Malformed line directive");
            int number=integer(fields.group(1),token),id=integer(fields.group(2),token);
            if(number<1||id==GENERATED_ID||(storageOnly&&id==2147483646)||!sourceIds.containsKey(id))error(token,"Line directive references an unknown source ID or invalid line");
        }
        int declaration(int start,int storage){
            Token marker=tokens.get(storage);Prefix prefix=prefix(start,storage);int cursor=storage+1;
            List<String> memory=new ArrayList<>(prefix.memory());
            while(cursor<tokens.size()&&(MEMORY.contains(tokens.get(cursor).text())||tokens.get(cursor).text().equals("highp"))){String value=tokens.get(cursor++).text();if(!value.equals("highp"))memory.add(value);}
            if(marker.text().equals("buffer"))return storageBlock(start,cursor,prefix,memory);
            if(cursor+1>=tokens.size())error(marker,"Incomplete uniform declaration");
            String typeName=tokens.get(cursor++).text();Token name=tokens.get(cursor++);identifier(name);
            if(cursor<tokens.size()&&tokens.get(cursor).text().equals("{"))error(name,"Existing uniform interface blocks need a separate host ABI");
            int array=0;
            if(cursor<tokens.size()&&tokens.get(cursor).text().equals("[")){
                cursor++;array=integer(token(cursor++).text(),name);if(array<1||array>limits.maxArrayLength())error(name,"Uniform array exceeds bounded literal range");expect(cursor++,"]");
            }
            boolean sampler=typeName.matches("[iu]?sampler(?:1D|2D|3D|Cube|1DArray|2DArray|CubeArray|2DMS|2DMSArray)(?:Shadow)?");
            boolean image=typeName.matches("[iu]?image(?:1D|2D|3D|Cube|1DArray|2DArray|CubeArray|2DMS|2DMSArray|Buffer)");
            if(sampler||image){
                if(array!=0)error(name,"Opaque descriptor arrays require a separate runtime ABI");
                if(cursor>=tokens.size()||!tokens.get(cursor).text().equals(";"))error(name,"Opaque initializer/multi-declaration is unsupported");
                Integer logical=binding(prefix,marker);String format=null;
                if(image){
                    for(String key:prefix.layout().keySet())if(IMAGE_FORMATS.contains(key)){if(format!=null)error(marker,"Multiple storage image formats");format=key;}
                    String provided=options.exactImageFormats().get(name.text());
                    if(provided!=null&&!IMAGE_FORMATS.contains(provided))error(name,"Unsupported supplied exact image format: "+provided);
                    if(format!=null&&provided!=null&&!format.equals(provided))error(name,"Source/property storage-image formats disagree");
                    if(format==null)format=provided;
                    if(format==null)error(name,"Exact storage-image format must come from source or validated active image properties");
                    boolean unsigned=format.endsWith("ui"),signed=!unsigned&&format.endsWith("i");
                    if(unsigned!=typeName.startsWith("uimage")||signed!=typeName.startsWith("iimage"))error(name,"Storage-image scalar type does not match exact format");
                }
                for(String key:prefix.layout().keySet())if(!key.equals("binding")&&!(image&&IMAGE_FORMATS.contains(key)))error(marker,"Unsupported opaque layout key: "+key);
                if(sampler&&!memory.isEmpty())error(name,"Memory access qualifiers do not apply to combined samplers");
                addResource(new Resource(image?Kind.STORAGE_IMAGE:Kind.SAMPLER,name.text(),typeName,null,logical,options.descriptorSet(),-1,format,image?access(memory,name):Access.READ_ONLY,memory,false,null),name);
            }else{
                if(!prefix.layout().isEmpty()||!memory.isEmpty())error(name,"Plain uniform layout/memory qualifiers are unsupported");
                ValueType type=type(typeName,array,name);String initial=null;List<String> components=List.of();
                if(cursor<tokens.size()&&tokens.get(cursor).text().equals("=")){
                    if(array!=0)error(name,"Uniform array initializer is unsupported");
                    int begin=++cursor;boolean constructor=cursor+1<tokens.size()&&tokens.get(cursor).text().equals(typeName)&&tokens.get(cursor+1).text().equals("(");if(constructor)cursor+=2;
                    List<String> values=new ArrayList<>();
                    while(true){String sign="";if(cursor<tokens.size()&&Set.of("+","-").contains(tokens.get(cursor).text()))sign=tokens.get(cursor++).text();values.add(literal(type,sign+token(cursor++).text(),name));
                        if(!constructor)break;String separator=token(cursor++).text();if(separator.equals(")"))break;if(!separator.equals(",")||values.size()>=16)error(name,"Unsupported uniform initializer expression");}
                    int required=type.rows()*type.columns();
                    if(values.size()==1&&required>1&&constructor){String scalar=values.getFirst();values.clear();for(int component=0;component<required;component++)values.add(type.columns()==1||component/type.rows()==component%type.rows()?scalar:"0.0");}
                    if(values.size()!=required)error(name,"Uniform initializer component count mismatch");
                    components=List.copyOf(values);StringBuilder original=new StringBuilder();for(int part=begin;part<cursor;part++)original.append(tokens.get(part).text());initial=original.toString();
                }
                if(cursor>=tokens.size()||!tokens.get(cursor).text().equals(";"))error(name,"Plain multi-declaration or initializer expression is outside this subset");
                if(uniforms.putIfAbsent(name.text(),new Declaration(name.text(),type,initial,components))!=null||resources.containsKey(name.text()))error(name,"Duplicate global host resource");
                resourceBudget();
            }
            blank(tokens.get(start).start(),tokens.get(cursor).end());return cursor;
        }
        int storageBlock(int start,int cursor,Prefix prefix,List<String> memory){
            Token block=token(cursor++);identifier(block);Integer logical=binding(prefix,block);
            if(logical==null)error(block,"SSBO requires explicit logical binding");
            if(!prefix.layout().containsKey("std430"))error(block,"SSBO must retain an explicit std430 layout");
            for(String key:prefix.layout().keySet())if(!Set.of("std430","binding").contains(key))error(block,"Unsupported SSBO layout key: "+key);
            expect(cursor,"{");int open=cursor,depth=0;
            do{
                Token item=token(cursor++);String text=item.text();
                if(item.directive()){
                    if(text.strip().startsWith("#line")||text.strip().matches("#\\h*line.*")){validateLine(item);retainedLines.put(item.start(),item);}
                    else if(!text.strip().matches("#\\h*pragma\\h+(?:optimize|debug)\\h*\\(\\h*(?:on|off)\\h*\\)\\h*"))error(item,"Unsupported directive inside storage block");
                }
                if(text.equals("{"))depth++;else if(text.equals("}"))depth--;
                if(depth>256)error(block,"Storage block nesting exceeds bound");
            }while(depth!=0);
            int close=cursor-1;String instance=null;
            if(cursor<tokens.size()&&!tokens.get(cursor).text().equals(";")){Token value=token(cursor++);identifier(value);instance=value.text();}
            expect(cursor,";");String body=source.substring(tokens.get(open).start(),tokens.get(close).end());
            Resource resource=new Resource(Kind.STORAGE_BUFFER,block.text(),"buffer",instance,logical,options.descriptorSet(),-1,null,access(memory,block),memory,true,hash(body));
            addResource(resource,block);blockBodies.put(block.text(),body);blank(tokens.get(start).start(),tokens.get(cursor).end());return cursor;
        }
        Prefix prefix(int begin,int end){
            Map<String,String> layouts=new LinkedHashMap<>();List<String> memory=new ArrayList<>();
            for(int i=begin;i<end;){Token token=tokens.get(i++);
                if(MEMORY.contains(token.text())){memory.add(token.text());continue;}
                if(token.text().equals("highp"))continue;
                if(!token.text().equals("layout"))error(token,"Unsupported declaration prefix qualifier");expect(i++,"(");
                while(true){Token key=token(i++);identifier(key);String value="";
                    if(token(i).text().equals("=")){i++;value=token(i++).text();if(!value.matches("[0-9]+"))error(key,"Layout assignments require unsigned decimal literals");}
                    if(layouts.putIfAbsent(key.text(),value)!=null)error(key,"Repeated layout key");
                    String separator=token(i++).text();if(separator.equals(")"))break;if(!separator.equals(","))error(key,"Malformed layout qualifier");
                }
            }
            return new Prefix(layouts,memory);
        }
        Integer binding(Prefix prefix,Token marker){String value=prefix.layout().get("binding");if(value==null)return null;int binding=integer(value,marker);if(binding>65535)error(marker,"Logical binding exceeds bound");return binding;}
        void addResource(Resource resource,Token marker){
            if(resources.putIfAbsent(resource.name(),resource)!=null||uniforms.containsKey(resource.name()))error(marker,"Duplicate global descriptor resource");resourceBudget();
        }
        void resourceBudget(){if(resources.size()+uniforms.size()>limits.maxResources())fail("Compute resource/declaration budget exceeded");}
        Token token(int index){if(index<0||index>=tokens.size())fail("Truncated compute declaration");return tokens.get(index);}
        void expect(int index,String value){if(!token(index).text().equals(value))error(token(index),"Expected "+value);}
        void blank(int start,int end){
            StringBuilder replacement=new StringBuilder();int i=start;
            while(i<end){Token retained=retainedLines.get(i);if(retained!=null){replacement.append(source,retained.start(),retained.end());i=retained.end();}
                else if(source.startsWith("/*",i)){int finish=source.indexOf("*/",i+2);if(finish<0||finish+2>end)fail("Invalid declaration comment span");replacement.append(source,i,finish+2);i=finish+2;}
                else if(source.startsWith("//",i)){int finish=source.indexOf('\n',i);if(finish<0||finish>end)finish=end;replacement.append(source,i,finish);i=finish;}
                else{char c=source.charAt(i++);replacement.append(c=='\r'||c=='\n'?c:' ');}}
            edits.add(new Edit(start,end,replacement.toString()));
        }
        Translation emit(String program){
            List<UniformMember> members=new ArrayList<>();int offset=0;
            for(Declaration declaration:uniforms.values()){
                Layout layout=layout(declaration.type());offset=align(offset,layout.alignment());int next=Math.addExact(offset,layout.size());
                if(next>limits.maxUniformBytes())fail("Compute uniform block exceeds configured byte bound");
                members.add(new UniformMember(declaration.name(),declaration.type(),offset,layout.size(),layout.arrayStride(),layout.matrixStride(),declaration.initialValue(),declaration.components(),Set.of(Stage.COMPUTE)));offset=next;
            }
            UniformBlock block=new UniformBlock(PREFIX+"Uniforms",options.descriptorSet(),options.uniformBinding(),align(offset,16),members);
            new UniformBlockWriter(block); // Reject invalid layout/defaults before publishing the translation.
            StringBuilder prefix=new StringBuilder("#version "+Math.max(version,450)+"\n");for(String extension:extensions)prefix.append(extension).append('\n');prefix.append("#line 1 ").append(GENERATED_ID).append('\n');
            if(!members.isEmpty()){
                prefix.append("layout(std140,set=").append(block.descriptorSet()).append(",binding=").append(block.binding()).append(") uniform ").append(block.name()).append(" {\n");
                for(var member:members)prefix.append("layout(offset=").append(member.offset()).append(") ").append(member.type().glslType()).append(' ').append(member.name()).append(member.type().arrayLength()==0?"":"["+member.type().arrayLength()+"]").append(";\n");prefix.append("};\n");
            }
            List<Resource> bound=new ArrayList<>();int binding=options.firstResourceBinding();
            for(Resource resource:resources.values()){
                if(binding==options.uniformBinding())binding++;if(binding>65535)fail("Compute descriptor range exhausted");
                Resource actual=new Resource(resource.kind(),resource.name(),resource.type(),resource.instanceName(),resource.logicalBinding(),options.descriptorSet(),binding++,resource.imageFormat(),resource.access(),resource.memoryQualifiers(),resource.std430(),resource.blockBodySha256());bound.add(actual);
                prefix.append("layout(");if(actual.kind()==Kind.STORAGE_BUFFER)prefix.append("std430,");else if(actual.kind()==Kind.STORAGE_IMAGE)prefix.append(actual.imageFormat()).append(',');
                prefix.append("set=").append(actual.descriptorSet()).append(",binding=").append(actual.binding()).append(") ");
                if(!actual.memoryQualifiers().isEmpty())prefix.append(String.join(" ",actual.memoryQualifiers())).append(' ');
                if(actual.kind()==Kind.STORAGE_BUFFER){prefix.append("buffer ").append(actual.name()).append(' ').append(blockBodies.get(actual.name()));if(actual.instanceName()!=null)prefix.append(' ').append(actual.instanceName());prefix.append(";\n#line 1 ").append(GENERATED_ID).append('\n');}
                else prefix.append("uniform ").append(actual.type()).append(' ').append(actual.name()).append(";\n");
            }
            prefix.append("#line 1 0\n");
            List<Edit> ordered=edits.stream().sorted(Comparator.comparingInt(Edit::start)).toList();int cursor=0;
            for(Edit edit:ordered){if(edit.start()<cursor)fail("Overlapping compute translation edits");prefix.append(source,cursor,edit.start()).append(edit.replacement());cursor=edit.end();}prefix.append(source,cursor,source.length());
            var directives=ShaderDirectives.parse(program+".csh",ShaderPrograms.Stage.COMPUTE,source);
            if(directives.compute().localSize()==null||directives.compute().dispatchMode()==ShaderDirectives.DispatchMode.INVALID)fail("Compute local size/dispatch declaration is missing or unsupported: "+directives.diagnostics());
            var contract=new Contract(program,block,bound,directives.compute(),members.stream().filter(member->member.initialComponents().isEmpty()).map(UniformMember::name).toList());
            Map<Integer,String> ids=new LinkedHashMap<>(sourceIds);if(!ids.containsKey(0))fail("Compute source mapping requires root ID0");ids.put(GENERATED_ID,"<generated-compute-abi>");String translated=prefix.toString();
            return new Translation(translated,contract,ids,hash(source),hash(translated));
        }
    }
    private static Access access(List<String> memory,Token token){
        if(new HashSet<>(memory).size()!=memory.size())error(token,"Repeated memory qualifier");
        if(memory.contains("readonly")&&memory.contains("writeonly"))error(token,"Conflicting image/storage access qualifiers");
        return memory.contains("readonly")?Access.READ_ONLY:memory.contains("writeonly")?Access.WRITE_ONLY:Access.READ_WRITE;
    }
    private ValueType type(String name,int array,Token token){
        if(Set.of("float","int","uint","bool").contains(name))return new ValueType(name,array,1,1,!name.equals("float"),false);
        if(name.matches("[iub]?vec[234]"))return new ValueType(name,array,name.charAt(name.length()-1)-'0',1,!name.startsWith("vec"),false);
        if(name.matches("mat[234](?:x[234])?")){int columns=name.charAt(3)-'0',rows=name.length()==4?columns:name.charAt(5)-'0';return new ValueType(name,array,rows,columns,false,false);}
        error(token,"Unsupported plain compute uniform type: "+name);return null;
    }
    private static Layout layout(ValueType type){
        int alignment=type.columns()>1?16:type.rows()==1?4:type.rows()==2?8:16;
        int size=type.columns()>1?type.columns()*16:type.rows()*4,matrixStride=type.columns()>1?16:0,arrayStride=0;
        if(type.arrayLength()>0){alignment=align(alignment,16);arrayStride=align(size,alignment);size=Math.multiplyExact(arrayStride,type.arrayLength());}
        return new Layout(alignment,size,arrayStride,matrixStride);
    }
    private static String literal(ValueType type,String text,Token token){
        String name=type.glslType();try{
            if(name.equals("bool")||name.startsWith("bvec")){if(!Set.of("true","false").contains(text))error(token,"Boolean initializer requires a literal");return text;}
            if(name.equals("uint")||name.startsWith("uvec")){if(!text.matches("[+]?(?:0|[1-9][0-9]*)[uU]?"))error(token,"Unsigned initializer requires a decimal literal");long value=Long.parseLong(text.replaceAll("[uU]$",""));if(value>0xffffffffL)error(token,"Unsigned initializer exceeds32bits");return Long.toString(value);}
            if(name.equals("int")||name.startsWith("ivec")){if(!text.matches("[+-]?(?:0|[1-9][0-9]*)"))error(token,"Signed initializer requires a decimal literal");return Integer.toString(Integer.parseInt(text));}
            if(!text.matches("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?[fF]?")||text.matches("[+-]?0[0-9]+"))error(token,"Float initializer requires a finite decimal literal");float value=Float.parseFloat(text);if(!Float.isFinite(value))error(token,"Nonfinite float initializer");return Float.toString(value);
        }catch(NumberFormatException invalid){error(token,"Initializer literal exceeds supported range");return null;}
    }
    private List<Token> lex(String source){
        List<Token> tokens=new ArrayList<>();int cursor=0,line=1;boolean lineStart=true;
        while(cursor<source.length()){
            int start=cursor,tokenLine=line;char c=source.charAt(cursor);
            if(c=='\0')fail("NUL in compute source");
            if(Character.isWhitespace(c)){if(c=='\n'){line++;lineStart=true;}cursor++;continue;}
            if(source.startsWith("//",cursor)){int end=source.indexOf('\n',cursor);cursor=end<0?source.length():end;continue;}
            if(source.startsWith("/*",cursor)){int end=source.indexOf("*/",cursor+2);if(end<0)fail("Unterminated compute comment");for(int i=cursor;i<end+2;i++)if(source.charAt(i)=='\n'){line++;lineStart=true;}cursor=end+2;continue;}
            boolean directive=c=='#'&&lineStart;
            if(directive){int end=source.indexOf('\n',cursor);cursor=end<0?source.length():end;}
            else if(Character.isLetter(c)||c=='_'){cursor++;while(cursor<source.length()&&(Character.isLetterOrDigit(source.charAt(cursor))||source.charAt(cursor)=='_'))cursor++;}
            else if(Character.isDigit(c)||(c=='.'&&cursor+1<source.length()&&Character.isDigit(source.charAt(cursor+1)))){
                cursor++;while(cursor<source.length()){char next=source.charAt(cursor),previous=source.charAt(cursor-1);if(Character.isLetterOrDigit(next)||next=='.'||next=='_'||((next=='+'||next=='-')&&(previous=='e'||previous=='E')))cursor++;else break;}
            }else{if(c=='"'||c=='\''||c=='\\'||c=='#')fail("Unexpected token in preprocessed compute source at line "+line);cursor++;}
            tokens.add(new Token(source.substring(start,cursor),start,cursor,tokenLine,directive));if(tokens.size()>limits.maxTokens())fail("Compute token budget exceeded");lineStart=false;
        }
        return tokens;
    }
    private static Map<String,String> textureFunctions(){Map<String,String> result=new HashMap<>();for(String dimension:List.of("1D","2D","3D","Cube")){result.put("texture"+dimension,"texture");result.put("texture"+dimension+"Lod","textureLod");result.put("texture"+dimension+"Proj","textureProj");result.put("texture"+dimension+"ProjLod","textureProjLod");}return Map.copyOf(result);}
    private static int align(int value,int alignment){return Math.multiplyExact(Math.floorDiv(Math.addExact(value,alignment-1),alignment),alignment);}
    private static int integer(String text,Token token){try{if(!text.matches("[0-9]+"))error(token,"Expected unsigned decimal integer");return Integer.parseInt(text);}catch(NumberFormatException invalid){error(token,"Integer exceeds int32");return 0;}}
    private static void identifier(Token token){if(!token.text().matches("[A-Za-z_][A-Za-z_0-9]{0,255}")||token.text().startsWith("gl_")||token.text().startsWith(PREFIX))error(token,"Invalid or reserved compute resource identity");}
    private static String hash(String source){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}}
    private static void error(Token token,String message){fail("Compute at preprocessed line "+token.line()+": "+message);}
    private static void fail(String message){throw new TranslationException(message);}
}
