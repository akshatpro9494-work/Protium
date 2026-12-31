package dev.unifiedrenderer.shader.runtime;

import java.io.IOException;
import java.io.StringReader;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Ordered block.properties interpretation, independently implemented from observed reference
 * semantics. Conditional/include/option preprocessing belongs to the caller. Native registry
 * values, tag population, lifecycle and the actual emitted terrain vertices remain upstream.
 */
public final class BlockMaterialPlan {
    public record Property(String key,String value) {
        public Property {
            text(key,"property key");Objects.requireNonNull(value,"property value");
            if(!key.equals(key.strip())||value.length()>4_194_304||value.indexOf('\0')>=0)throw new IllegalArgumentException("Invalid ordered property extent/key");
        }
    }
    public record Diagnostic(String code,String detail,boolean blocksResolution) {
        public Diagnostic { text(code,"diagnostic code");Objects.requireNonNull(detail); }
    }
    public enum Layer { SOLID,CUTOUT,CUTOUT_MIPPED,TRANSLUCENT }
    public record Selector(String id,boolean tag,Map<String,String> predicates,String sourceToken) {
        public Selector {
            id=identifier(id);Objects.requireNonNull(predicates);text(sourceToken,"selector source");
            var copy=new LinkedHashMap<String,String>();
            predicates.forEach((name,value)->{text(name,"state property");text(value,"state value");copy.put(name,value);});
            predicates=Collections.unmodifiableMap(copy);
        }
    }
    public record Rule(int materialId,Selector selector) { public Rule { Objects.requireNonNull(selector); } }
    /** properties must contain every property of this actual native block state; tags are native memberships. */
    public record State(String blockId,Map<String,String> properties,Set<String> tags) {
        public State {
            blockId=identifier(blockId);Objects.requireNonNull(properties);Objects.requireNonNull(tags);
            var values=new TreeMap<String,String>();properties.forEach((key,value)->{text(key,"native state property");text(value,"native state value");values.put(key,value);});
            properties=Collections.unmodifiableMap(values);var memberships=new TreeSet<String>();for(String tag:tags)memberships.add(identifier(tag));tags=Collections.unmodifiableSet(memberships);
        }
    }
    public record Entity(float x,float y,float z,float w){}
    /** -1 when unmatched is the observed reference default, not a guessed material classification. */
    public record Resolution(int materialId,Optional<Rule> match,List<Diagnostic> diagnostics) {
        public Resolution { Objects.requireNonNull(match);diagnostics=List.copyOf(diagnostics); }
        public Entity entity(boolean fluid){return new Entity(materialId,fluid?1:0,0,1);}
    }
    private static final Pattern IDENTIFIER=Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    private static final Pattern DIRECTIVE=Pattern.compile("(?m)^\\s*#\\s*(?:if|ifdef|ifndef|elif|else|endif|define|undef|include|error)\\b");
    private final List<Property> orderedProperties;
    private final List<Rule> blockRules,tagRules;
    private final Map<String,Layer> layerOverrides;
    private final List<Diagnostic> diagnostics;
    private final List<String> preprocessingDiagnostics;
    private final boolean preprocessingComplete;
    private BlockMaterialPlan(List<Property> properties,List<Rule> blocks,List<Rule> tags,Map<String,Layer> layers,
                              List<Diagnostic> diagnostics,boolean complete,List<String> preprocessingDiagnostics){
        orderedProperties=List.copyOf(properties);blockRules=List.copyOf(blocks);tagRules=List.copyOf(tags);
        layerOverrides=Collections.unmodifiableMap(new LinkedHashMap<>(layers));this.diagnostics=List.copyOf(diagnostics);
        preprocessingComplete=complete;this.preprocessingDiagnostics=List.copyOf(preprocessingDiagnostics);
    }
    public List<Property> orderedProperties(){return orderedProperties;}
    public List<Rule> blockRules(){return blockRules;}
    public List<Rule> tagRules(){return tagRules;}
    public Map<String,Layer> layerOverrides(){return layerOverrides;}
    public List<Diagnostic> diagnostics(){return diagnostics;}
    public List<String> preprocessingDiagnostics(){return preprocessingDiagnostics;}
    public boolean preprocessingComplete(){return preprocessingComplete;}
    public boolean ready(){return preprocessingComplete&&diagnostics.stream().noneMatch(Diagnostic::blocksResolution);}

