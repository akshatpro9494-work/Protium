package dev.unifiedrenderer.integration.features.look;

/** The colors of the light and the dark look, made from those of the game. Colors with a hue keep it; grey ones move. */
public final class Tones {
    /** Everything darker, white included, so that the parts of a texture still differ from each other. */
    private static final float DARK = .24f, DARK_BUTTON = .5f;
    /** Lifts middle greys towards white and leaves black alone. Slots stay dark enough for the white numbers in them. */
    private static final float LIGHT = .8f;
    /** Buttons are lighter and have no black edges. */
    private static final float LIGHT_BUTTON = .6f, BUTTON_EDGE = .4f;
    /** The brightest that a light ground gets: a whole screen of white hurts. */
    private static final float BRIGHTEST = .85f;
    /** The grey of the game's containers, and how dark a line or slot gets on glass. */
    private static final float PANEL = .776f, LINES = .55f, EDGES = .3f;
    private static final float GREY = .12f, COLORED = .35f;

    private Tones() {}

    private static float part(int color, int shift) { return (color >> shift & 255) / 255f; }
    public static float light(int color) { return .299f * part(color, 16) + .587f * part(color, 8) + .114f * part(color, 0); }

    /** 1 for grey, 0 for a clear hue. */
    private static float grey(int color) {
        float red = part(color, 16), green = part(color, 8), blue = part(color, 0);
        float hue = Math.max(red, Math.max(green, blue)) - Math.min(red, Math.min(green, blue));
        return Math.clamp((COLORED - hue) / (COLORED - GREY), 0, 1);
    }

    /** The color with another brightness, as far as it is grey. */
    private static int to(int color, float light, float share) {
        float before = light(color), factor = before == 0 ? 0 : light / before;
        int result = color & 0xFF000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            float old = part(color, shift), now = before == 0 ? light : Math.min(old * factor, 1);
            result |= Math.round((old + (now - old) * share) * 255) << shift;
        }
        return result;
    }

    /** A pixel of a surface. */
    public static int surface(int color, boolean dark, boolean button) {
        float light = light(color);
        return to(color, dark ? light * (button ? DARK_BUTTON : DARK) : button ? BUTTON_EDGE + (1 - BUTTON_EDGE) * (float) Math.pow(light, LIGHT_BUTTON) : (float) Math.pow(light, LIGHT), grey(color));
    }

    /** Something bright on a dark ground, for a light one. */
    public static int inverted(int color) { return to(color, (1 - light(color)) * BRIGHTEST, grey(color)); }

    /** A pixel of a container on glass: the panel is not there, slots and lines are shades on it, and what has a hue stays. */
    public static int glass(int color) {
        float light = light(color), grey = grey(color), alpha = part(color, 24);
        boolean above = light > PANEL;
        float shade = above ? (light - PANEL) / (1 - PANEL) * EDGES : (PANEL - light) / PANEL * LINES;
        int shown = Math.round(alpha * (shade * grey + .85f * (1 - grey)) * 255) << 24;
        return grey > .5f ? shown | (above ? 0xFFFFFF : 0) : shown | color & 0xFFFFFF;
    }

    /** Scroll bars, boxes and the like on glass: seen through, the more the darker they are. */
    public static int thin(int color) { return Math.round((.35f + .4f * light(color)) * part(color, 24) * 255) << 24 | color & 0xFFFFFF; }

    /** A sheet of smoke. */
    public static int smoke(int color) { return Math.round(part(color, 24) * .72f * 255) << 24 | surface(color, true, false) & 0xFFFFFF; }

    /** Text or a sign that was made for a dark ground, for a light one; its hue stays. */
    public static int onLight(int color) {
        float light = light(color);
        return light < .4f ? color : to(color, .07f + (1 - light) * .45f, 1);
    }

    /** Dim text of a menu, on a ground that may be darker than the game's. */
    public static int dim(int color) {
        float light = light(color);
        return light > .6f || light == 0 ? color : to(color, .4f + light * .33f, grey(color));
    }

    /** Text that was made for a light ground, for a dark one. */
    public static int onDark(int color) {
        float light = light(color);
        if (light > .5f) return color;
        // Mixed with white, since a dark hue has no brighter version of itself.
        float target = 1 - light * .5f, share = (target - light) / (1 - light);
        int result = color & 0xFF000000;
        for (int shift = 0; shift <= 16; shift += 8) result |= Math.round((part(color, shift) + (1 - part(color, shift)) * share) * 255) << shift;
        return result;
    }
}
