package dev.unifiedrenderer.integration.ui;

import dev.unifiedrenderer.integration.LiveWorldRenderer;
import dev.unifiedrenderer.integration.PlayerNotice;
import dev.unifiedrenderer.integration.RendererDiagnostics;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.connected.ConnectedTextures;
import dev.unifiedrenderer.settings.OptionSearch;
import dev.unifiedrenderer.settings.Page;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * The mod's settings, reached from Minecraft's video settings: pages at the side, a search over all of them above. Most changes
 * show at once; leaving the screen keeps them and applies those of the shader pack.
 */
public final class SettingsScreen extends Screen {
    private static final int EDGE = 6, TOP = 32, FOOT = 28, RED = 0xFFFF7070, GREY = 0xFFC0C0C0;
    /** Opened again where it was left. */
    private static Page page = Page.SHADERS;
    private static double scrolled;

    private final Screen last;
    private final String packBefore = Setting.SHADER_PACK.value();
    private final boolean shadersBefore = Setting.SHADERS.on();
    private final String texturesBefore = ConnectedTextures.choice();
    private String question = "";
    private List<Option> options = List.of();
    private OptionList list;
    private boolean noted;

    public SettingsScreen(Screen last) {
        super(Component.literal("Protium"));
        this.last = last;
    }

    @Override protected void init() {
        options = AllOptions.list(this);
        int side = Math.clamp(width / 5, 78, 120), left = side + 2 * EDGE;
        int searchWidth = Math.min(width - left - EDGE, 220);
        var search = new EditBox(font, width - EDGE - searchWidth, 7, searchWidth, 18, Component.literal("Search all options"));
        search.setHint(Component.literal("Search all options..."));
        search.setMaxLength(60);
        search.setValue(question);
        search.setResponder(text -> {
            if (text.equals(question)) return;
            question = text;
            fill(0);
        });
        addRenderableWidget(search);
        int y = TOP;
        for (var each : Page.values()) {
            var tab = new Tab(each, side);
            tab.setPosition(EDGE, y);
            addRenderableWidget(tab);
            y += Controls.HEIGHT + 2;
        }
        list = addRenderableWidget(new OptionList(minecraft, left, TOP, width - left, height - TOP - FOOT));
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> onClose()).bounds(width / 2 - 75, height - FOOT + 4, 150, 20).build());
        fill(scrolled);
    }

    /** Where a search or a page change leads. */
    private void open(Page next, Option option) {
        page = next;
        question = "";
        scrolled = 0;
        rebuildWidgets();
        if (option != null) list.show(option);
    }

    private void fill(double scroll) {
        list.clear();
        noted = Settings.restartNeeded();
        if (noted) list.note("Restart the game to apply all changes.", RED);
        boolean asked = !question.isBlank();
        var shown = asked ? OptionSearch.find(question, options, Option::searched) : options.stream().filter(option -> option.page == page).toList();
        if (!asked) heading();
        else if (shown.isEmpty()) list.note("Nothing is called that. Try another word, for example \"fog\" or \"memory\".", GREY);
        else list.note("A click on a name opens its page.", GREY);
        String group = null;
        for (var option : shown) {
            String next = asked ? option.page.label + " › " + option.group : option.group;
            if (!next.equals(group)) {
                list.header(next);
                if (!asked && option instanceof SettingOption setting && setting.setting == Setting.CROSSHAIR) list.add(new OptionList.Preview(), 54);
            }
            group = next;
            list.add(new OptionList.Line(option, list.getRowWidth(), this::changed, asked ? found -> open(found.page, found) : null), 24);
        }
        list.setScrollAmount(scroll);
    }

    private void heading() {
        list.note(page.explanation, GREY);
        if (!Features.ACTIVE && page != Page.RENDERER) list.note("This works once Protium is on, on the page Renderer, and the game was restarted.", RED);
        else if (page == Page.SHADERS && !RendererDiagnostics.vulkan()) list.note(RendererDiagnostics.whyOff(), RED);
    }

    /** One option can change what others say. The list stays as it is, so that a slider can go on being dragged. */
    private void changed() {
        boolean listed = options.stream().anyMatch(option -> option instanceof SettingOption setting && setting.setting == Setting.DISTANT_FROM);
        if (listed != new SettingOption(Setting.DISTANT_FROM).shown()) {
            options = AllOptions.list(this);
            fill(list.scrollAmount());
            return;
        }
        if (noted != Settings.restartNeeded()) {
            double kept = list.scrollAmount();
            fill(kept);
            return;
        }
        for (var row : list.children()) if (row instanceof OptionList.Line line) line.follow();
    }

    @Override protected void setInitialFocus() {}

    @Override public boolean keyPressed(KeyEvent event) {
        if (event.isEscape() && !question.isEmpty()) {
            open(page, null);
            return true;
        }
        return super.keyPressed(event);
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
        super.extractRenderState(graphics);
        graphics.text(font, title, EDGE + 2, 12, 0xFFFFFFFF);
    }

    @Override public void removed() { scrolled = question.isBlank() ? list.scrollAmount() : 0; }

    @Override public void onClose() {
        if (!Settings.save()) PlayerNotice.show("The settings could not be saved. They count until you leave the game.");
        minecraft.options.save();
        if (!packBefore.equals(Setting.SHADER_PACK.value()) || shadersBefore != Setting.SHADERS.on()) LiveWorldRenderer.packChanged();
        boolean texturesChanged = Features.ACTIVE && !texturesBefore.equals(ConnectedTextures.choice());
        minecraft.gui.setScreen(last);
        if (texturesChanged) minecraft.reloadResourcePacks();
    }

    private final class Tab extends Controls.Choice {
        private final Page of;

        Tab(Page of, int width) {
            super(width, "Page", () -> of.label, step -> {});
            this.of = of;
            setTooltip(Tooltip.create(Component.literal(of.explanation)));
            setOverrideRenderHighlightedSprite(() -> question.isBlank() && page == of || isHighlighted());
        }

        @Override public void onPress(InputWithModifiers input) { open(of, null); }
    }
}
