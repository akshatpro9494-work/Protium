package dev.unifiedrenderer.integration.features.combat;

/** What Minecraft's hunger still gives back in health to a player who is hurt and does nothing else, by its rules in {@code FoodData}. */
public final class Hunger {
    private static final int FULL = 20, HEALS_FROM = 18;
    private static final float DROP = 4, MOST = 6;

    private Hunger() {}

    /** How full a player is. */
    public record State(int food, float saturation, float exhaustion) {
        /** As the game adds food: neither goes above what is possible. */
        public State eat(int nutrition, float more) {
            int full = Math.clamp(food + nutrition, 0, FULL);
            return new State(full, Math.clamp(saturation + more, 0, full), exhaustion);
        }
        public State tire(float more) { return new State(food, saturation, Math.min(exhaustion + more, 40)); }
    }

    /** In points, of which a heart has two. */
    public static float healing(State state) {
        int food = state.food;
        float saturation = state.saturation, exhaustion = state.exhaustion, healed = 0;
        while (true) {
            while (exhaustion > DROP) {
                exhaustion -= DROP;
                if (saturation > 0) saturation = Math.max(saturation - 1, 0);
                else food = Math.max(food - 1, 0);
            }
            if (saturation > 0 && food >= FULL) {
                float spent = Math.min(saturation, MOST);
                healed += spent / MOST;
                exhaustion += spent;
            } else if (food >= HEALS_FROM) {
                healed++;
                exhaustion += MOST;
            } else return healed;
        }
    }
}
