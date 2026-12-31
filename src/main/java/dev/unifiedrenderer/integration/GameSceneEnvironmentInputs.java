package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.WorldState;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.scene.SelectedFeatureIds;
import dev.unifiedrenderer.shader.runtime.ShaderEnvironment;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static dev.unifiedrenderer.compiler.UniformBlockWriter.bools;
import static dev.unifiedrenderer.compiler.UniformBlockWriter.floats;
import static dev.unifiedrenderer.compiler.UniformBlockWriter.ints;

/** What the game itself answers to the uniforms about the world, the player and the camera, as Iris 1.11.7 answers them. */
final class GameSceneEnvironmentInputs {
    private static final boolean REQUESTED = RenderMode.feature("unifiedrenderer.sceneEnvironmentInputsProbe");
    /** Biome numbers by path; the packs compare them with macros made from the same list. */
    private static final Map<String, Integer> BIOMES = new HashMap<>();
    /** The first tag that holds decides the category; a biome with none of them counts as plains. */
    private static final Map<TagKey<Biome>, Integer> CATEGORIES = new LinkedHashMap<>();
    private static final int PLAINS = ShaderEnvironment.biomeCategory("PLAINS");
    static {
        List<String> biomes = GameShaderEnvironment.biomes();
        for (int i = 0; i < biomes.size(); i++) BIOMES.put(biomes.get(i), i);
        category(BiomeTags.WITHOUT_WANDERING_TRADER_SPAWNS, "NONE");
        category(BiomeTags.HAS_VILLAGE_SNOWY, "ICY");
        category(BiomeTags.IS_HILL, "EXTREME_HILLS");
        category(BiomeTags.IS_TAIGA, "TAIGA");
        category(BiomeTags.IS_OCEAN, "OCEAN");
        category(BiomeTags.IS_JUNGLE, "JUNGLE");
        category(BiomeTags.IS_FOREST, "FOREST");
        category(BiomeTags.IS_BADLANDS, "MESA");
        category(BiomeTags.IS_NETHER, "NETHER");
        category(BiomeTags.IS_END, "THE_END");
        category(BiomeTags.IS_BEACH, "BEACH");
        category(BiomeTags.HAS_DESERT_PYRAMID, "DESERT");
        category(BiomeTags.IS_RIVER, "RIVER");
        category(BiomeTags.ALLOWS_SURFACE_SLIME_SPAWNS, "SWAMP");
        category(BiomeTags.WITHOUT_ZOMBIE_SIEGES, "MUSHROOM");
        category(BiomeTags.IS_MOUNTAIN, "MOUNTAIN");
    }
    private GameSceneEnvironmentInputs() {}
    static boolean requested() { return REQUESTED; }
    private static void category(TagKey<Biome> tag, String name) { CATEGORIES.put(tag, ShaderEnvironment.biomeCategory(name)); }

