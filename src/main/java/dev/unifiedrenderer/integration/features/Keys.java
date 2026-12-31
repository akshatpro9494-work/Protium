package dev.unifiedrenderer.integration.features;

import com.mojang.blaze3d.platform.InputConstants;
import dev.unifiedrenderer.integration.PlayerNotice;
import dev.unifiedrenderer.settings.Setting;
import net.minecraft.client.KeyMapping;

import java.util.Arrays;

/** The mod's keys, changed like the game's own ones under Controls. */
public final class Keys {
    /** The game shows this name as it stands, since no language has it. */
    private static final KeyMapping CLEAR_SIGHT = new KeyMapping("Clear Sight", InputConstants.KEY_B, KeyMapping.Category.MISC);

    /** Clear Sight took the place of the shaders, so they come back after it. */
    private static boolean shadersWait;

    private Keys() {}

    public static KeyMapping[] added(KeyMapping[] known) {
        if (!Features.ACTIVE) return known;
        var all = Arrays.copyOf(known, known.length + 2);
        all[known.length] = CLEAR_SIGHT;
        all[known.length + 1] = Zoom.KEY;
        return all;
    }

    /** Once per tick while no screen is open. */
    public static void pressed() {
        while (CLEAR_SIGHT.consumeClick()) {
            boolean on = !Setting.CLEAR_SIGHT.on(), shaders = Setting.SHADERS.on();
            boolean drawn = Features.packDraws();
            Features.switchClearSight(on);
            if (on) shadersWait = drawn;
            else if (shadersWait) {
                Features.switchShaders(true);
                shadersWait = false;
            }
            Features.applied(shaders);
            PlayerNotice.show(on ? drawn ? "Clear Sight on, shaders off" : "Clear Sight on" : Setting.SHADERS.on() && !shaders ? "Clear Sight off, the shaders come back" : "Clear Sight off");
        }
    }
}
