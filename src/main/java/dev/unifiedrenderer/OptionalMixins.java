package dev.unifiedrenderer;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/** For lists of hooks that are not always wanted. */
public abstract class OptionalMixins implements IMixinConfigPlugin {
    protected abstract boolean wanted(String mixin);

    @Override public final boolean shouldApplyMixin(String target, String mixin) { return wanted(mixin); }

    @Override public void onLoad(String mixinPackage) {}
    @Override public final String getRefMapperConfig() { return null; }
    @Override public final void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public final List<String> getMixins() { return null; }
    @Override public final void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public final void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
