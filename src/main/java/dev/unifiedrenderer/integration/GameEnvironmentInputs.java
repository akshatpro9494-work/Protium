package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.WorldState;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.inputs.LegacyEnvironmentInputs;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import java.util.*;

/** Three actual frame-scoped legacy environment meanings. No clocks, smoothing or guessed pack expressions. */
public final class GameEnvironmentInputs {
    private GameEnvironmentInputs(){}
    public static Map<String,String> supportedTypes(){return Map.of("fogColor","vec3","nightVision","float","screenBrightness","float");}
    public record Raw(long frameSequence,long worldEpoch,float fogRed,float fogGreen,float fogBlue,float fogAlpha,
                      double gammaOption,float irisWorldPartialTick,boolean cameraIsLiving,boolean cameraHasNightVision,
                      Float cameraNightVisionScale,boolean playerPresent,boolean playerHasConduit,Float playerWaterVision){
        public Raw{
            if(frameSequence<=0||worldEpoch<=0)throw new IllegalArgumentException("Environment capture needs actual frame identity");
            for(float value:new float[]{fogRed,fogGreen,fogBlue,fogAlpha,irisWorldPartialTick})if(!Float.isFinite(value))throw new IllegalArgumentException("Nonfinite actual fog/partial tick");
            LegacyEnvironmentInputs.screenBrightness(gammaOption);
            if(cameraHasNightVision&&!cameraIsLiving)throw new IllegalArgumentException("Nonliving camera cannot have night vision");
            if((cameraIsLiving&&cameraHasNightVision)!=(cameraNightVisionScale!=null))throw new IllegalArgumentException("Active camera effect needs actual scale; absent effect must omit it");
            if(!playerPresent&&playerHasConduit)throw new IllegalArgumentException("Absent player cannot have conduit power");
            if((playerPresent&&playerHasConduit)!=(playerWaterVision!=null))throw new IllegalArgumentException("Active conduit needs actual water vision");
            if(cameraNightVisionScale!=null&&!Float.isFinite(cameraNightVisionScale)||playerWaterVision!=null&&!Float.isFinite(playerWaterVision))throw new IllegalArgumentException("Nonfinite actual vision sample");
        }
        /** Actual inspected Iris catches the missing NIGHT_VISION effect and returns zero BEFORE conduit fallback. */
        public boolean verifiedMissingCameraEffectBranch(){return cameraIsLiving&&!cameraHasNightVision;}
    }
    public static final class Frame {
        private final MinecraftFrameInputs.Snapshot snapshot;
        private final Raw raw;
        private final Map<String,UniformBlockWriter.Value> values;
        private Frame(MinecraftFrameInputs.Snapshot snapshot,Raw raw){this.snapshot=snapshot;this.raw=raw;values=resolve(raw);}
        public Raw raw(){return raw;}
        public Map<String,UniformBlockWriter.Value> valuesFor(MinecraftFrameInputs.Snapshot current){
            RenderSystem.assertOnRenderThread();
            if(snapshot!=current||!GameInputDispatch.isActive(current))throw new IllegalArgumentException("Environment values belong to another live frame");
            return values;
        }
    }
    /** Pure resolution of known captured branches. Exceptions or failed reads never become placeholder zero values. */
    static Map<String,UniformBlockWriter.Value> resolve(Raw raw){
        Objects.requireNonNull(raw);float vision;
        if(raw.verifiedMissingCameraEffectBranch())vision=0; // Known exact base-game null-effect branch of the inspected reference.
        else{
            var sample=new LegacyEnvironmentInputs.NightVisionSample(raw.cameraIsLiving(),raw.cameraNightVisionScale()==null?OptionalDouble.empty():OptionalDouble.of(raw.cameraNightVisionScale()),raw.playerPresent(),raw.playerHasConduit(),raw.playerWaterVision()==null?OptionalDouble.empty():OptionalDouble.of(raw.playerWaterVision()));
            vision=LegacyEnvironmentInputs.nightVision(sample);
        }
        return Map.of("fogColor",new LegacyEnvironmentInputs.FogColor(raw.fogRed(),raw.fogGreen(),raw.fogBlue()).value(),"nightVision",UniformBlockWriter.floats(vision),"screenBrightness",UniformBlockWriter.floats(LegacyEnvironmentInputs.screenBrightness(raw.gammaOption())));
    }
    /** Called in the existing world-input phase, using the same live frame/camera and detached raw data. */
    public static Frame capture(MinecraftFrameInputs.Snapshot snapshot){
        RenderSystem.assertOnRenderThread();Objects.requireNonNull(snapshot);
        GameInputDispatch.requireActive(snapshot);
        var minecraft=Minecraft.getInstance();var renderer=minecraft.gameRenderer;var game=renderer.gameRenderState();
        if(!WorldState.drawn(game)||minecraft.level==null)throw new IllegalStateException("Environment capture requires rendered world");
        var camera=game.levelRenderState.cameraRenderState;
        if(!camera.initialized||camera.pos.x!=snapshot.cameraX()||camera.pos.y!=snapshot.cameraY()||camera.pos.z!=snapshot.cameraZ())throw new IllegalStateException("Environment camera differs from captured frame");
        var entity=minecraft.getCameraEntity();if(renderer.mainCamera().entity()!=entity)throw new IllegalStateException("Extracted and current camera entity differ");
        var fog=Objects.requireNonNull(Objects.requireNonNull(camera.fogData,"actual fog data").color,"actual fog color");
        float tick=minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        boolean living=entity instanceof LivingEntity,hasVision=living&&((LivingEntity)entity).hasEffect(MobEffects.NIGHT_VISION);
        Float scale=hasVision?GameRenderer.nightVisionScale((LivingEntity)entity,tick):null;
        boolean player=minecraft.player!=null,conduit=player&&minecraft.player.hasEffect(MobEffects.CONDUIT_POWER);
        Float water=conduit?minecraft.player.getWaterVision():null;
        Raw raw=new Raw(snapshot.frameSequence(),snapshot.worldEpoch(),fog.x,fog.y,fog.z,fog.w,minecraft.options.gamma().get(),tick,living,hasVision,scale,player,conduit,water);
        return new Frame(snapshot,raw);
    }
}