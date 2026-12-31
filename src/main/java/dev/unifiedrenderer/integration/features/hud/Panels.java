package dev.unifiedrenderer.integration.features.hud;

import dev.unifiedrenderer.game.Desktop;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.combat.Bars;
import dev.unifiedrenderer.integration.features.combat.Gear;
import dev.unifiedrenderer.integration.features.minimap.Minimap;
import dev.unifiedrenderer.integration.features.performance.Performance;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.gui.screens.ChatScreen;

import java.util.Arrays;

/** Places what the mod shows at the edges of the screen. Those at the same place stand below each other. */
public final class Panels {
    private static final int DOWN = 3, PLACES = 2 * DOWN;
    private static final int EDGE = 1, GAP = 4, COORDINATE_LINES = 5, CHAT = 2, BELOW_CHAT = 40;

    /** Something at the edge of the screen. Sizes are those of the interface, before its own scale. */
    public interface Panel {
        Setting enabled();
        Setting place();
        Setting scale();
        /** Called once per frame while it is on, before the others. False when there is nothing to show. */
        boolean prepare(Minecraft mc);
        int width();
        int height();
        /** Its size at 100 %, as a part of the interface. */
        default float size(Minecraft mc) { return 1; }
        void draw(GuiGraphicsExtractor graphics);
        /** After it was switched off, or the world closed. */
        default void hidden(Minecraft mc) {}
    }

    private static final Panel[] ALL = {new Performance(), new Minimap(), new Gear()};
    private static final boolean[] shown = new boolean[ALL.length];
    private static final float[] used = new float[PLACES], whole = new float[PLACES];
    private static int seen = -1;
    private static boolean any;
    private static float chatLift;

    private Panels() {}

    /** No world is open any more: nothing here may keep the old one in memory. */
    public static void left() {
        for (var panel : ALL) panel.hidden(Minecraft.getInstance());
        Bars.left();
    }

    /** How far new messages of the chat move up, so that they stand above what is in their corner. */
    public static float chatLift() { return chatLift; }

    public static void draw(GuiGraphicsExtractor graphics) {
        chatLift = 0;
        if (seen != Settings.changes()) {
            seen = Settings.changes();
            any = false;
            for (var panel : ALL) {
                if (Features.on(panel.enabled())) any = true;
                else panel.hidden(Minecraft.getInstance());
            }
        }
        if (!any) return;
        var mc = Minecraft.getInstance();
        // The F3 screen needs the room.
        if (mc.player == null || mc.debugEntries.isOverlayVisible()) return;
        Arrays.fill(used, 0);
        Arrays.fill(whole, 0);
        for (int i = 0; i < ALL.length; i++) {
            var panel = ALL[i];
            // Somebody who writes or reads in the chat needs its whole corner.
            shown[i] = panel.enabled().on() && panel.prepare(mc) && !(panel.place().whole() == CHAT && mc.gui.screen() instanceof ChatScreen);
            if (shown[i]) whole[panel.place().whole()] += panel.height() * scale(mc, panel) + GAP;
        }
        chatLift = Math.max(0, whole[CHAT] + EDGE - BELOW_CHAT);
        for (int i = 0; i < ALL.length; i++) {
            if (!shown[i]) continue;
            var panel = ALL[i];
            int place = panel.place().whole(), down = place % DOWN;
            float scale = scale(mc, panel), width = panel.width() * scale, height = panel.height() * scale;
            float x = !right(panel) ? EDGE : graphics.guiWidth() - EDGE - width;
            float y = switch (down) {
                case 0 -> top(mc, place) + used[place];
                case 1 -> (graphics.guiHeight() - whole[place]) / 2 + used[place];
                default -> graphics.guiHeight() - EDGE - whole[place] + GAP + used[place];
            };
            used[place] += height + GAP;
            graphics.pose().pushMatrix();
            float pixel = mc.getWindow().getGuiScale();
            graphics.pose().translate(Math.round(x * pixel) / pixel, Math.round(y * pixel) / pixel);
            graphics.pose().scale(scale, scale);
            panel.draw(graphics);
            graphics.pose().popMatrix();
        }
    }

    /** Whether it stands at the right side. */
    public static boolean right(Panel panel) { return panel.place().whole() >= DOWN; }

    private static float scale(Minecraft mc, Panel panel) { return panel.scale().whole() / 100f * panel.size(mc); }

    /** How large Minecraft writes its coordinates and the F3 screen, compared with the rest of the interface. */
    public static float debugSize(Minecraft mc) {
        var window = mc.getWindow();
        int whole = window.getGuiScale(), chosen = Desktop.debugScale(mc.options);
        int size = chosen == -1 ? whole : chosen == 0 ? window.calculateScale(0, mc.isEnforceUnicode()) / 2 : window.calculateScale(chosen, mc.isEnforceUnicode());
        return size > 0 && size < whole ? (float) size / whole : 1;
    }

    /** Below what Minecraft shows in this corner. */
    private static float top(Minecraft mc, int place) {
        if (place == 0) return mc.debugEntries.isCurrentlyEnabled(DebugScreenEntries.PLAYER_POSITION) ? (COORDINATE_LINES * mc.font.lineHeight + 2) * debugSize(mc) + GAP : EDGE;
        int rows = 0;
        for (var effect : mc.player.getActiveEffects()) if (effect.showIcon()) rows = Math.max(rows, effect.getEffect().value().isBeneficial() ? 1 : 2);
        return EDGE + rows * 26;
    }
}
