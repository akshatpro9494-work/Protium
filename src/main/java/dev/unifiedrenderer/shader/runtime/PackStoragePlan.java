package dev.unifiedrenderer.shader.runtime;

import java.util.*;
import java.util.regex.Pattern;

/** Strict, bounded CPU metadata for effective image/SSBO declarations. Allocates no GPU resource. */
public final class PackStoragePlan {
    private static final Pattern NAME=Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,63}");
    private static final Pattern INTEGER=Pattern.compile("[0-9]+");
    /** Named like the formats of NativeStorageImages. */
    public enum Format {
        R8_UINT("RED_INTEGER","R8UI",Set.of("UNSIGNED_INT","UNSIGNED_BYTE"),1),
        R16_UINT("RED_INTEGER","R16UI",Set.of("UNSIGNED_INT","UNSIGNED_SHORT"),2),
        R32_UINT("RED_INTEGER","R32UI",Set.of("UNSIGNED_INT"),4),
        R32_SINT("RED_INTEGER","R32I",Set.of("INT"),4),
        RGBA16_SFLOAT("RGBA","RGBA16F",Set.of("HALF_FLOAT","FLOAT"),8),
        RGBA8_UNORM("RGBA","RGBA8",Set.of("UNSIGNED_BYTE"),4);
        private final String pixelFormat,internalFormat;
        private final Set<String> pixelTypes; private final int bytes;
        Format(String pixelFormat,String internalFormat,Set<String> pixelTypes,int bytes) {
            this.pixelFormat=pixelFormat;this.internalFormat=internalFormat;this.pixelTypes=pixelTypes;this.bytes=bytes;
        }
        public int bytesPerTexel(){return bytes;}
    }
    public record Limits(int maxImages,int maxBuffers,int maxDimension,long maxImageBytes,long maxBufferBytes,long maxTotalBytes) {
        public Limits {
            if(maxImages<1||maxImages>16||maxBuffers<1||maxBuffers>13||maxDimension<1||maxDimension>32768
                    ||maxImageBytes<1||maxBufferBytes<1||maxTotalBytes<1) throw new IllegalArgumentException("Invalid storage planning bounds");
        }
        public static Limits defaults(){return new Limits(16,13,32768,2L<<30,4L<<30,8L<<30);}
    }
    public record Issue(String code,String property,String message) { }
    /** A fixed or resolved-relative 2D/3D image; original property tokens remain separately available. */
    public record Image(String name,Optional<String> samplerName,Format format,String pixelFormat,
                        String internalFormat,String pixelType,boolean clearEveryFrame,boolean relative,
                        float relativeWidth,float relativeHeight,int width,int height,int depth,boolean threeDimensional,
                        long logicalBytes) {
        public Image { Objects.requireNonNull(samplerName);Objects.requireNonNull(format); }
        public boolean initialZeroClearRequired(){return true;}
        public boolean preservesAcrossFrames(){return !clearEveryFrame;}
    }
    /** Declared byte count only; no allocation, file read, binding or initialization is implied. */
    public record StorageBuffer(int binding,long declaredBytes,boolean relative,float scaleX,float scaleY,
                                Optional<String> initializerResource) {
        public StorageBuffer {Objects.requireNonNull(initializerResource);}
    }
    public record Plan(int viewportWidth,int viewportHeight,Map<String,String> declarations,Map<String,Image> images,
                       Map<Integer,StorageBuffer> buffers,long imageLogicalBytes,long fixedBufferBytes,List<Issue> issues) {
        public Plan {
            declarations=Collections.unmodifiableMap(new TreeMap<>(declarations));images=Collections.unmodifiableMap(new TreeMap<>(images));
            buffers=Collections.unmodifiableMap(new TreeMap<>(buffers));issues=List.copyOf(issues);
        }
        /** Metadata is complete only when every active storage declaration was understood and bounded. */
        public boolean supported(){return issues.isEmpty();}
        public List<Image> requireSupportedImages(){
            if(!supported())throw new IllegalStateException("Storage declarations are not supported: "+issues);
            return List.copyOf(images.values());
        }
    }
    private PackStoragePlan(){ }
    public static Plan compile(Map<String,String> effectiveProperties,int viewportWidth,int viewportHeight) {
        return compile(effectiveProperties,viewportWidth,viewportHeight,Limits.defaults());
    }
    public static Plan compile(Map<String,String> effectiveProperties,int viewportWidth,int viewportHeight,Limits limits) {
        Objects.requireNonNull(effectiveProperties);Objects.requireNonNull(limits);
        if(effectiveProperties.size()>32768||viewportWidth<1||viewportHeight<1
                ||viewportWidth>limits.maxDimension()||viewportHeight>limits.maxDimension())throw new IllegalArgumentException("Invalid storage planning viewport/property budget");
        Map<String,String> declarations=new TreeMap<>();
        for(var entry:effectiveProperties.entrySet()) {
            String key=Objects.requireNonNull(entry.getKey()),value=Objects.requireNonNull(entry.getValue());
            if(key.length()>4096||value.length()>65536)throw new IllegalArgumentException("Property text budget exceeded");
            if(key.startsWith("image.")||key.startsWith("bufferObject."))declarations.put(key,value);
        }
        Map<String,Image> images=new TreeMap<>();Map<Integer,StorageBuffer> buffers=new TreeMap<>();List<Issue> issues=new ArrayList<>();
        Set<String> sampledNames=new HashSet<>();long imageBytes=0,bufferBytes=0;
        for(var entry:declarations.entrySet()) {
            String key=entry.getKey();
            try {
                if(key.startsWith("image.")) {
                    if(images.size()>=limits.maxImages())throw invalid("IMAGE_COUNT","Too many custom storage images");
                    Image image=image(key,entry.getValue(),viewportWidth,viewportHeight,limits);
                    if(!sampledNames.add(image.name()))throw invalid("IMAGE_BINDING_COLLISION","Duplicate image/sampler name: "+image.name());
                    if(image.samplerName().isPresent()&&!sampledNames.add(image.samplerName().orElseThrow()))
                        throw invalid("IMAGE_BINDING_COLLISION","Duplicate image/sampler name: "+image.samplerName().orElseThrow());
                    images.put(image.name(),image);imageBytes=Math.addExact(imageBytes,image.logicalBytes());
                } else {
                    if(buffers.size()>=limits.maxBuffers())throw invalid("BUFFER_COUNT","Too many SSBO declarations");
                    StorageBuffer buffer=buffer(key,entry.getValue(),limits);
                    if(buffers.putIfAbsent(buffer.binding(),buffer)!=null)throw invalid("BUFFER_ALIAS","Multiple property spellings select the same SSBO binding");
                    if(buffer.relative())issues.add(new Issue("RELATIVE_SSBO_UNSUPPORTED",key,"Relative SSBO sizing must be implemented before allocation; declared size is not resolved bytes"));
                    else bufferBytes=Math.addExact(bufferBytes,buffer.declaredBytes());
                    if(buffer.initializerResource().isPresent())issues.add(new Issue("SSBO_INITIALIZER_UNSUPPORTED",key,"Initializer resource must be validated/read before this SSBO can be initialized"));
                }
            } catch(Invalid invalid) {issues.add(new Issue(invalid.code,key,invalid.getMessage()));}
            catch(ArithmeticException overflow){issues.add(new Issue("BYTE_OVERFLOW",key,"Storage dimension/byte arithmetic overflow"));}
        }
        try {if(Math.addExact(imageBytes,bufferBytes)>limits.maxTotalBytes())issues.add(new Issue("TOTAL_BYTE_BUDGET","storage","Logical image plus fixed buffer bytes exceed planning bound"));}
        catch(ArithmeticException overflow){issues.add(new Issue("BYTE_OVERFLOW","storage","Aggregate storage bytes overflow"));}
        return new Plan(viewportWidth,viewportHeight,declarations,images,buffers,imageBytes,bufferBytes,issues);
    }
    private static Image image(String key,String value,int viewportWidth,int viewportHeight,Limits limits) {
        String name=key.substring(6);identifier(name,"image name");String[] tokens=tokens(value);
        if(tokens.length<7||tokens.length>9)throw invalid("IMAGE_ARITY","Expected sampler format internalFormat pixelType clear relative and dimensions");
        Optional<String> sampler=tokens[0].equals("none")?Optional.empty():Optional.of(tokens[0]);sampler.ifPresent(nameValue->identifier(nameValue,"sampler name"));
        String pixel=tokens[1].toUpperCase(Locale.US),internal=tokens[2].toUpperCase(Locale.US),type=tokens[3].toUpperCase(Locale.US);
        Format format=Arrays.stream(Format.values()).filter(candidate->candidate.pixelFormat.equals(pixel)&&candidate.internalFormat.equals(internal)&&candidate.pixelTypes.contains(type)).findFirst()
                .orElseThrow(()->invalid("IMAGE_FORMAT","Unsupported exact pixel/internal/type combination: "+pixel+"/"+internal+"/"+type));
        boolean clear=bool(tokens[4]),relative=bool(tokens[5]);int width,height,depth=1;boolean threeDimensional=false;float scaleX=0,scaleY=0;
        if(relative) {
            if(tokens.length!=8)throw invalid("RELATIVE_IMAGE_ARITY","Relative images require exactly two float scale factors");
            scaleX=scale(tokens[6]);scaleY=scale(tokens[7]);
            float scaledWidth=(float)viewportWidth*scaleX,scaledHeight=(float)viewportHeight*scaleY;
            if(!Float.isFinite(scaledWidth)||!Float.isFinite(scaledHeight)||scaledWidth>=Integer.MAX_VALUE||scaledHeight>=Integer.MAX_VALUE)
                throw invalid("IMAGE_DIMENSION","Relative dimension cannot be represented");
            width=(int)scaledWidth;height=(int)scaledHeight;
        } else {
            if(tokens.length==7)throw invalid("IMAGE_1D_UNSUPPORTED","1D image allocation/view semantics are not implemented; no 2D substitution");
            width=integer(tokens[6],"image width");height=integer(tokens[7],"image height");
            if(tokens.length==9){depth=integer(tokens[8],"image depth");threeDimensional=true;}
        }
        if(width<1||height<1||depth<1||width>limits.maxDimension()||height>limits.maxDimension()||depth>limits.maxDimension())
            throw invalid("IMAGE_DIMENSION","Resolved storage extent outside positive planning bounds");
        long bytes=Math.multiplyExact(Math.multiplyExact(Math.multiplyExact((long)width,height),depth),format.bytesPerTexel());
        if(bytes>limits.maxImageBytes())throw invalid("IMAGE_BYTE_BUDGET","Storage image exceeds logical per-image byte bound");
        return new Image(name,sampler,format,pixel,internal,type,clear,relative,scaleX,scaleY,width,height,depth,threeDimensional,bytes);
    }
    private static StorageBuffer buffer(String key,String value,Limits limits) {
        int binding=integer(key.substring(13),"SSBO binding");if(binding<0||binding>12)throw invalid("BUFFER_BINDING","SSBO bindings above12 are reserved");
        String[] tokens=tokens(value);if(tokens.length!=1&&tokens.length!=2&&tokens.length!=4)throw invalid("BUFFER_ARITY","SSBO needs size, size initializer, or size relative scaleX scaleY");
        long bytes=longInteger(tokens[0],"SSBO declared bytes");if(bytes<1||bytes>limits.maxBufferBytes())throw invalid("BUFFER_BYTE_BUDGET","SSBO byte count outside positive planning bound");
        boolean relative=false;float scaleX=0,scaleY=0;Optional<String> initializer=Optional.empty();
        if(tokens.length==2) {
            String resource=tokens[1];if(resource.length()>1024||resource.indexOf('\0')>=0)throw invalid("SSBO_INITIALIZER","Invalid initializer resource token");
            initializer=Optional.of(resource);
        } else if(tokens.length==4) {relative=bool(tokens[1]);scaleX=scale(tokens[2]);scaleY=scale(tokens[3]);}
        return new StorageBuffer(binding,bytes,relative,scaleX,scaleY,initializer);
    }
    private static String[] tokens(String value) {
        if(value.isBlank()||value.length()>4096)throw invalid("STORAGE_TEXT","Empty or over-budget storage declaration");
        String[] parts=value.trim().split(" ",-1);
        for(String part:parts)if(part.isEmpty()||part.chars().anyMatch(Character::isWhitespace))throw invalid("STORAGE_WHITESPACE","Expected single ASCII spaces between storage tokens");
        return parts;
    }
    private static int integer(String value,String subject) {
        long result=longInteger(value,subject);if(result>Integer.MAX_VALUE)throw invalid("INTEGER_RANGE",subject+" exceeds signed32bits");return (int)result;
    }
    private static long longInteger(String value,String subject) {
        if(!INTEGER.matcher(value).matches())throw invalid("INTEGER_SYNTAX",subject+" needs an explicit nonnegative integer, not an unresolved macro");
        try{return Long.parseLong(value);}catch(NumberFormatException failure){throw invalid("INTEGER_RANGE",subject+" exceeds signed64bits");}
    }
    private static float scale(String value) {
        try {float scale=Float.parseFloat(value);if(!Float.isFinite(scale)||scale<=0)throw invalid("SCALE_RANGE","Scale must be finite and positive");return scale;}
        catch(NumberFormatException failure){throw invalid("SCALE_SYNTAX","Scale must be resolved float syntax");}
    }
    private static boolean bool(String value) {
        if(value.equalsIgnoreCase("true"))return true;if(value.equalsIgnoreCase("false"))return false;
        throw invalid("BOOLEAN_SYNTAX","Boolean must be explicit true or false; malformed values never become false");
    }
    private static void identifier(String value,String subject){if(!NAME.matcher(value).matches())throw invalid("IDENTIFIER",subject+" must be a bounded GLSL identifier");}
    private static Invalid invalid(String code,String message){return new Invalid(code,message);}
    private static final class Invalid extends IllegalArgumentException {
        private static final long serialVersionUID=1L;final String code;
        Invalid(String code,String message){super(message);this.code=code;}
    }
}