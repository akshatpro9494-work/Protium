package dev.unifiedrenderer.integration.mixin.features;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.unifiedrenderer.integration.features.Crosshair;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.combat.Bars;
import dev.unifiedrenderer.integration.features.combat.Gear;
import dev.unifiedrenderer.integration.features.hud.Panels;
import dev.unifiedrenderer.settings.Setting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.waypoints.ClientWaypointManager;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The crosshair, the bar above the hotbar and what the mod adds to the game's own bars. */
@Mixin(value = Hud.class, remap = false)
abstract class HudMixin {
    @Shadow private boolean isHidden;
    @Unique private static final int unifiedRenderer$LOCATOR = 1, unifiedRenderer$XP = 2;

    /** Only the cross itself: the attack indicator below it stays the game's. */
    @WrapOperation(method = "extractCrosshair", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lnet/minecraft/client/gui/GuiPipeline;Lnet/minecraft/resources/Identifier;IIII)V"))
    private void unifiedRenderer$crosshair(GuiGraphicsExtractor graphics, net.minecraft.client.gui.GuiPipeline pipeline, Identifier sprite, int x, int y, int width, int height, Operation<Void> original) {
        if (Crosshair.own()) Crosshair.draw(graphics);
        else original.call(graphics, pipeline, sprite, x, y, width, height);
    }

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void unifiedRenderer$panels(GuiGraphicsExtractor graphics, CallbackInfo callback) {
        if (Features.ACTIVE && !isHidden) Panels.draw(graphics);
    }

    @Inject(method = "extractChat", at = @At("HEAD"))
    private void unifiedRenderer$liftChat(GuiGraphicsExtractor graphics, CallbackInfo callback) { graphics.pose().pushMatrix().translate(0, -Panels.chatLift()); }

    @Inject(method = "extractChat", at = @At("RETURN"))
    private void unifiedRenderer$chatDrawn(GuiGraphicsExtractor graphics, CallbackInfo callback) { graphics.pose().popMatrix(); }

    @Inject(method = "extractHearts", at = @At("HEAD"))
    private void unifiedRenderer$newHearts(GuiGraphicsExtractor graphics, Player player, int left, int top, int row, int jumping, float most, int health, int shown, int golden, boolean blinks, CallbackInfo callback) { Bars.begin(); }

    /** The first one is the empty heart, which each place has. */
    @Inject(method = "extractHearts", at = @At(value = "INVOKE", ordinal = 0, target = "Lnet/minecraft/client/gui/Hud;extractHeart(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/gui/Hud$HeartType;IIZZZ)V"))
    private void unifiedRenderer$heart(CallbackInfo callback, @Local(ordinal = 13) int x, @Local(ordinal = 14) int y) { Bars.heart(x, y); }

    @Inject(method = "extractHearts", at = @At("TAIL"))
    private void unifiedRenderer$hearts(GuiGraphicsExtractor graphics, Player player, int left, int top, int row, int jumping, float most, int health, int shown, int golden, boolean blinks, CallbackInfo callback) {
        Bars.hearts(graphics, player, left, top, health);
    }

    @Inject(method = "extractFood", at = @At("TAIL"))
    private void unifiedRenderer$food(GuiGraphicsExtractor graphics, Player player, int top, int right, CallbackInfo callback) { Bars.food(graphics, player, top, right); }

    @Inject(method = "extractItemHotbar", at = @At("TAIL"))
    private void unifiedRenderer$hotbar(GuiGraphicsExtractor graphics, CallbackInfo callback) { if (Minecraft.getInstance().player != null) Gear.slots(graphics, Minecraft.getInstance().player); }

    /**
     * With somebody to locate, the game chooses between the locator bar and the XP bar and still shows the jump bar while it is
     * used, which is what a fixed choice needs. Without XP, as in creative mode, "XP only" leaves the place empty.
     */
    @WrapOperation(method = "nextContextualInfoState", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/waypoints/ClientWaypointManager;hasWaypoints()Z"))
    private boolean unifiedRenderer$somebody(ClientWaypointManager waypoints, Operation<Boolean> original) {
        int bar = Features.ACTIVE ? Setting.BAR.whole() : 0;
        return bar == unifiedRenderer$LOCATOR || (bar == unifiedRenderer$XP ? Minecraft.getInstance().gameMode.hasExperience() : original.call(waypoints));
    }

    @ModifyReturnValue(method = "willPrioritizeExperienceInfo", at = @At("RETURN"))
    private boolean unifiedRenderer$experience(boolean gained) {
        int bar = Features.ACTIVE ? Setting.BAR.whole() : 0;
        return bar == unifiedRenderer$XP || bar != unifiedRenderer$LOCATOR && gained;
    }
}
