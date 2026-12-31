package dev.unifiedrenderer.integration.scene;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

/** Detached, bounded CPU capture of emitted 26.3 terrain quads. No shader material IDs or GPU ownership. */
public final class TerrainMeshInputs {
    public static final int BLOCK_STRIDE=28,VERTICES_PER_QUAD=4,QUAD_BYTES=112;
    private static final long GENERATION_CHARGE=512,QUAD_BASE_CHARGE=768;
    public enum Layer { SOLID,CUTOUT,TRANSLUCENT }
    /** MESH is a block face of a renderer that no longer knows its sprite. */
    public enum SourceKind { BLOCK,FLUID,MESH }
    /** Caller supplies a fresh monotonic generation per world epoch, never a recycled render-section index. */
    public record Generation(long worldEpoch,long generation,int sectionX,int sectionY,int sectionZ) {
        public Generation {if(worldEpoch<0||generation<1)throw new IllegalArgumentException("Invalid world epoch/monotonic terrain generation");}
    }
    public record State(String registryId,Map<String,String> properties) {
        public State {
            registryId=text(registryId);Objects.requireNonNull(properties);
            if(properties.size()>64)throw new IllegalArgumentException("State property count exceeds capture bound");
            var stable=new TreeMap<String,String>();properties.forEach((key,value)->stable.put(text(key),text(value)));properties=Collections.unmodifiableMap(stable);
        }
    }
    public record Sprite(String atlasId,String spriteId,float u0,float u1,float v0,float v1,int pixelWidth,int pixelHeight,boolean animated) {
        public Sprite {
            atlasId=text(atlasId);spriteId=text(spriteId);finite(u0,u1,v0,v1);
            if(u0<0||u1>1||v0<0||v1>1||u0>=u1||v0>=v1||pixelWidth<1||pixelHeight<1)throw new IllegalArgumentException("Invalid actual sprite bounds/extent");
        }
    }
    /** Optional fields stay absent when an emission route cannot prove a baked-material property. */
    public record Context(SourceKind sourceKind,State blockState,State materialState,Optional<State> fluidState,int blockX,int blockY,int blockZ,
                          Optional<Sprite> sprite,Layer declaredLayer,Layer effectiveLayer,OptionalInt tintIndex,int blockLightEmission,OptionalInt materialLightEmission,
                          OptionalInt materialFlags,Optional<String> face,Optional<String> shadeDirectionOverride) {
        public Context {
            Objects.requireNonNull(sourceKind);Objects.requireNonNull(blockState);Objects.requireNonNull(materialState);Objects.requireNonNull(fluidState);Objects.requireNonNull(sprite);
            Objects.requireNonNull(declaredLayer);Objects.requireNonNull(effectiveLayer);Objects.requireNonNull(tintIndex);Objects.requireNonNull(materialFlags);Objects.requireNonNull(materialLightEmission);
            face=Objects.requireNonNull(face).map(TerrainMeshInputs::text);shadeDirectionOverride=Objects.requireNonNull(shadeDirectionOverride).map(TerrainMeshInputs::text);
            if(blockLightEmission<0||blockLightEmission>15||materialLightEmission.isPresent()&&(materialLightEmission.getAsInt()<0||materialLightEmission.getAsInt()>15)||tintIndex.isPresent()&&tintIndex.getAsInt()<-1)throw new IllegalArgumentException("Invalid actual tint/emission metadata");
            // effectiveLayer differs from declaredLayer for force-opaque leaves (SOLID) and pack block.properties layer.* overrides.
            if(sourceKind==SourceKind.BLOCK&&(sprite.isEmpty()||tintIndex.isEmpty()||materialLightEmission.isEmpty()||materialFlags.isEmpty()||face.isEmpty()))throw new IllegalArgumentException("Block capture requires actual baked sprite/tint/emission/flags/face context");
            if(sourceKind==SourceKind.MESH&&(tintIndex.isEmpty()||materialLightEmission.isEmpty()||face.isEmpty()))throw new IllegalArgumentException("Mesh capture requires the tint, emission and face of its quad");
            if(sourceKind!=SourceKind.FLUID&&!materialState.equals(blockState))throw new IllegalArgumentException("Block material state must equal the actual emitted block state");
            if(sourceKind==SourceKind.FLUID&&fluidState.isEmpty())throw new IllegalArgumentException("Fluid capture requires actual fluid state");
        }
    }
    /** Called synchronously on the builder's worker; implementations may wrap reused game vectors/instances. */
    public interface QuadSource {
        float x(int vertex);float y(int vertex);float z(int vertex);
        long packedUv(int vertex);int argb(int vertex);int emittedLight(int vertex);
        default OptionalInt overlayCoords(){return OptionalInt.empty();}
        default Optional<TerrainLightingSnapshot> lightingInputs(){return Optional.empty();}
        default boolean hasNormal(int vertex){return false;}
        default float normalX(int vertex){throw new IllegalStateException("No captured source normal");}
        default float normalY(int vertex){throw new IllegalStateException("No captured source normal");}
        default float normalZ(int vertex){throw new IllegalStateException("No captured source normal");}
    }
    public record Normal(float x,float y,float z) {public Normal {finite(x,y,z);}}
    public record Vertex(float x,float y,float z,float u,float v,int argb,int emittedLight,Optional<Normal> normal) {
        public Vertex {finite(x,y,z,u,v);Objects.requireNonNull(normal);}
    }
    private static final java.lang.invoke.VarHandle WORDS=java.lang.invoke.MethodHandles.byteArrayViewVarHandle(int[].class,ByteOrder.LITTLE_ENDIAN);
    /** One immutable 112-byte BLOCK payload plus detached optional numeric metadata; no BakedQuad/vector reference. */
    public static final class Quad {
        private final int ordinal;private final Context context;
        /** The data of several faces; the one of this face starts at {@code start}. */
        private final byte[] block28;private final int start;private final float[] normals;
        private final int normalMask;private final OptionalInt overlayCoords;private final Optional<TerrainLightingSnapshot> lightingInputs;
        private Quad(int ordinal,Context context,byte[] block28,int start,float[] normals,int normalMask,OptionalInt overlayCoords,Optional<TerrainLightingSnapshot> lightingInputs){
            this.ordinal=ordinal;this.context=context;this.block28=block28;this.start=start;this.normals=normals;this.normalMask=normalMask;this.overlayCoords=overlayCoords;this.lightingInputs=lightingInputs;
        }
        public int ordinal(){return ordinal;}
        public Context context(){return context;}
        public OptionalInt overlayCoords(){return overlayCoords;}
        public Optional<TerrainLightingSnapshot> lightingInputs(){return lightingInputs;}
        public int normalMask(){return normalMask;}
        public byte[] block28(){return Arrays.copyOfRange(block28,start,start+QUAD_BYTES);}
        public ByteBuffer block28View(){return ByteBuffer.wrap(block28,start,QUAD_BYTES).slice().asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);}
        public Vertex vertex(int index){
            Objects.checkIndex(index,4);int at=start+index*BLOCK_STRIDE;var b=block28;
            int argb=((b[at+15]&255)<<24)|((b[at+12]&255)<<16)|((b[at+13]&255)<<8)|(b[at+14]&255);
            Optional<Normal> normal=(normalMask&(1<<index))==0?Optional.empty():Optional.of(new Normal(normals[index*3],normals[index*3+1],normals[index*3+2]));
            return new Vertex(real(at),real(at+4),real(at+8),real(at+16),real(at+20),argb,(int)WORDS.get(b,at+24),normal);
        }
        void corners(TerrainReferenceInputs.Work into){
            for(int i=0,at=start;i<4;i++,at+=BLOCK_STRIDE)into.corner(i,real(at),real(at+4),real(at+8),real(at+16),real(at+20));
        }
        private float real(int at){return Float.intBitsToFloat((int)WORDS.get(block28,at));}
    }
    /** Charged bytes conservatively account for copied payload/metadata, not an exact JVM heap-size measurement. */
    public record Limits(int maxGenerations,int maxQuads,long maxChargedBytes) {
        public Limits {if(maxGenerations<1||maxGenerations>65536||maxQuads<1||maxQuads>1_000_000||maxChargedBytes<GENERATION_CHARGE)throw new IllegalArgumentException("Invalid bounded capture arena limits");}
    }
    public record Usage(int generations,int quads,long chargedBytes,long peakChargedBytes,long waits){}
    private record GenerationIdentity(long worldEpoch,long generation){}
    private static final class Lease {
        final Generation generation;int quads;long bytes=GENERATION_CHARGE;boolean released;
        Lease(Generation generation){this.generation=generation;}
    }
    /** Shared across section workers. A builder's lease transfers to exactly one packet, which may close on any thread. */
    public static final class Arena {
        /** Oldest first. */
        private final Map<Generation,Lease> leases=new LinkedHashMap<>();
        private final Limits limits;private final boolean transientPackets;private final Set<GenerationIdentity> identities=new HashSet<>();private int quads;private long bytes,peak,waits;
        /** Chunks of closed packets for the next ones; only with transient packets, whose faces nobody keeps. */
        private static final int CHUNK_QUADS=64,FREE_CHUNKS=1024;
        private final ArrayDeque<byte[]> free=new ArrayDeque<>();
        private synchronized byte[] chunk(){var known=free.poll();return known!=null?known:new byte[CHUNK_QUADS*QUAD_BYTES];}
        private synchronized void recycle(List<byte[]> chunks){if(transientPackets)for(var chunk:chunks)if(free.size()<FREE_CHUNKS)free.push(chunk);chunks.clear();}
        public Arena(Limits limits){this(limits,false);}
        /**
         * @param transientPackets every worker closes its packet before it begins the next, so a full arena drains by itself:
         *     workers then wait for room instead of failing, all but the oldest, which may exceed the byte limit. The arena
         *     therefore never holds more than its limit and one section.
         */
        public Arena(Limits limits,boolean transientPackets){this.limits=Objects.requireNonNull(limits);this.transientPackets=transientPackets;}
        public Limits limits(){return limits;}
        public synchronized Usage usage(){return new Usage(leases.size(),quads,bytes,peak,waits);}
        public synchronized Builder begin(Generation generation){
            Objects.requireNonNull(generation);
            var identity=new GenerationIdentity(generation.worldEpoch(),generation.generation());
            if(identities.contains(identity))throw new IllegalArgumentException("Duplicate active terrain generation identity");
            while(leases.size()>=limits.maxGenerations()||GENERATION_CHARGE>limits.maxChargedBytes()-bytes){
                if(!transientPackets||leases.isEmpty())throw new IllegalStateException("Terrain capture arena generation/byte budget exhausted");
                awaitRelease();
            }
            var lease=new Lease(generation);leases.put(generation,lease);identities.add(identity);bytes+=GENERATION_CHARGE;return new Builder(this,lease);
        }
        private synchronized void reserve(Lease lease,long charge){
            if(lease.released||leases.get(lease.generation)!=lease)throw new IllegalStateException("Released terrain capture lease");
            while(quads>=limits.maxQuads()||charge>limits.maxChargedBytes()-bytes){
                if(!transientPackets||lease.quads>=limits.maxQuads())throw new IllegalStateException("Terrain capture arena quad/charged-byte budget exhausted: "+usage()+", this section "+lease.quads+" quads, "+lease.bytes+" bytes");
                if(leases.values().iterator().next()==lease)break;
                awaitRelease();
            }
            quads++;bytes+=charge;lease.quads++;lease.bytes+=charge;peak=Math.max(peak,bytes);
        }
        private void awaitRelease(){
            waits++;
            try{wait();}
            catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("Interrupted while waiting for room in the terrain capture arena",interrupted);}
        }
        private synchronized void undo(Lease lease,long charge){quads--;bytes-=charge;lease.quads--;lease.bytes-=charge;}
        private synchronized void release(Lease lease){
            if(lease.released)return;lease.released=true;leases.remove(lease.generation);identities.remove(new GenerationIdentity(lease.generation.worldEpoch(),lease.generation.generation()));quads-=lease.quads;bytes-=lease.bytes;notifyAll();
        }
    }
    public static final class Builder implements AutoCloseable {
        private final Arena arena;private final Lease lease;private final Thread owner=Thread.currentThread();
        /** The packet takes these over, so nothing is copied. */
        private static final int USUAL_QUADS=512;
        private final ArrayList<Quad> quads=new ArrayList<>(USUAL_QUADS);private final Map<Layer,List<Quad>> layers=new EnumMap<>(Layer.class);private final List<byte[]> chunks=new ArrayList<>();
        private boolean finished,cancelled;private GameTerrainLightSamples.Field chargedLight;
        /** Most faces have one of a few sets of normals and then share the array, which nobody changes. */
        private final float[] normals=new float[12];private final float[][] knownNormals=new float[8][];private int nextNormals;
        private State chargedState;private long stateCharge;
        private Builder(Arena arena,Lease lease){this.arena=arena;this.lease=lease;}
        public Generation generation(){return lease.generation;}
        /** Positions are already emitted; fluid signed zero/float bits are not changed by adding a synthetic offset. */
        public void append(Context context,QuadSource source){append(context,0,0,0,source,false);}
        /** Uses float addition in the same local+offset order as 26.3 VertexConsumer.putBlockBakedQuad. */
        public void appendTranslated(Context context,float offsetX,float offsetY,float offsetZ,QuadSource source){append(context,offsetX,offsetY,offsetZ,source,true);}
        private void append(Context context,float offsetX,float offsetY,float offsetZ,QuadSource source,boolean translate){
            open();Objects.requireNonNull(context);Objects.requireNonNull(source);finite(offsetX,offsetY,offsetZ);
            var g=lease.generation;
            if(Math.floorDiv(context.blockX(),16)!=g.sectionX()||Math.floorDiv(context.blockY(),16)!=g.sectionY()||Math.floorDiv(context.blockZ(),16)!=g.sectionZ())throw new IllegalArgumentException("Actual block position belongs to another section generation");
            var lighting=Objects.requireNonNull(source.lightingInputs());
            // The faces of a block follow each other and share one copy of the light around it.
            var blockLight=lighting.map(TerrainLightingSnapshot::neighborhood).orElse(chargedLight);
            if(context.blockState()!=chargedState){chargedState=context.blockState();stateCharge=stateBytes(chargedState);}
            long charge=chargedBytes(context,stateCharge,context.materialState()==chargedState?stateCharge:stateBytes(context.materialState()))+(lighting.isPresent()?TerrainLightingSnapshot.FACE_CHARGED_BYTES:0)+(blockLight==chargedLight?0:TerrainLightingSnapshot.NEIGHBORHOOD_CHARGED_BYTES);
            arena.reserve(lease,charge);boolean appended=false;
            try{
                int place=quads.size()%Arena.CHUNK_QUADS*QUAD_BYTES,mask=0;
                if(quads.size()/Arena.CHUNK_QUADS==chunks.size())chunks.add(arena.chunk());
                byte[] packed=chunks.getLast();
                OptionalInt overlay=Objects.requireNonNull(source.overlayCoords());
                for(int i=0;i<4;i++){
                    float x=source.x(i),y=source.y(i),z=source.z(i);if(translate){x=x+offsetX;y=y+offsetY;z=z+offsetZ;}
                    long uv=source.packedUv(i);float u=Float.intBitsToFloat((int)(uv>>>32)),v=Float.intBitsToFloat((int)uv);finite(x,y,z,u,v);
                    int color=source.argb(i),light=source.emittedLight(i);
                    int at=place+i*BLOCK_STRIDE;
                    put(packed,at,x);put(packed,at+4,y);put(packed,at+8,z);
                    packed[at+12]=(byte)(color>>>16);packed[at+13]=(byte)(color>>>8);packed[at+14]=(byte)color;packed[at+15]=(byte)(color>>>24);
                    put(packed,at+16,u);put(packed,at+20,v);WORDS.set(packed,at+24,light);
                    if(source.hasNormal(i)){float nx=source.normalX(i),ny=source.normalY(i),nz=source.normalZ(i);finite(nx,ny,nz);normals[i*3]=nx;normals[i*3+1]=ny;normals[i*3+2]=nz;mask|=1<<i;}
                    else normals[i*3]=normals[i*3+1]=normals[i*3+2]=0;
                }
                var quad=new Quad(quads.size(),context,packed,place,sharedNormals(),mask,overlay,lighting);
                quads.add(quad);layers.computeIfAbsent(context.effectiveLayer(),unused->new ArrayList<>(USUAL_QUADS)).add(quad);appended=true;chargedLight=blockLight;
            }finally{if(!appended)arena.undo(lease,charge);}
        }
        private float[] sharedNormals(){
            for(var known:knownNormals)if(known!=null&&Arrays.equals(normals,known))return known;
            var added=knownNormals[nextNormals]=normals.clone();nextNormals=(nextNormals+1)%knownNormals.length;return added;
        }
        public Packet finish(){
            open();finished=true;return new Packet(arena,lease,quads,layers,chunks);
        }
        private static void put(byte[] target,int at,float value){WORDS.set(target,at,Float.floatToRawIntBits(value));}
        public void cancel(){confined();if(finished||cancelled)return;cancelled=true;quads.clear();arena.recycle(chunks);arena.release(lease);}
        @Override public void close(){cancel();}
        private void confined(){if(Thread.currentThread()!=owner)throw new IllegalStateException("Terrain capture builder is confined to its section worker");}
        private void open(){confined();if(finished||cancelled)throw new IllegalStateException("Terrain capture builder is already finished/cancelled");}
    }
    /** A closed packet no longer owns an arena reservation, and the data of its faces may belong to another one. */
    public static final class Packet implements AutoCloseable {
        private final Arena arena;private final Lease lease;private List<Quad> quads;private Map<Layer,List<Quad>> layers;private final List<byte[]> chunks;private boolean closed;
        private Packet(Arena arena,Lease lease,List<Quad> source,Map<Layer,List<Quad>> byLayer,List<byte[]> chunks){
            this.arena=arena;this.lease=lease;this.chunks=chunks;quads=Collections.unmodifiableList(source);var map=new EnumMap<Layer,List<Quad>>(Layer.class);
            for(var layer:Layer.values())map.put(layer,Collections.unmodifiableList(byLayer.getOrDefault(layer,List.of())));layers=Collections.unmodifiableMap(map);
        }
        public Generation generation(){return lease.generation;}
        public synchronized boolean closed(){return closed;}
        public synchronized List<Quad> quads(){open();return quads;}
        public synchronized List<Quad> quads(Layer layer){open();return layers.get(Objects.requireNonNull(layer));}
        public byte[] block28(Layer layer){var stable=quads(layer);var result=new byte[Math.multiplyExact(stable.size(),QUAD_BYTES)];int offset=0;for(var q:stable){System.arraycopy(q.block28,q.start,result,offset,QUAD_BYTES);offset+=QUAD_BYTES;}return result;}
        /**
         * Actual pre-sort layer vertex bytes only. Absolute reads preserve the supplied position, limit and byte order.
         * @param rounding how far a coordinate of the game may be from the exact one kept here
         */
        public int verifyBlock28(Layer layer,ByteBuffer actual,float rounding){
            Objects.requireNonNull(actual);var stable=quads(layer);int expected=Math.multiplyExact(stable.size(),QUAD_BYTES);
            if(actual.remaining()!=expected)throw new IllegalArgumentException("Original terrain layer BLOCK28 byte extent differs from captured emitted quads");
            int at=actual.position(),ordinal=0;
            for(var quad:stable){for(int i=0;i<QUAD_BYTES;i++){if(actual.get(at+i)!=quad.block28[quad.start+i]&&!rounded(quad,i,actual,at,rounding))throw new IllegalArgumentException("Original BLOCK28 differs at layer quad "+ordinal+" global emission "+quad.ordinal()+" byte "+i);}at+=QUAD_BYTES;ordinal++;}
            return expected;
        }
        private static boolean rounded(Quad quad,int i,ByteBuffer actual,int at,float rounding){
            if(rounding==0||i%(QUAD_BYTES/4)>=12)return false;
            int first=i&~3,kept=quad.start+first;at+=first;var own=quad.block28;
            float exact=coordinate(own[kept],own[kept+1],own[kept+2],own[kept+3]),game=coordinate(actual.get(at),actual.get(at+1),actual.get(at+2),actual.get(at+3));
            return Math.abs(exact-game)<=rounding;
        }
        private static float coordinate(byte a,byte b,byte c,byte d){return Float.intBitsToFloat(a&255|(b&255)<<8|(c&255)<<16|d<<24);}
        @Override public synchronized void close(){if(closed)return;closed=true;quads=List.of();layers=Map.of();arena.recycle(chunks);arena.release(lease);}
        private void open(){if(closed)throw new IllegalStateException("Terrain capture packet has released ownership");}
    }
    public static long packUv(float u,float v){finite(u,v);return ((long)Float.floatToRawIntBits(u)<<32)|Integer.toUnsignedLong(Float.floatToRawIntBits(v));}
    public static long chargedBytes(Context context){return chargedBytes(context,stateBytes(context.blockState()),stateBytes(context.materialState()));}
    private static long chargedBytes(Context context,long blockState,long materialState){
        long charge=QUAD_BASE_CHARGE+blockState+materialState;
        if(context.fluidState().isPresent())charge+=stateBytes(context.fluidState().get());
        if(context.sprite().isPresent()){var s=context.sprite().get();charge+=256+stringBytes(s.atlasId())+stringBytes(s.spriteId());}
        if(context.face().isPresent())charge+=stringBytes(context.face().get());if(context.shadeDirectionOverride().isPresent())charge+=stringBytes(context.shadeDirectionOverride().get());return charge;
    }
    private static long stateBytes(State state){long n=192+stringBytes(state.registryId());for(var entry:state.properties().entrySet())n+=96+stringBytes(entry.getKey())+stringBytes(entry.getValue());return n;}
    private static long stringBytes(String text){return 64+2L*text.length();}
    private static String text(String value){Objects.requireNonNull(value);if(value.isBlank()||value.length()>256||value.indexOf('\0')>=0)throw new IllegalArgumentException("Invalid bounded terrain context text");return value;}
    private static void finite(float x,float y,float z){if(!Float.isFinite(x)||!Float.isFinite(y)||!Float.isFinite(z))throw new IllegalArgumentException("Nonfinite emitted terrain input");}
    private static void finite(float x,float y,float z,float u,float v){finite(x,y,z);finite(u,v,0);}
    private static void finite(float... values){for(float value:values)if(!Float.isFinite(value))throw new IllegalArgumentException("Nonfinite emitted terrain input");}
    private TerrainMeshInputs(){}
}