    /** Java property escapes/continuations are decoded while retaining insertion and duplicate-key evidence. */
    public static BlockMaterialPlan parsePreprocessed(String source,boolean preprocessingComplete,List<String> preprocessingDiagnostics){
        Objects.requireNonNull(source);Objects.requireNonNull(preprocessingDiagnostics);
        if(source.length()>8_388_608||source.indexOf('\0')>=0)throw new IllegalArgumentException("Material properties source budget/encoding exceeded");
        var input=new ArrayList<Property>();var diagnostics=new ArrayList<String>(preprocessingDiagnostics);boolean complete=preprocessingComplete;
        if(DIRECTIVE.matcher(source).find()){complete=false;diagnostics.add("Unresolved conditional/include/preprocessor directive in material source");}
        Properties reader=new Properties(){
            private static final long serialVersionUID=1L;
            @Override public synchronized Object put(Object key,Object value){input.add(new Property((String)key,(String)value));return super.put(key,value);}
        };
        try{reader.load(new StringReader(source));}
        catch(IOException|IllegalArgumentException failure){complete=false;diagnostics.add("Material property decoding failed: "+failure.getMessage());}
        return compilePreprocessed(input,complete,diagnostics);
    }
    /** Never pass a sorted map: explicit block rules retain source order, ahead of every tag rule. */
    public static BlockMaterialPlan compilePreprocessed(List<Property> input,boolean preprocessingComplete,List<String> preprocessingDiagnostics){
        Objects.requireNonNull(input);Objects.requireNonNull(preprocessingDiagnostics);
        if(input.size()>100_000)throw new IllegalArgumentException("Material property count budget exceeded");
        var original=List.copyOf(input);var effective=new LinkedHashMap<String,String>();var diagnostics=new ArrayList<Diagnostic>();
        for(var property:original){
            if(effective.containsKey(property.key()))diagnostics.add(new Diagnostic("DUPLICATE_PROPERTY","Latest value retains the first insertion slot: "+property.key(),false));
            effective.put(property.key(),property.value());
        }
        var blocks=new LinkedHashMap<Integer,List<Selector>>();var tags=new LinkedHashMap<Integer,List<Selector>>();var layers=new LinkedHashMap<String,Layer>();
        int selectorCount=0;
        for(var property:effective.entrySet()){
            String key=property.getKey();
            if(key.startsWith("block.")){
                int id;try{id=Integer.parseInt(key.substring(6));}catch(NumberFormatException invalid){diagnostics.add(new Diagnostic("INVALID_BLOCK_ID",key,true));continue;}
                var blockValues=new ArrayList<Selector>();var tagValues=new ArrayList<Selector>();
                for(String token:tokens(property.getValue())){
                    if(++selectorCount>250_000)throw new IllegalArgumentException("Material selector budget exceeded");
                    try{var selector=parseSelector(token);(selector.tag()?tagValues:blockValues).add(selector);}
                    catch(IllegalArgumentException invalid){diagnostics.add(new Diagnostic("INVALID_BLOCK_SELECTOR",key+": "+token+": "+invalid.getMessage(),true));}
                }
                if(blocks.containsKey(id))diagnostics.add(new Diagnostic("DUPLICATE_NUMERIC_ID","Latest selector lists retain the first numeric ID slot: "+id,false));
                blocks.put(id,List.copyOf(blockValues));tags.put(id,List.copyOf(tagValues));
            }else if(key.startsWith("layer.")){
                Layer layer;try{layer=Layer.valueOf(key.substring(6).toUpperCase(Locale.ROOT));}
                catch(IllegalArgumentException invalid){diagnostics.add(new Diagnostic("INVALID_LAYER",key,true));continue;}
                for(String token:tokens(property.getValue())){
                    try{var selector=parseSelector(token);if(selector.tag()||!selector.predicates().isEmpty())throw new IllegalArgumentException("Layer selectors require plain block identities");layers.put(selector.id(),layer);}
                    catch(IllegalArgumentException invalid){diagnostics.add(new Diagnostic("INVALID_LAYER_SELECTOR",key+": "+token,true));}
                }
            }
        }
        return new BlockMaterialPlan(original,flatten(blocks),flatten(tags),layers,diagnostics,preprocessingComplete,preprocessingDiagnostics);
    }
    public Resolution resolve(State state){
        Objects.requireNonNull(state);if(!ready())throw new IllegalStateException("Material plan has unresolved preprocessing/source diagnostics");
        var warnings=new ArrayList<Diagnostic>();
        for(var rules:List.of(blockRules,tagRules))for(var rule:rules){
            var selector=rule.selector();
            if(selector.tag()?!state.tags().contains(selector.id()):(!state.blockId().equals(selector.id())||selector.id().equals("minecraft:air")))continue;
            boolean matches=true;
            for(var predicate:selector.predicates().entrySet()){
                String actual=state.properties().get(predicate.getKey());
                if(actual==null)warnings.add(new Diagnostic("UNKNOWN_STATE_PROPERTY_IGNORED",selector.sourceToken()+": "+predicate.getKey()+" is absent from actual state definition "+state.blockId(),false));
                else if(!actual.equals(predicate.getValue())){matches=false;break;}
            }
            if(matches)return new Resolution(rule.materialId(),Optional.of(rule),warnings);
        }
        return new Resolution(-1,Optional.empty(),warnings);
    }
    public Optional<Layer> layer(State state){Objects.requireNonNull(state);if(!ready())throw new IllegalStateException("Material plan is not ready");return Optional.ofNullable(layerOverrides.get(state.blockId()));}
    private static List<Rule> flatten(Map<Integer,List<Selector>> groups){
        var result=new ArrayList<Rule>();groups.forEach((id,selectors)->selectors.forEach(selector->result.add(new Rule(id,selector))));return List.copyOf(result);
    }
    private static List<String> tokens(String value){return Arrays.stream(value.split("\\s+")).filter(token->!token.isEmpty()).toList();}
    public static Selector parseSelector(String sourceToken){
        text(sourceToken,"block selector");boolean tag=sourceToken.startsWith("%");String value=tag?sourceToken.substring(1):sourceToken;
        String[] parts=value.split(":",-1);if(parts.length==0||parts[0].isEmpty())throw new IllegalArgumentException("Empty block identity");
        boolean defaultNamespace=parts.length==1||parts[1].contains("=");
        String id=defaultNamespace?"minecraft:"+parts[0]:parts[0]+":"+parts[1];int first=defaultNamespace?1:2;
        var predicates=new LinkedHashMap<String,String>();
        for(int i=first;i<parts.length;i++){
            String[] pair=parts[i].split("=",-1);if(pair.length!=2||pair[0].isEmpty()||pair[1].isEmpty())throw new IllegalArgumentException("Malformed state predicate");predicates.put(pair[0],pair[1]);
        }
        return new Selector(id,tag,predicates,sourceToken);
    }
    private static String identifier(String value){Objects.requireNonNull(value);if(!IDENTIFIER.matcher(value).matches())throw new IllegalArgumentException("Invalid namespaced identity: "+value);return value;}
    private static void text(String value,String field){if(value==null||value.isEmpty()||value.length()>65_536||value.indexOf('\0')>=0)throw new IllegalArgumentException("Invalid "+field);}
}
