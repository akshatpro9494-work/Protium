package dev.unifiedrenderer.integration.scene;

import dev.unifiedrenderer.compiler.ShaderPreprocessor;
import dev.unifiedrenderer.integration.inputs.LegacyShadowCulling;
import dev.unifiedrenderer.integration.inputs.LegacyShadowInputs;
import dev.unifiedrenderer.integration.inputs.PackUniformRules;
import dev.unifiedrenderer.integration.inputs.SceneEnvironmentState;
import dev.unifiedrenderer.integration.inputs.RenderedEnvironmentState.Settings;
import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.ShaderPackPreflight;
import dev.unifiedrenderer.shader.config.ConditionalProperties;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog;
import dev.unifiedrenderer.shader.runtime.BlockMaterialPlan;
import dev.unifiedrenderer.shader.runtime.ReflectionGridRule;
import dev.unifiedrenderer.shader.runtime.TracedReflections;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/** What the selected pack and options ask of the game's own inputs. */
public final class SelectedSceneInputConfig {
    public record Config(Settings settings,BlockMaterialPlan materialPlan,SelectedFeatureIds featureIds,
                         boolean separateAo,boolean oldLighting,float ambientOcclusionLevel,boolean endFlashShadows,
                         boolean oldHandLight,float eyeBrightnessHalfLife,float centerDepthHalfLife,PackUniformRules uniformRules,
                         Map<String,String> sourceHashes,Map<String,String> savedOptions,
                         Map<String,String> appliedOverrides,Map<String,String> optionValues,
                         Map<String,String> environmentMacros,Map<String,String> propertyMacros,
                         Map<String,String> effectiveProperties,Map<String,String> dimensionProperties,
                         Map<String,LegacyShadowInputs.Policy> shadowPolicies,Map<String,Float> dimensionSunPaths,
                         LegacyShadowCulling.Mode shadowCulling,Map<String,Float> shadowVoxelDistances,
                         ReflectionGridRule reflectionGrid,List<String> warnings) {
        public Config {
            Objects.requireNonNull(settings);Objects.requireNonNull(materialPlan);Objects.requireNonNull(featureIds);
            Objects.requireNonNull(uniformRules);
            if(!Float.isFinite(ambientOcclusionLevel)||ambientOcclusionLevel<0||ambientOcclusionLevel>1)
                throw new IllegalArgumentException("Selected sun path/AO inputs are invalid");
            sourceHashes=immutable(sourceHashes);savedOptions=immutable(savedOptions);appliedOverrides=immutable(appliedOverrides);
            optionValues=immutable(optionValues);environmentMacros=immutable(environmentMacros);propertyMacros=immutable(propertyMacros);
            effectiveProperties=immutable(effectiveProperties);dimensionProperties=immutable(dimensionProperties);
            shadowPolicies=immutable(shadowPolicies);dimensionSunPaths=immutable(dimensionSunPaths);warnings=List.copyOf(warnings);
            shadowVoxelDistances=immutable(shadowVoxelDistances);
            if(!shadowPolicies.keySet().equals(SHADOW_SOURCES.keySet())||!dimensionSunPaths.keySet().equals(shadowPolicies.keySet())
                    ||dimensionSunPaths.values().stream().anyMatch(path->path==null||!Float.isFinite(path)))
                throw new IllegalArgumentException("Selected scene requires finite sun paths and shadow policies for each supported dimension");
            if(shadowCulling==LegacyShadowCulling.Mode.SAFE_ZONE && !shadowVoxelDistances.keySet().equals(shadowPolicies.keySet()))
                throw new IllegalArgumentException("Selected safe-zone shadow policy is missing a dimension");
        }
        public float sunPathRotation(){return dimensionSunPaths.get("minecraft:overworld");}
    }
    /** Directives a pack may leave out, with the value Iris 1.11.7 then uses. */
    private static final Map<String,Float> CONSTANTS=Map.of("wetnessHalflife",600f,"drynessHalflife",200f,"eyeBrightnessHalflife",10f,
            "centerDepthHalflife",1f,"sunPathRotation",0f,"ambientOcclusionLevel",1f);
    private static final Map<String,String> SHADOW_CONSTANTS=Map.of(
            "shadowDistance","float","shadowMapResolution","int","shadowMapFov","float",
            "shadowIntervalSize","float","shadowNearPlane","float","shadowFarPlane","float",
            "shadowDistanceRenderMul","float","entityShadowDistanceMul","float","sunPathRotation","float");
    private static final Map<String,String> SHADOW_SOURCES=Map.of("minecraft:overworld","world0/shadow.fsh",
            "minecraft:the_nether","world-1/shadow.fsh","minecraft:the_end","world1/shadow.fsh");
    private static final Pattern LEGACY_SHADOW_COMMENT=Pattern.compile("/\\*\\s*(?:SHADOWRES|SHADOWHPL|SHADOWFOV)\\s*:");
    private static final String NUMBER="[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?[fF]?";
    private static final Pattern LITERAL=Pattern.compile(NUMBER);
    private static final Pattern CONST=Pattern.compile("^const\\h+(\\w+)\\h+(\\w+)\\h*=\\h*(.*?)\\h*;\\h*$");
    private static final Pattern CONST_HEAD=Pattern.compile("^const\\h+\\w+\\h+(\\w+)\\b.*$");
    private SelectedSceneInputConfig(){}

