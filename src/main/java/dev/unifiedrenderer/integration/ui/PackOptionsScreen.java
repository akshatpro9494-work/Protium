package dev.unifiedrenderer.integration.ui;

import dev.unifiedrenderer.integration.LiveWorldRenderer;
import dev.unifiedrenderer.integration.PlayerNotice;
import dev.unifiedrenderer.integration.ShaderPacks;
import dev.unifiedrenderer.shader.config.ShaderPackConfiguration.ScreenEntry;
import dev.unifiedrenderer.shader.menu.PackMenu;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** One page of a shader pack's own menu. The pages share the player's changes, and leaving the first one applies them. */
final class PackOptionsScreen extends OptionsSubScreen {
    private static final String CUSTOM = "";
    private final Path pack;
    private final PackMenu menu;
    private final String page;

    PackOptionsScreen(Screen last, Path pack, PackMenu menu, String page) {
        super(last, Minecraft.getInstance().options, Component.literal(page.isEmpty() ? pack.getFileName().toString() : menu.pageLabel(page)));
        this.pack = pack;
        this.menu = menu;
        this.page = page;
    }

    @Override protected void addOptions() { list.addSmall(menu.page(page).stream().map(this::widget).toList()); }

    @Override protected void addFooter() {
        var buttons = LinearLayout.horizontal().spacing(8);
        if (page.isEmpty()) buttons.addChild(Button.builder(Component.literal("Reset all"), button -> {
            menu.reset();
            refresh();
        }).width(150).build());
        buttons.addChild(Button.builder(page.isEmpty() ? CommonComponents.GUI_DONE : CommonComponents.GUI_BACK, button -> onClose()).width(150).build());
        layout.addToFooter(buttons);
    }

    private AbstractWidget widget(ScreenEntry entry) {
        return switch (entry.kind()) {
            case SCREEN_LINK -> Button.builder(Component.literal(menu.pageLabel(entry.value()) + "..."),
                    button -> minecraft.gui.setScreen(new PackOptionsScreen(this, pack, menu, entry.value()))).tooltip(tooltip(menu.pageExplanation(entry.value()))).build();
            case PROFILE_SELECTOR -> profiles();
            default -> menu.slides(entry.value()) ? new Slider(menu, entry.value()) : values(entry.value());
        };
    }

    private AbstractWidget values(String option) {
        return CycleButton.<String>builder(value -> Component.literal(menu.valueLabel(option, value)), menu.value(option)).withValues(menu.option(option).allowedValues())
                .withTooltip(value -> tooltip(menu.explanation(option)))
                .create(Component.literal(menu.label(option)), (button, value) -> menu.choose(option, value));
    }

    private AbstractWidget profiles() {
        var current = menu.profile().orElse(CUSTOM);
        var names = new java.util.ArrayList<>(menu.profiles());
        if (current.equals(CUSTOM)) names.addFirst(CUSTOM);
        return CycleButton.<String>builder(name -> Component.literal(name.equals(CUSTOM) ? "Profile: custom" : menu.profileLabel(name)), current).withValues(names)
                .withTooltip(name -> tooltip(menu.profileExplanation())).displayOnlyValue()
                .create(Component.literal("Profile"), (button, name) -> {
                    if (name.equals(CUSTOM)) return;
                    menu.chooseProfile(name);
                    refresh();
                });
    }

    private static Tooltip tooltip(String text) { return text.isBlank() ? null : Tooltip.create(Component.literal(text)); }

    private void refresh() {
        double scrolled = list.scrollAmount();
        layout.removeChildren();
        rebuildWidgets();
        list.setScrollAmount(scrolled);
    }

    /** A value of a page above may have been changed by a profile. */
    @Override public void added() {
        super.added();
        if (list != null) refresh();
    }

    @Override public void onClose() {
        if (page.isEmpty() && menu.changed()) try {
            ShaderPacks.saveOptions(pack, menu.saved());
            LiveWorldRenderer.packChanged();
        } catch (IOException failure) {
            LoggerFactory.getLogger("protium").error("The options of {} could not be saved", pack, failure);
            PlayerNotice.show("The shader options could not be saved. The log says why.");
        }
        super.onClose();
    }

    /** Values in the order of the pack, however far they are apart. */
    private static final class Slider extends AbstractSliderButton {
        private final PackMenu menu;
        private final String option;
        private final List<String> values;

        Slider(PackMenu menu, String option) {
            super(0, 0, 150, 20, CommonComponents.EMPTY, menu.option(option).allowedValues().indexOf(menu.value(option)) / (menu.option(option).allowedValues().size() - 1.0));
            this.menu = menu;
            this.option = option;
            values = menu.option(option).allowedValues();
            setTooltip(tooltip(menu.explanation(option)));
            updateMessage();
        }

        private int at() { return (int) Math.round(value * (values.size() - 1)); }

        @Override protected void updateMessage() {
            setMessage(CommonComponents.optionNameValue(Component.literal(menu.label(option)), Component.literal(menu.valueLabel(option, values.get(at())))));
        }

        @Override protected void applyValue() {
            menu.choose(option, values.get(at()));
            value = at() / (values.size() - 1.0);
        }
    }
}
