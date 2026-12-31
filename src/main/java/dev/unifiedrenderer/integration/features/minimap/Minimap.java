package dev.unifiedrenderer.integration.features.minimap;

import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.hud.Panels;
import dev.unifiedrenderer.integration.features.hud.Shape;
import dev.unifiedrenderer.integration.mixin.features.GuiGraphicsAccess;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.PlayerFaceExtractor;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.util.Mth;

/** A map of the ground around the player, the player, and the place of the last death. */
public final class Minimap implements Panels.Panel {
    private static final int HALF = 40, EDGE = 1, REPAINT = 5, STEP = 6, HEAD = 2, UNDER_THE_ROOF = 5;
    private static final int GROUND = 0xA0101010, BORDER = 0xFF202020, WHITE = 0xFFFFFFFF, BLACK = 0xFF000000;
    private static final float[] ARROW = {0, -4, -3, 3, 0, 1.5f, 3, 3}, ARROW_EDGE = {0, -6, -4.6f, 4.6f, 0, 2.8f, 4.6f, 4.6f};
    private static final float[] TRIANGLE = {0, -4, -3, 3, 0, 3, 3, 3}, TRIANGLE_EDGE = {0, -6.4f, -4.8f, 4.2f, 0, 4.2f, 4.8f, 4.2f}, DOT = Shape.area(2.5f, 2.5f), DOT_EDGE = Shape.area(3.7f, 3.7f);
    /** Row by row, a bit for each pixel. */
    private static final int[] SKULL = {0b0111110, 0b1111111, 0b1001001, 0b1001001, 0b1111111, 0b0111110, 0b0101010};
    private static final int ROUNDED = 1, ROUND = 2, CORNER = 8, FACE = 3, FACE_SIZE = 8;
    private static final float PLAYER_SIZE = .65f;
    private static final int AUTOMATIC = 0, ROOF = 2, SKY = Integer.MAX_VALUE;

    /** For the hooks in the game, which have no other way here. */
    private static MapPictures pictures;

    private final DeathPlace death = new DeathPlace();
    private boolean above, round;
    private int tick = -1, base, shape = -1;
    private float[] area, edge;

    @Override public Setting enabled() { return Setting.MINIMAP; }
    @Override public Setting place() { return Setting.MINIMAP_PLACE; }
    @Override public Setting scale() { return Setting.MINIMAP_SCALE; }
    @Override public int width() { return 2 * (HALF + EDGE); }
    @Override public int height() { return 2 * (HALF + EDGE); }

    /** A chunk came or a block changed. */
    public static void changed(int chunkX, int chunkZ) { if (pictures != null) pictures.changed(chunkX, chunkZ); }

    @Override public void hidden(Minecraft mc) {
        close();
        death.left();
    }

    /** Gives the memory of the map back; it is made again when it is shown. */
    public static void close() {
        if (pictures == null) return;
        pictures.close();
        pictures = null;
    }

    @Override public boolean prepare(Minecraft mc) {
        if (pictures == null) pictures = new MapPictures();
        var player = mc.player;
        var level = mc.level;
        int reach = Mth.ceil(Setting.MINIMAP_REACH.whole() * (Setting.MINIMAP_TURNS.on() && Setting.MINIMAP_SHAPE.whole() != ROUND ? Mth.SQRT_OF_TWO : 1) / 16) + 1;
        pictures.show(mc, level, around(player.getY(), level.dimensionType().hasCeiling(), level.dimensionType().minY() + level.dimensionType().logicalHeight()), player.chunkPosition().x(), player.chunkPosition().z(), reach);
        if (player.tickCount != tick) {
            tick = player.tickCount;
            death.look(mc);
            if (tick % REPAINT == 0) pictures.repaint();
        }
        pictures.upload();
        if (shape != Settings.changes()) {
            shape = Settings.changes();
            round = Setting.MINIMAP_SHAPE.whole() == ROUND;
            int corner = round ? HALF : Setting.MINIMAP_SHAPE.whole() == ROUNDED ? CORNER : 0;
            area = Shape.area(HALF, corner);
            edge = Shape.edge(HALF, corner, EDGE);
        }
        return true;
    }

    /** What the map shows of a dimension with a ceiling: its top, or the ground near this height, which moves in steps. */
    private int around(double y, boolean ceiling, int roof) {
        if (!ceiling) return SKY;
        // Once above, the player has to come below the whole layer of bedrock again, so that the map does not flicker between.
        above = y >= roof - 1 || above && y > roof - UNDER_THE_ROOF;
        int choice = Setting.MINIMAP_NETHER.whole();
        if (choice == ROOF || choice == AUTOMATIC && above) return SKY;
        int head = Math.min(Mth.floor(y) + HEAD, roof - UNDER_THE_ROOF - 1);
        if (Math.abs(head - base) > STEP) base = head;
        return base;
    }