    /** The options do not fit the pack; everything else about it was not looked at yet. */
    public static final class RejectedOptions extends IllegalArgumentException {
        RejectedOptions(String message){super(message);}
    }

    /** Caller selects the pack, its saved options and the macro environment. This method neither writes settings nor installs a session. */
    public static Config load(Path packPath,Path savedOptionsPath,SavedShaderOptions environment) throws IOException {
        Objects.requireNonNull(packPath);Objects.requireNonNull(savedOptionsPath);Objects.requireNonNull(environment);
        SavedShaderOptions saved=SavedShaderOptions.read(savedOptionsPath);
        try(ShaderPack pack=ShaderPack.open(packPath);ShaderPreprocessor preprocessor=new ShaderPreprocessor()){
            String treeBefore=pack.contentHash();
            for(String required:List.of("world0/final.fsh","shaders.properties","block.properties","dimension.properties"))
                if(!pack.contains(required))throw new IllegalArgumentException("Selected input source is missing: "+required);
            var catalog=ShaderOptionCatalog.read(pack);ShaderPackPreflight.validateReferenceEnvironment(environment.values(),catalog);
            var applied=catalog.apply(saved.values());
            if(applied.hasErrors())throw new RejectedOptions("Selected saved options rejected: "+applied.diagnostics().stream().filter(item->item.severity()==ShaderOptionCatalog.Severity.ERROR).toList());
            var propertyMacros=new TreeMap<>(environment.values());propertyMacros.putAll(ConditionalProperties.optionMacros(catalog,applied));
            var shader=preprocessor.preprocess(pack,"world0/final.fsh",environment.values(),applied.sources());
            var constants=constantValues(shader.source());
            var properties=ConditionalProperties.read(pack,"shaders.properties",propertyMacros);
            var uniformRules=PackUniformRules.compile(properties.values(),SceneEnvironmentState.INPUTS,
                    pack.readText("shaders.properties"),name->declaredValue(pack,name));
            var block=ConditionalProperties.read(pack,"block.properties",propertyMacros);
            var materials=BlockMaterialPlan.parsePreprocessed(block.processedText(),true,block.warnings());
            if(!materials.ready())throw new IllegalArgumentException("Selected block material plan is unavailable: "+materials.diagnostics());
            var dimensions=ConditionalProperties.read(pack,"dimension.properties",propertyMacros);verifyDimensions(dimensions.values());
            var entities=ConditionalProperties.read(pack,"entity.properties",propertyMacros);
            var items=ConditionalProperties.read(pack,"item.properties",propertyMacros);
            var featureIds=new SelectedFeatureIds(SelectedFeatureIds.parse(entities.values(),"entity."),
                    SelectedFeatureIds.parse(items.values(),"item."));
            boolean separate=flag(properties.values(),"separateAo",false),old=flag(properties.values(),"oldLighting",false);
            boolean endFlashShadows=flag(properties.values(),"endFlashShadows",false),oldHandLight=flag(properties.values(),"oldHandLight",true);
            Settings settings=new Settings(constants.get("wetnessHalflife"),constants.get("drynessHalflife"));
            var hashes=new TreeMap<String,String>();hashes.put("shaderTree",treeBefore);
            var shadowPolicies=new TreeMap<String,LegacyShadowInputs.Policy>();
            var dimensionSunPaths=new TreeMap<String,Float>();
            var shadowVoxelDistances=new TreeMap<String,Float>();
            var culling = LegacyShadowCulling.Mode.of(properties.values().get("shadow.culling"), pack.contains("world0/shadow.gsh"));
            for(var entry:new TreeMap<>(SHADOW_SOURCES).entrySet()){
                if(!pack.contains(entry.getValue()))throw new IllegalArgumentException("Selected shadow source is missing: "+entry.getValue());
                var shadow=preprocessor.preprocess(pack,entry.getValue(),environment.values(),applied.sources());
                var shadowConstants=shadowConstants(shadow.source());
                shadowPolicies.put(entry.getKey(),shadowPolicy(shadowConstants));
                dimensionSunPaths.put(entry.getKey(),shadowConstants.getOrDefault("sunPathRotation",0f));
                hashes.put(entry.getValue()+":preprocessed",shadow.outputHash());
                if (culling == LegacyShadowCulling.Mode.SAFE_ZONE) {
                    String terrainSource = entry.getValue().replace("shadow.fsh", "gbuffers_terrain.fsh");
                    var terrain = preprocessor.preprocess(pack, terrainSource, environment.values(), applied.sources());
                    float distance = literalConstants(terrain.source(), Map.of("voxelDistance", "float"))
                            .getOrDefault("voxelDistance", 0f);
                    if (distance < 0) throw new IllegalArgumentException("Selected voxelDistance must be nonnegative");
                    shadowVoxelDistances.put(entry.getKey(), distance);
                    hashes.put(terrainSource + ":preprocessed", terrain.outputHash());
                }
            }
            var reflectionGrid=!TracedReflections.active()||!pack.contains("world0/shadow.vsh")?ReflectionGridRule.NONE
                    :ReflectionGridRule.read(preprocessor.preprocess(pack,"world0/shadow.vsh",environment.values(),applied.sources()).source());
            if(!Objects.equals(constants.get("sunPathRotation"),dimensionSunPaths.get("minecraft:overworld")))
                throw new IllegalArgumentException("Selected Overworld final and shadow source disagree on sunPathRotation");
            hashes.put("savedOptions",hash(saved.originalBytes()));hashes.put("referenceMacros",hash(environment.originalBytes()));
            hashes.put("world0/final.fsh:preprocessed",shader.outputHash());
            shader.dependencyHashes().forEach((name,value)->hashes.put("source:"+name,value));
            for(String name:List.of("shaders.properties","block.properties","dimension.properties"))hashes.put("source:"+name,hash(pack.read(name)));
            for(String name:List.of("entity.properties","item.properties"))if(pack.contains(name))hashes.put("source:"+name,hash(pack.read(name)));
            hashes.put("shaders.properties:processed",hash(properties.processedText().getBytes(StandardCharsets.UTF_8)));
            hashes.put("block.properties:processed",hash(block.processedText().getBytes(StandardCharsets.UTF_8)));
            hashes.put("dimension.properties:processed",hash(dimensions.processedText().getBytes(StandardCharsets.UTF_8)));
            var resolvedOptions=new TreeMap<String,String>();
            catalog.options().forEach((name,option)->resolvedOptions.put(name,applied.appliedOverrides().getOrDefault(name,option.defaultValue())));
            var warnings=new ArrayList<String>();warnings.addAll(saved.diagnostics());warnings.addAll(environment.diagnostics());
            applied.diagnostics().forEach(item->warnings.add(item.toString()));warnings.addAll(properties.warnings());warnings.addAll(uniformRules.warnings());
            warnings.addAll(block.warnings());warnings.addAll(dimensions.warnings());
            warnings.addAll(entities.warnings());warnings.addAll(items.warnings());
            if(!shader.diagnostics().isBlank())warnings.add(shader.diagnostics());
            if(!treeBefore.equals(pack.contentHash())||!Arrays.equals(saved.originalBytes(),SavedShaderOptions.read(savedOptionsPath).originalBytes()))
                throw new IllegalArgumentException("Selected pack/settings changed while input configuration was read");
            return new Config(settings,materials,featureIds,separate,old,constants.get("ambientOcclusionLevel"),endFlashShadows,
                    oldHandLight,constants.get("eyeBrightnessHalflife"),constants.get("centerDepthHalflife"),uniformRules,
                    hashes,saved.values(),applied.appliedOverrides(),resolvedOptions,environment.values(),propertyMacros,
                    properties.values(),dimensions.values(),shadowPolicies,dimensionSunPaths,culling,shadowVoxelDistances,reflectionGrid,warnings);
        }
    }

