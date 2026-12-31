package dev.unifiedrenderer.integration.features.connected;

import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Tints that a face takes from another block, like grass that grows over the edge of stone. Known by numbers the game does not use. */
public record OtherTint(BlockState state, int index) {
    public static final int FIRST = 1 << 16;
    private static volatile OtherTint[] known = {};

    static synchronized int of(BlockState state, int index) {
        var tint = new OtherTint(state, index);
        for (int i = 0; i < known.length; i++) if (known[i].equals(tint)) return FIRST + i;
        var more = java.util.Arrays.copyOf(known, known.length + 1);
        more[known.length] = tint;
        known = more;
        return FIRST + more.length - 1;
    }

    public static int color(BlockColors colors, BlockAndTintGetter world, BlockPos position, int number) {
        var tint = known[number - FIRST];
        var sources = colors.getTintSources(tint.state);
        return tint.index < sources.size() ? sources.get(tint.index).colorInWorld(tint.state, world, position) | 0xFF000000 : -1;
    }
}
