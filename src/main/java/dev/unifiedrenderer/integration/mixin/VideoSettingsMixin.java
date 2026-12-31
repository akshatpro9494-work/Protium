package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.integration.LiveWorldRenderer;
import dev.unifiedrenderer.integration.MemoryForecast;
import dev.unifiedrenderer.integration.ui.SettingsScreen;
import dev.unifiedrenderer.integration.ui.SmallNote;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.OptionsList;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.List;

/** The way to the mod's settings, and below the render distance how far the graphics card reaches. */
@Mixin(VideoSettingsScreen.class)
abstract class VideoSettingsMixin extends OptionsSubScreen {
    private VideoSettingsMixin(Screen last, Options options, Component title) { super(last, options, title); }

    @Unique private MemoryForecast.Outlook unifiedRenderer$outlook;
    @Unique private int unifiedRenderer$ticks;

    @Inject(method = "addOptions", at = @At("HEAD"))
    private void unifiedRenderer$settings(CallbackInfo callback) {
        list.addBig(Button.builder(Component.literal("Protium and shaders..."), button -> Minecraft.getInstance().gui.setScreen(new SettingsScreen(this))).build());
    }

    @WrapOperation(method = "addOptions", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/components/OptionsList;addSmall([Lnet/minecraft/client/OptionInstance;)V"))
    private void unifiedRenderer$warning(OptionsList list, OptionInstance<?>[] shown, Operation<Void> add) {
        int distance = Arrays.asList(shown).indexOf(options.renderDistance());
        String text = distance < 0 ? "" : (unifiedRenderer$outlook = LiveWorldRenderer.outlook()).text();
        if (text.isEmpty()) {
            add.call(list, shown);
            return;
        }
        int row = (distance | 1) + 1;
        add.call(list, Arrays.copyOf(shown, Math.min(row, shown.length)));
        list.addBig(new SmallNote(font, list.getRowWidth(), text, 0xFFFF5555));
        if (row < shown.length) add.call(list, Arrays.copyOfRange(shown, row, shown.length));
    }

    /** Shaders switched on or off and other programs change the answer. One chunk more or less is not worth a new list. */
    @Inject(method = "tick", at = @At("TAIL"))
    private void unifiedRenderer$follow(CallbackInfo callback) {
        if (++unifiedRenderer$ticks % 10 != 0 || isDragging() || unifiedRenderer$outlook == null || LiveWorldRenderer.outlook().like(unifiedRenderer$outlook)) return;
        double scrolled = list.scrollAmount();
        list.applyUnsavedChanges();
        list.replaceEntries(List.of());
        addOptions();
        list.setScrollAmount(scrolled);
    }
}