    private static boolean flag(Map<String,String> properties,String key,boolean absent){
        String value=properties.get(key);if(value==null)return absent;
        value=value.strip();
        if(!value.equals("true")&&!value.equals("false"))throw new IllegalArgumentException("Selected property is not an explicit boolean: "+key);
        return value.equals("true");
    }
    static void verifyDimensions(Map<String,String> dimensions){
        if(!"*".equals(Objects.requireNonNull(dimensions.get("dimension.world0"),"Missing selected world0 wildcard").strip())
                ||!names(dimensions.get("dimension.world-1"),"the_nether")||!names(dimensions.get("dimension.world1"),"the_end"))
            throw new IllegalArgumentException("The pack does not give the game's three dimensions their usual directories");
        // Further directories are for dimensions of other mods. Those are drawn with the programs of the overworld or the End.
        dimensions.forEach((key,list)->{
            if(key.startsWith("dimension.")&&!Set.of("dimension.world0","dimension.world-1","dimension.world1").contains(key)
                    &&(names(list,"overworld")||names(list,"the_nether")||names(list,"the_end")))
                throw new IllegalArgumentException("The pack gives a dimension of the game two directories: "+key);
        });
    }
    /** With or without the game's namespace, as in the game. */
    private static boolean names(String list,String dimension){var names=tokens(list);return names.contains(dimension)||names.contains("minecraft:"+dimension);}
    private static Set<String> tokens(String value){return value==null||value.isBlank()?Set.of():Set.copyOf(Arrays.asList(value.strip().split("\\s+")));}