    static Map<String, UniformBlockWriter.Value> sample(Minecraft game, ClientLevel level, Camera camera, float partialTick,
                                                        SelectedFeatureIds ids, boolean oldHandLight) {
        var entity = Objects.requireNonNull(game.getCameraEntity(), "actual scene camera entity");
        var player = Objects.requireNonNull(game.player, "actual player for biome and held item uniforms");
        if (camera.entity() != entity || game.level != level || player.level() != level)
            throw new IllegalStateException("Scene environment owners differ from the rendered world");
        var values = new HashMap<String, UniformBlockWriter.Value>();

        var position = camera.position();
        values.put("eyeAltitude", floats((float) position.y));
        values.put("cameraPositionInt", ints((int) Math.floor(position.x), (int) Math.floor(position.y), (int) Math.floor(position.z)));
        values.put("relativeEyePosition", vector(position.subtract(entity.getEyePosition(partialTick))));
        values.put("playerLookVector", vector(entity instanceof LivingEntity living ? living.getViewVector(partialTick) : Vec3.ZERO));
        values.put("firstPersonCamera", bools(game.options.getCameraType().isFirstPerson()));
        var target = game.gameRenderer.mainRenderTarget();
        values.put("viewWidth", floats(target.width));
        values.put("viewHeight", floats(target.height));
        values.put("aspectRatio", floats((float) target.width / target.height));
        values.put("hideGUI", bools(game.gui.hud.isHidden()));

        var feet = player.blockPosition();
        var biome = level.getBiome(feet);
        CompanionValues.add(values, game, camera, partialTick, biome.unwrapKey().map(key -> key.identifier().getNamespace().equals("minecraft")).orElse(true));
        values.put("biome", ints(biome.unwrapKey().filter(key -> key.identifier().getNamespace().equals("minecraft"))
                .map(key -> BIOMES.get(key.identifier().getPath())).orElse(0)));
        values.put("biome_category", ints(category(biome)));
        values.put("biome_precipitation", ints(switch (biome.value().getPrecipitationAt(feet, level.getSeaLevel())) {
            case NONE -> 0;
            case RAIN -> 1;
            case SNOW -> 2;
        }));
        values.put("temperature", floats(biome.value().getBaseTemperature()));

        var eyes = BlockPos.containing(entity.getX(), entity.getEyeY(), entity.getZ());
        values.put("eyeBrightness", ints(level.getBrightness(LightLayer.BLOCK, eyes) * 16, level.getBrightness(LightLayer.SKY, eyes) * 16));
        values.put("isEyeInWater", ints(switch (WorldState.around(camera)) {
            case WATER -> 1;
            case LAVA -> player.isSpectator() ? 0 : 2;
            case POWDER_SNOW -> 3;
            case NONE, ATMOSPHERIC -> 0;
        }));
        float blindness = 0, darkness = 0;
        if (entity instanceof LivingEntity living) {
            var blind = living.getEffect(MobEffects.BLINDNESS);
            if (blind != null) blindness = blind.isInfiniteDuration() ? 1f : org.joml.Math.clamp(0f, 1f, blind.getDuration() / 20f);
            var dark = living.getEffect(MobEffects.DARKNESS);
            if (dark != null) darkness = dark.getBlendFactor(living, partialTick);
        }
        values.put("blindness", floats(blindness));
        values.put("darknessFactor", floats(darkness));

        var attributes = camera.attributeProbe();
        var sky = WorldState.sky(attributes, partialTick);
        values.put("skyColor", floats(sky.x(), sky.y(), sky.z()));
        values.put("moonPhase", ints(attributes.getValue(EnvironmentAttributes.MOON_PHASE, partialTick).index()));
        values.put("cloudHeight", floats(attributes.getValue(EnvironmentAttributes.CLOUD_HEIGHT, partialTick)));
        values.put("thunderStrength", floats(Math.max(0, Math.min(1, level.getThunderLevel(partialTick)))));
        var flash = level.endFlashState();
        values.put("endFlashIntensity", floats(flash == null ? 0 : flash.getIntensity(partialTick)));
        values.put("heavyFog", bools(game.gui.hud.getBossOverlay().shouldCreateWorldFog()));

        var main = player.getMainHandItem();
        var off = player.getOffhandItem();
        int mainLight = itemEmission(main), offLight = itemEmission(off);
        values.put("heldItemId", ints(itemId(main, ids)));
        values.put("heldItemId2", ints(itemId(off, ids)));
        values.put("heldBlockLightValue", ints(oldHandLight ? Math.max(mainLight, offLight) : mainLight));
        values.put("heldBlockLightValue2", ints(offLight));
        values.put("isRightHanded", bools(game.options.mainHand().get() == HumanoidArm.RIGHT));

        values.put("is_sneaking", bools(player.isCrouching()));
        values.put("is_sprinting", bools(player.isSprinting()));
        values.put("is_hurt", bools(player.hurtTime > 0));
        values.put("is_invisible", bools(player.isInvisible()));
        values.put("is_burning", bools(player.isOnFire()));
        values.put("is_on_ground", bools(player.onGround()));
        var mode = Objects.requireNonNull(game.gameMode, "actual game mode").getPlayerMode();
        values.put("isSpectator", bools(mode == net.minecraft.world.level.GameType.SPECTATOR));
        values.put("currentPlayerArmor", floats(mode.isSurvival() ? player.getArmorValue() / 50f : -1));
        return values;
    }

    private static int category(Holder<Biome> biome) {
        for (var entry : CATEGORIES.entrySet()) if (biome.is(entry.getKey())) return entry.getValue();
        return PLAINS;
    }

    private static UniformBlockWriter.Value vector(Vec3 value) { return floats((float) value.x, (float) value.y, (float) value.z); }

    private static int itemId(ItemStack stack, SelectedFeatureIds ids) {
        var model = stack.get(DataComponents.ITEM_MODEL);
        var key = model == null ? BuiltInRegistries.ITEM.getKey(stack.getItem()) : model;
        return ids.item(key.toString());
    }

    private static int itemEmission(ItemStack stack) {
        if (!(stack.getItem() instanceof BlockItem item)) return 0;
        var state = item.getBlock().defaultBlockState();
        var properties = stack.get(DataComponents.BLOCK_STATE);
        return (properties == null ? state : properties.apply(state)).getLightEmission();
    }
}
