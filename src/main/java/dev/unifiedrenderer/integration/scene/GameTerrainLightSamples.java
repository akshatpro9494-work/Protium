package dev.unifiedrenderer.integration.scene;

import dev.unifiedrenderer.game.WorldState;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;

/**
 * Detached raw neighborhood inputs for an independently implemented terrain lighting path.
 * Captures no interpolated vanilla AO or vertex colors and does not evaluate Sodium AO. No world,
 * block-state, mutable position, light-engine or model reference escapes the capture call.
 */
public final class GameTerrainLightSamples {
    public record Origin(int x,int y,int z) {
        public Origin {
            // Every offset in the complete neighborhood must remain representable without wrapping.
            if(x==Integer.MIN_VALUE||x==Integer.MAX_VALUE||y==Integer.MIN_VALUE||y==Integer.MAX_VALUE
                    ||z==Integer.MIN_VALUE||z==Integer.MAX_VALUE)
                throw new IllegalArgumentException("Terrain light neighborhood origin overflows an integer offset");
        }
    }
    /** Direction values are captured from this view's actual cardinal lighting, including UP. */
    public record CardinalBrightness(float down,float up,float north,float south,float west,float east) {
        public CardinalBrightness {finite(down,up,north,south,west,east);}
        public float byFace(Direction direction){
            return switch(Objects.requireNonNull(direction,"direction")){
                case DOWN->down;case UP->up;case NORTH->north;case SOUTH->south;case WEST->west;case EAST->east;
            };
        }
    }
    /**
     * All values are raw actual queries. rawBlock/skyBrightness are retained separately because
     * the inspected reference's emissive branch bypasses getLightCoords' full-bright result.
     * Flags remain independent; no guessed relationship or already-computed AO is substituted.
     * The neighborhoods of a section share their samples, so a sample does not know its offset in any of them.
     */
    public static final class Sample {
        private final float shadeBrightness;
        private final boolean lightPermeable,solidRender,collisionFullBlock,emissiveRendering;
        private final int lightEmission,lightCoords,rawBlockBrightness,rawSkyBrightness;
        /** Of the strength it was last asked for; a section only ever uses one. */
        private TerrainLightInterpolation.Cell cell;private float cellStrength;
        public Sample(float shadeBrightness,boolean lightPermeable,boolean solidRender,boolean collisionFullBlock,boolean emissiveRendering,
                      int lightEmission,int lightCoords,int rawBlockBrightness,int rawSkyBrightness){
            finite(shadeBrightness);
            if(lightEmission<0||lightEmission>15||rawBlockBrightness<0||rawBlockBrightness>15
                    ||rawSkyBrightness<0||rawSkyBrightness>15)
                throw new IllegalArgumentException("Actual terrain brightness/emission is outside its native range");
            this.shadeBrightness=shadeBrightness;this.lightPermeable=lightPermeable;this.solidRender=solidRender;this.collisionFullBlock=collisionFullBlock;
            this.emissiveRendering=emissiveRendering;this.lightEmission=lightEmission;this.lightCoords=lightCoords;
            this.rawBlockBrightness=rawBlockBrightness;this.rawSkyBrightness=rawSkyBrightness;
        }
        public float shadeBrightness(){return shadeBrightness;}
        public boolean lightPermeable(){return lightPermeable;}
        public boolean solidRender(){return solidRender;}
        public boolean collisionFullBlock(){return collisionFullBlock;}
        public boolean emissiveRendering(){return emissiveRendering;}
        public int lightEmission(){return lightEmission;}
        public int lightCoords(){return lightCoords;}
        public int rawBlockBrightness(){return rawBlockBrightness;}
        public int rawSkyBrightness(){return rawSkyBrightness;}
        /** What the lighting reads of this sample. Only for the thread that compiles the section. */
        TerrainLightInterpolation.Cell cell(float strength){
            if(cell==null||cellStrength!=strength){cell=TerrainLightInterpolation.cell(this,strength);cellStrength=strength;}
            return cell;
        }
    }
    /** Canonical sample order is Y outermost, then Z, with X varying fastest; center index13. */
    public static final class Field {
        private final Origin origin;private final Sample[] samples;private final CardinalBrightness cardinalBrightness;
        public Field(Origin origin,List<Sample> samples,CardinalBrightness cardinalBrightness){this(origin,samples.toArray(Sample[]::new),cardinalBrightness);}
        /** Takes the array over. */
        private Field(Origin origin,Sample[] samples,CardinalBrightness cardinalBrightness){
            this.origin=Objects.requireNonNull(origin,"origin");this.samples=samples;this.cardinalBrightness=Objects.requireNonNull(cardinalBrightness,"actual cardinal brightness");
            if(samples.length!=27)throw new IllegalArgumentException("A complete actual3x3x3 light neighborhood is required");
            for(var sample:samples)Objects.requireNonNull(sample,"actual neighbor sample");
        }
        public Origin origin(){return origin;}
        public CardinalBrightness cardinalBrightness(){return cardinalBrightness;}
        public List<Sample> samples(){return List.of(samples);}
        public Sample sample(int dx,int dy,int dz){return samples[index(dx,dy,dz)];}
        public Sample center(){return samples[13];}
    }
    private GameTerrainLightSamples(){}