    /**
     * Bounded literal subset with the existing directive policy: standalone block-comment const
     * lines count; line-comment examples and quoted strings cannot supply a declaration.
     */
    static Map<String,Float> constantValues(String source){
        var requested=new TreeMap<String,String>();CONSTANTS.keySet().forEach(name->requested.put(name,"float"));
        var result=new TreeMap<>(CONSTANTS);result.putAll(literalConstants(source,requested));
        return Collections.unmodifiableMap(result);
    }
    static LegacyShadowInputs.Policy shadowPolicy(String source){
        return shadowPolicy(shadowConstants(source));
    }
    private static Map<String,Float> shadowConstants(String source){
        if(LEGACY_SHADOW_COMMENT.matcher(source).find())throw new IllegalArgumentException("Selected legacy shadow comment directive is unsupported");
        return literalConstants(source,SHADOW_CONSTANTS);
    }
    private static LegacyShadowInputs.Policy shadowPolicy(Map<String,Float> constants){
        if(constants.containsKey("shadowMapFov"))throw new IllegalArgumentException("Selected perspective shadow rendering is unsupported");
        // These absent directive defaults belong to the inspected Iris PackShadowDirectives contract.
        return new LegacyShadowInputs.Policy(constants.getOrDefault("shadowDistance",160f),
                constants.getOrDefault("shadowMapResolution",1024f).intValue(),constants.getOrDefault("shadowIntervalSize",2f),
                constants.getOrDefault("shadowNearPlane",-100.05f),constants.getOrDefault("shadowFarPlane",156f),
                constants.getOrDefault("shadowDistanceRenderMul",-1f),constants.getOrDefault("entityShadowDistanceMul",1f));
    }
    private static Map<String,Float> literalConstants(String source,Map<String,String> requested){
        if(source.length()>32*1024*1024||source.indexOf('\0')>=0)throw new IllegalArgumentException("Selected directive source exceeds its text budget");
        StringBuilder visible=new StringBuilder(source.length());boolean block=false,line=false;char quote=0;
        for(int i=0;i<source.length();i++){
            char c=source.charAt(i),next=i+1<source.length()?source.charAt(i+1):0;
            if(c=='\n'||c=='\r'){visible.append(c);line=false;if(quote!=0)throw new IllegalArgumentException("Unterminated selected directive string");continue;}
            if(line){visible.append(' ');continue;}
            if(quote!=0){
                if(c=='\\'&&next!=0){visible.append("  ");i++;}
                else if(c==quote){quote=0;visible.append(' ');}else visible.append(' ');
                continue;
            }
            if(c=='/'&&next=='/'){line=true;visible.append("  ");i++;}
            else if(!block&&c=='/'&&next=='*'){block=true;visible.append("? ");i++;}
            else if(block&&c=='*'&&next=='/'){block=false;visible.append(" ?");i++;}
            else if(!block&&(c=='\"'||c=='\'')){quote=c;visible.append('?');}
            else visible.append(c);
        }
        if(block||quote!=0)throw new IllegalArgumentException("Unterminated selected directive comment/string");
        var result=new TreeMap<String,Float>();
        for(String physical:visible.toString().split("\\r\\n|\\n|\\r",-1)){
            if(physical.length()>65536)throw new IllegalArgumentException("Selected directive physical line is too long");
            String text=physical.strip();var head=CONST_HEAD.matcher(text);
            if(!head.matches()||!requested.containsKey(head.group(1)))continue;
            var declaration=CONST.matcher(text);
            if(!declaration.matches()||!declaration.group(1).equals(requested.get(head.group(1))))throw new IllegalArgumentException("Unimplemented selected constant declaration: "+text);
            String name=declaration.group(2),literal=declaration.group(3).strip();
            float value;
            if(declaration.group(1).equals("int")){
                if(!literal.matches("[+-]?[0-9]+"))throw new IllegalArgumentException("Selected shadow resolution requires a decimal integer literal");
                value=Integer.parseInt(literal);
            }else value=number(literal);
            if(result.putIfAbsent(name,value)!=null)throw new IllegalArgumentException("Duplicate selected constant: "+name);
        }
        return Collections.unmodifiableMap(result);
    }
    private static float number(String literal){
        if(!LITERAL.matcher(literal).matches())throw new IllegalArgumentException("Selected value requires a resolved decimal float literal: "+literal);
        float value=Float.parseFloat(literal);if(!Float.isFinite(value))throw new IllegalArgumentException("Nonfinite selected literal");return value;
    }
    private static <K,V> Map<K,V> immutable(Map<K,V> values){return Collections.unmodifiableMap(new LinkedHashMap<>(values));}
    private static String hash(byte[] data){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }

    /** The value the pack's shaders give a uniform in its declaration, or null. Every pack declares its own ones in one place. */
    private static float[] declaredValue(ShaderPack pack,String name) {
        var declaration=java.util.regex.Pattern.compile("\\buniform\\s+\\w+\\s+"+name+"\\s*=\\s*(?:\\w+\\s*\\()?([^;)]+)\\)?\\s*;");
        try {
            for(String file:pack.resourceNames()) {
                if(!file.endsWith(".glsl"))continue;
                var match=declaration.matcher(pack.readText(file));if(!match.find())continue;
                var parts=match.group(1).split(",");var value=new float[parts.length];
                for(int i=0;i<value.length;i++){String part=parts[i].strip();value[i]=part.equals("true")?1:part.equals("false")?0:Float.parseFloat(part);}
                return value;
            }
            return null;
        } catch(IOException failure){throw new java.io.UncheckedIOException(failure);}
    }
}