    @Override public void draw(GuiGraphicsExtractor graphics) {
        var mc = Minecraft.getInstance();
        var player = mc.player;
        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        var at = player.getPosition(partial);
        double yaw = Math.toRadians(player.getViewYRot(partial));
        boolean turns = Setting.MINIMAP_TURNS.on();
        // What on the map is up and what is to the right, as a direction in the world.
        double upX = turns ? -Math.sin(yaw) : 0, upZ = turns ? Math.cos(yaw) : -1, rightX = -upZ, rightZ = upX;
        double blocks = Setting.MINIMAP_REACH.number() / HALF;
        double centerX = at.x - Math.floor(at.x / MapPictures.SIDE) * MapPictures.SIDE, centerZ = at.z - Math.floor(at.z / MapPictures.SIDE) * MapPictures.SIDE;
        var texture = new float[area.length];
        for (int i = 0; i < area.length; i += 2) {
            texture[i] = (float) ((centerX + (rightX * area[i] - upX * area[i + 1]) * blocks) / MapPictures.SIDE);
            texture[i + 1] = (float) ((centerZ + (rightZ * area[i] - upZ * area[i + 1]) * blocks) / MapPictures.SIDE);
        }
        var elements = ((GuiGraphicsAccess) graphics).unifiedRenderer$elements();
        var pose = graphics.pose();
        pose.pushMatrix();
        pose.translate(HALF + EDGE, HALF + EDGE);
        elements.addGuiElement(Shape.of(pose, area, null, GROUND, TextureSetup.noTexture(), HALF));
        boolean smooth = blocks > mc.getWindow().getGuiScale() * Setting.MINIMAP_SCALE.whole() / 100f;
        elements.addGuiElement(Shape.of(pose, area, texture, WHITE, pictures.setup(smooth), HALF));
        elements.addGuiElement(Shape.of(pose, edge, null, BORDER, TextureSetup.noTexture(), HALF + EDGE));

        var died = Setting.MINIMAP_DEATH.on() ? death.shown(player) : null;
        if (died != null) {
            double x = died.pos().getX() + .5 - at.x, z = died.pos().getZ() + .5 - at.z;
            double right = (x * rightX + z * rightZ) / blocks, down = -(x * upX + z * upZ) / blocks;
            double far = round ? Math.hypot(right, down) : Math.max(Math.abs(right), Math.abs(down)), room = HALF - 4;
            double shorter = far > room ? room / far : 1;
            pose.pushMatrix();
            pose.translate((float) (right * shorter), (float) (down * shorter));
            died(graphics, elements, Setting.MINIMAP_DEATH_COLOR.whole());
            pose.popMatrix();
        }
        int mark = Setting.MINIMAP_PLAYER.whole();
        pose.pushMatrix();
        pose.scale(PLAYER_SIZE * Setting.MINIMAP_PLAYER_SIZE.whole() / 100f);
        if (mark == FACE) {
            graphics.fill(-FACE_SIZE / 2 - 1, -FACE_SIZE / 2 - 1, FACE_SIZE / 2 + 1, FACE_SIZE / 2 + 1, BLACK);
            PlayerFaceExtractor.extractRenderState(graphics, player.getSkin(), -FACE_SIZE / 2, -FACE_SIZE / 2, FACE_SIZE);
        } else {
            pose.pushMatrix();
            if (!turns) pose.rotate((float) (yaw + Math.PI));
            mark(graphics, elements, mark == 0 ? ARROW_EDGE : mark == 1 ? TRIANGLE_EDGE : DOT_EDGE, mark == 0 ? ARROW : mark == 1 ? TRIANGLE : DOT, Setting.MINIMAP_PLAYER_COLOR.whole());
            pose.popMatrix();
        }
        pose.popMatrix();
        if (turns) {
            // The edge at which north lies.
            double right = -rightZ, down = upZ, far = round ? 1 : Math.max(Math.abs(right), Math.abs(down)), room = HALF - 5;
            int x = (int) Math.round(right / far * room), y = (int) Math.round(down / far * room);
            graphics.fill(x - 4, y - 5, x + 5, y + 5, GROUND);
            graphics.text(mc.font, "N", x - 2, y - 4, WHITE, true);
        }
        pose.popMatrix();
    }

    private static void mark(GuiGraphicsExtractor graphics, GuiRenderState elements, float[] around, float[] inside, int color) {
        elements.addGuiElement(Shape.of(graphics.pose(), around, null, BLACK, TextureSetup.noTexture(), 7));
        elements.addGuiElement(Shape.of(graphics.pose(), inside, null, color, TextureSetup.noTexture(), 7));
    }

    private static void died(GuiGraphicsExtractor graphics, GuiRenderState elements, int color) {
        switch (Setting.MINIMAP_DEATH_SHAPE.whole()) {
            case 0 -> {
                graphics.pose().rotate(Mth.PI / 4);
                cross(graphics, 4, 2, BLACK);
                cross(graphics, 3, 1, color);
            }
            case 1 -> {
                int half = SKULL.length / 2;
                graphics.pose().translate(-.5f, -.5f);
                graphics.fill(-half - 1, -half, half + 2, half, BLACK);
                graphics.fill(-half, -half - 1, half + 1, half + 2, BLACK);
                for (int y = 0; y < SKULL.length; y++) for (int x = 0; x < SKULL.length; x++) if ((SKULL[y] >> x & 1) != 0) graphics.fill(x - half, y - half, x - half + 1, y - half + 1, color);
            }
            default -> mark(graphics, elements, DOT_EDGE, DOT, color);
        }
    }

    private static void cross(GuiGraphicsExtractor graphics, int length, int half, int color) {
        graphics.fill(-length, -half, length, half, color);
        graphics.fill(-half, -length, half, -half, color);
        graphics.fill(-half, half, half, length, color);
    }
}