    /**
     * The light and biome colors of one section and the blocks around it. Neighboring blocks need mostly the same positions,
     * so each is read once. Belongs to one compile on one thread, while its block/light view is live; the next one on that
     * thread takes over its tables.
     */
    static final class Section {
        private static final int SIZE=18;
        private final BlockAndTintGetter world;private final int minX,minY,minZ;
        private static final ThreadLocal<Tables> TABLES=ThreadLocal.withInitial(Tables::new);
        private static final class Tables{
            final Sample[] samples=new Sample[SIZE*SIZE*SIZE];
            final EnumMap<LegacyTerrainLighting.Provider,Integer[]> biomes=new EnumMap<>(LegacyTerrainLighting.Provider.class);
            /** Counts the sections. Not the section itself, which would keep its world. */
            int turn;
            Tables lend(){
                turn++;Arrays.fill(samples,null);biomes.values().forEach(colors->Arrays.fill(colors,null));return this;
            }
        }
        private final Tables tables;private final Sample[] samples;private final int turn;
        private final BlockPos.MutableBlockPos position=new BlockPos.MutableBlockPos();
        private final CardinalBrightness cardinal;

        /** @param inside any block of the section */
        Section(BlockAndTintGetter world,BlockPos inside){
            this.world=Objects.requireNonNull(world,"actual scoped block/light view");
            tables=TABLES.get().lend();samples=tables.samples;turn=tables.turn;
            minX=(inside.getX()&~15)-1;minY=(inside.getY()&~15)-1;minZ=(inside.getZ()&~15)-1;
            var lighting=Objects.requireNonNull(world.cardinalLighting(),"actual dimension cardinal lighting");
            cardinal=new CardinalBrightness(lighting.byFace(Direction.DOWN),lighting.byFace(Direction.UP),
                    lighting.byFace(Direction.NORTH),lighting.byFace(Direction.SOUTH),lighting.byFace(Direction.WEST),lighting.byFace(Direction.EAST));
        }

        boolean holds(BlockAndTintGetter world,BlockPos block){
            return this.world==world&&(block.getX()&~15)==minX+1&&(block.getY()&~15)==minY+1&&(block.getZ()&~15)==minZ+1;
        }

        /**
         * actualBlock must be the actual source block at actualPos, independently from a model part's material-state override.
         * Failure publishes no partial field and supplies no fallback sample.
         */
        Field around(BlockPos actualPos,BlockState actualBlock){
            Objects.requireNonNull(actualBlock,"actual source block state");
            if(!holds(world,actualPos))throw new IllegalArgumentException("Block belongs to another section's light");
            if(tables.turn!=turn)throw new IllegalStateException("Another section has taken over the tables of this one");
            Origin origin=new Origin(actualPos.getX(),actualPos.getY(),actualPos.getZ());
            if(world.getBlockState(actualPos)!=actualBlock)
                throw new IllegalArgumentException("Terrain neighborhood source block differs from its actual scoped world view");
            var around=new Sample[27];int next=0;
            for(int dy=-1;dy<=1;dy++)for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++)
                around[next++]=sample(origin.x()+dx,origin.y()+dy,origin.z()+dz);
            return new Field(origin,around,cardinal);
        }

        private Sample sample(int x,int y,int z){
            int at=at(x,y,z);var known=samples[at];if(known!=null)return known;
            position.set(x,y,z);
            BlockState state=Objects.requireNonNull(world.getBlockState(position),"actual neighbor block state");
            float shade=state.getShadeBrightness(world,position);
            boolean permeable=WorldState.letsLightThrough(state),solid=state.isSolidRender();
            boolean full=state.isCollisionShapeFullBlock(world,position),emissive=state.emissiveRendering();
            // The installed Fabric PlatformBlockAccess.getLightEmission directly calls this26.3 method.
            int emission=state.getLightEmission();
            int lightCoords=LightCoordsUtil.getLightCoords(LightCoordsUtil.BrightnessGetter.DEFAULT,world,state,position);
            int block=world.getBrightness(LightLayer.BLOCK,position),sky=world.getBrightness(LightLayer.SKY,position);
            return samples[at]=new Sample(shade,permeable,solid,full,emissive,emission,lightCoords,block,sky);
        }

        /** Models may reach further than the blocks around the section; those few points are read each time. */
        Integer biome(LegacyTerrainLighting.Provider provider,int x,int y,int z){
            if(x<minX||y<minY||z<minZ||x>=minX+SIZE||y>=minY+SIZE||z>=minZ+SIZE)
                return TerrainLightingSnapshot.color(world,new BlockPos(x,y,z),provider);
            var colors=tables.biomes.computeIfAbsent(provider,unused->new Integer[SIZE*SIZE*SIZE]);
            int at=at(x,y,z);var known=colors[at];
            // The game may keep the position it is asked for, so it gets one of its own.
            return known!=null?known:(colors[at]=TerrainLightingSnapshot.color(world,new BlockPos(x,y,z),provider));
        }

        private int at(int x,int y,int z){return ((y-minY)*SIZE+(z-minZ))*SIZE+(x-minX);}
    }
    static int index(int dx,int dy,int dz){offset(dx);offset(dy);offset(dz);return ((dy+1)*3+(dz+1))*3+(dx+1);}
    private static void offset(int value){if(value<-1||value>1)throw new IllegalArgumentException("Terrain light offset exceeds the captured neighborhood");}
    private static void finite(float value){if(!Float.isFinite(value))throw new IllegalArgumentException("Actual terrain shade/cardinal sample is unavailable");}
    private static void finite(float... values){for(float value:values)if(!Float.isFinite(value))throw new IllegalArgumentException("Actual terrain shade/cardinal sample is unavailable");}
}
