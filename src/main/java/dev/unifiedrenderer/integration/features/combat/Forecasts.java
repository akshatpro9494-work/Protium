package dev.unifiedrenderer.integration.features.combat;

import dev.unifiedrenderer.settings.Settings;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.ItemStack;

/** What the bars show of the future. Looked up again five times a second, and at once when the player takes something else in the hand. */
final class Forecasts {
    private static final int EVERY = 4;

    private int next, seen = -1;
    private Player of;
    private ItemStack main, off;
    /** What goes on by itself, and what the held item would add. */
    HealthForecast now, item;
    /** What is held to eat, or null. */
    FoodProperties food;

    void update(Player player) {
        if (player == of && player.tickCount < next && seen == Settings.changes() && main == player.getMainHandItem() && off == player.getOffhandItem()) return;
        of = player;
        next = player.tickCount + EVERY;
        seen = Settings.changes();
        main = player.getMainHandItem();
        off = player.getOffhandItem();
        now = HealthForecast.now(player);
        item = HealthForecast.of(main, player);
        if (item.nothing()) item = HealthForecast.of(off, player);
        food = food(main);
        if (food == null) food = food(off);
    }

    private static FoodProperties food(ItemStack stack) { return stack.has(DataComponents.CONSUMABLE) ? stack.get(DataComponents.FOOD) : null; }
}
