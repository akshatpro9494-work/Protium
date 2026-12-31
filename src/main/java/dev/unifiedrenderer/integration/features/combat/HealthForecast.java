package dev.unifiedrenderer.integration.features.combat;

import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.util.Mth;
import net.minecraft.world.Difficulty;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodConstants;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.LingeringPotionItem;
import net.minecraft.world.item.consume_effects.ApplyStatusEffectsConsumeEffect;
import net.minecraft.world.level.block.WitherRoseBlock;

import java.util.ArrayList;
import java.util.List;

/**
 * What hunger, effects and an item do to a player's health, in points, from the data of the items and effects themselves.
 * Healing counts what is possible for somebody who stays hurt; harm is that on a player without protection.
 *
 * @param absorption yellow hearts, which are no healing
 * @param perSecond harm that goes on as long as the player stays there
 * @param chance how likely the effects of the item are
 */
public record HealthForecast(float healing, float harm, float absorption, float perSecond, float chance) {
    private static final int HURT_AGAIN = 10, LONGEST = 24_000;
    /** A lingering cloud gives half of what works at once. */
    private static final float CLOUD = .5f;

    public boolean nothing() { return healing <= 0 && harm <= 0 && absorption <= 0; }

    /** From hunger and the effects that the player has. */
    public static HealthForecast now(Player player) {
        float healing = ticks(player.getEffect(MobEffects.REGENERATION), false);
        healing += player.level().getDifficulty() == Difficulty.PEACEFUL ? Float.POSITIVE_INFINITY : Hunger.healing(hunger(player));
        float poison = Math.min(ticks(player.getEffect(MobEffects.POISON), true), Mth.ceil(player.getHealth() - 1));
        return new HealthForecast(healing, poison + ticks(player.getEffect(MobEffects.WITHER), true), 0, 0, 1);
    }

    /** What the item would add to that. */
    public static HealthForecast of(ItemStack stack, Player player) {
        if (stack.getItem() instanceof BlockItem block && block.getBlock() instanceof WitherRoseBlock rose)
            return new HealthForecast(0, ticks(rose.getBeeInteractionEffect(), true), 0, 20f / HURT_AGAIN, 1);
        var effects = new ArrayList<MobEffectInstance>();
        float chance = effects(stack, effects);
        // A bucket with a fish has the food in it, but nobody can eat it.
        var food = stack.has(DataComponents.CONSUMABLE) ? stack.get(DataComponents.FOOD) : null;
        if (effects.isEmpty() && food == null) return new HealthForecast(0, 0, 0, 0, 1);

        float healing = 0, harm = 0, absorption = 0, atOnce = stack.getItem() instanceof LingeringPotionItem ? CLOUD : 1;
        var before = hunger(player);
        var after = food == null ? before : before.eat(food.nutrition(), food.saturation());
        for (var effect : effects) {
            var kind = effect.getEffect();
            int level = effect.getAmplifier();
            if (kind.is(MobEffects.INSTANT_HEALTH)) healing += Math.max(4 << level, 0) * atOnce;
            else if (kind.is(MobEffects.INSTANT_DAMAGE)) harm += (6 << level) * atOnce;
            else if (kind.is(MobEffects.REGENERATION)) healing += added(player, effect, false);
            else if (kind.is(MobEffects.POISON)) harm += Math.min(ticks(effect, true), player.getMaxHealth() - 1);
            else if (kind.is(MobEffects.WITHER)) harm += ticks(effect, true);
            else if (kind.is(MobEffects.ABSORPTION)) absorption += absorption(kind, level);
            else if (kind.is(MobEffects.SATURATION)) for (int i = 0; i < Math.min(effect.getDuration(), 20); i++) after = after.eat(level + 1, FoodConstants.saturationByModifier(level + 1, 1));
            else if (kind.is(MobEffects.HUNGER) && chance >= .5f && !effect.isInfiniteDuration()) after = after.tire(.005f * (level + 1) * effect.getDuration());
        }
        if (after != before && player.level().getDifficulty() != Difficulty.PEACEFUL) healing += Math.max(Hunger.healing(after) - Hunger.healing(before), 0);
        return new HealthForecast(healing, harm, absorption, 0, chance);
    }

    private static Hunger.State hunger(Player player) {
        var food = player.getFoodData();
        return new Hunger.State(food.getFoodLevel(), food.getSaturationLevel(), 0);
    }

    /** All effects that the item gives, as long as it gives them. Returns how likely that is. */
    private static float effects(ItemStack stack, List<MobEffectInstance> effects) {
        float chance = 1;
        var consumed = stack.get(DataComponents.CONSUMABLE);
        if (consumed != null) for (var each : consumed.onConsumeEffects()) if (each instanceof ApplyStatusEffectsConsumeEffect applied) {
            effects.addAll(applied.effects());
            chance = Math.min(chance, applied.probability());
        }
        var potion = stack.get(DataComponents.POTION_CONTENTS);
        if (potion != null) potion.forEachEffect(effects::add, stack.getOrDefault(DataComponents.POTION_DURATION_SCALE, 1f));
        var stew = stack.get(DataComponents.SUSPICIOUS_STEW_EFFECTS);
        if (stew != null) for (var each : stew.effects()) effects.add(each.createEffectInstance());
        return chance;
    }

    /** An effect of the same kind that the player already has goes on, is replaced or comes back afterwards, as the game decides. */
    private static float added(Player player, MobEffectInstance effect, boolean hurts) {
        var active = player.getEffect(effect.getEffect());
        if (active == null) return ticks(effect, hurts);
        var both = new MobEffectInstance(active);
        both.update(effect);
        return Math.max(ticks(both, hurts) - ticks(active, hurts), 0);
    }

    /** How often an effect does something until it ends: one point each time. */
    private static float ticks(MobEffectInstance effect, boolean hurts) {
        if (effect == null) return 0;
        if (effect.isInfiniteDuration()) return Float.POSITIVE_INFINITY;
        var left = new MobEffectInstance(effect);
        int count = 0, last = -HURT_AGAIN;
        for (int tick = 0; left.getDuration() > 0; tick++) {
            if (tick >= LONGEST) return Float.POSITIVE_INFINITY;
            // Somebody who was just hurt cannot be hurt again at once.
            if (left.getEffect().value().shouldApplyEffectTickThisTick(left.getDuration(), left.getAmplifier()) && (!hurts || tick - last >= HURT_AGAIN)) {
                count++;
                last = tick;
            }
            left.tickClient();
        }
        return count;
    }

    private static float absorption(Holder<MobEffect> kind, int level) {
        float[] most = {0};
        kind.value().createModifiers(level, (attribute, modifier) -> { if (attribute.is(Attributes.MAX_ABSORPTION)) most[0] += (float) modifier.amount(); });
        return most[0];
    }
}
