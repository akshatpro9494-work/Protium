package dev.unifiedrenderer.integration.features;

import com.mojang.blaze3d.platform.InputConstants;
import dev.unifiedrenderer.settings.Setting;
import net.minecraft.client.KeyMapping;

/** Magnifies the view while a key is held. The mouse wheel changes by how much. */
public final class Zoom {
    public static final double MOST = 5;
    private static final double STEP = .5, SECONDS = .06;
    static final KeyMapping KEY = new KeyMapping("Zoom", InputConstants.KEY_V, KeyMapping.Category.MISC);

    /** By how much now, and where it is going. */
    private static double now = 1, chosen;
    private static boolean held;
    private static long last;
    /** Test only: as if the key was held. */
    private static boolean forced;

    private Zoom() {}

    /** Test only. 1 lets go. */
    public static void force(double zoom) {
        forced = zoom > 1;
        held = forced;
        chosen = zoom;
    }

    /** 1 without zoom. */
    public static double magnification() { return now; }

    /** Once per frame. */
    public static float fieldOfView(float degrees) {
        if (!held && now == 1 && !KEY.isDown()) return degrees;
        boolean down = Features.on(Setting.ZOOM) && (forced || KEY.isDown());
        if (down && !held) chosen = Setting.ZOOM_FACTOR.number();
        held = down;
        long time = System.nanoTime();
        double target = down ? chosen : 1, seconds = Math.min(.05, (time - last) * 1e-9);
        last = time;
        now = target + (now - target) * Math.exp(-seconds / SECONDS);
        if (Math.abs(now - target) < .003) now = target;
        return (float) Math.toDegrees(2 * Math.atan(Math.tan(Math.toRadians(degrees) / 2) / now));
    }

    /** @return whether the wheel belongs to the zoom now */
    public static boolean scroll(double amount) {
        if (!held) return false;
        chosen = Math.clamp(chosen + Math.signum(amount) * STEP, 1, MOST);
        return true;
    }
}
