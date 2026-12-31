package dev.unifiedrenderer.integration.ui;

import dev.unifiedrenderer.integration.features.Crosshair;
import dev.unifiedrenderer.integration.features.look.Look;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.function.Consumer;

/** The lines of one page or of a search. */
final class OptionList extends ContainerObjectSelectionList<OptionList.Row> {
    private static final int ROW = 24, WIDEST = 360;

    OptionList(Minecraft mc, int x, int y, int width, int height) {
        super(mc, width, height, y, ROW);
        setX(x);
    }

    void add(Row row, int height) { addEntry(row, height); }
    void header(String text) { addEntry(new Header(text), 20); }
    void note(String text, int color) {
        var lines = minecraft.font.split(Component.literal(text), getRowWidth() - 4);
        addEntry(new Note(text, color), lines.size() * 10 + 6);
    }
    void clear() { clearEntries(); }

    /** Brings the line of an option into view and lets it stand out for a moment. */
    void show(Option option) {
        for (var row : children()) if (row instanceof Line line && line.option.label.equals(option.label) && line.option.group.equals(option.group)) {
            centerScrollOn(row);
            line.standsOutUntil = System.nanoTime() + 1_500_000_000L;
        }
    }

    @Override public int getRowWidth() { return Math.min(getWidth() - 20, WIDEST); }
    @Override protected int scrollBarX() { return getRight() - 7; }

    abstract static class Row extends ContainerObjectSelectionList.Entry<Row> {}

    static final class Header extends Row {
        private final Component text;

        Header(String text) { this.text = Component.literal(text).withStyle(ChatFormatting.BOLD); }

        @Override public void extractContent(GuiGraphicsExtractor graphics, boolean hovered) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
            graphics.text(Minecraft.getInstance().font, text, getContentX(), getContentBottom() - 10, 0xFFFFE080);
            graphics.horizontalLine(getContentX(), getContentRight(), getContentBottom(), 0x60FFFFFF);
        }
        @Override public List<? extends GuiEventListener> children() { return List.of(); }
        @Override public List<? extends NarratableEntry> narratables() { return List.of(); }
    }

    private static final class Note extends Row {
        private final Component text;
        private final int color;

        Note(String text, int color) {
            this.text = Component.literal(text);
            this.color = color;
        }

        @Override public void extractContent(GuiGraphicsExtractor graphics, boolean hovered) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
            graphics.textWithWordWrap(Minecraft.getInstance().font, text, getContentX(), getContentY(), getContentWidth(), color);
        }
        @Override public List<? extends GuiEventListener> children() { return List.of(); }
        @Override public List<? extends NarratableEntry> narratables() { return List.of(); }
    }

    /** The crosshair as it will be, on something dark and something bright. */
    static final class Preview extends Row {
        @Override public void extractContent(GuiGraphicsExtractor graphics, boolean hovered) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
            int x = getContentX(), y = getContentY(), width = getContentWidth(), height = getContentHeight(), third = width / 3;
            graphics.enableScissor(x, y, x + width, y + height);
            Look.keep(1);
            int[] behind = {0xFF202020, 0xFF6A8F4E, 0xFFE8E8E8};
            int scale = Minecraft.getInstance().getWindow().getGuiScale();
            for (int i = 0; i < 3; i++) {
                graphics.fill(x + i * third, y, i == 2 ? x + width : x + (i + 1) * third, y + height, behind[i]);
                if (Crosshair.own()) Crosshair.draw(graphics, third * scale, height * scale, (x + i * third) * scale, y * scale);
            }
            if (!Crosshair.own()) graphics.centeredText(Minecraft.getInstance().font, "The crosshair of Minecraft", x + width / 2, y + height / 2 - 4, 0xFFFFFFFF);
            graphics.disableScissor();
            Look.keep(-1);
        }
        @Override public List<? extends GuiEventListener> children() { return List.of(); }
        @Override public List<? extends NarratableEntry> narratables() { return List.of(); }
    }

    static final class Line extends Row {
        private static final int RESET = 20;
        final Option option;
        private final AbstractWidget control, reset;
        /** What a click on the name does, or null. */
        private final Consumer<Option> chosen;
        private long standsOutUntil;
        private String blocked;

        Line(Option option, int width, Runnable changed, Consumer<Option> chosen) {
            this.option = option;
            this.chosen = chosen;
            control = option.control(Math.clamp((width - RESET) * 45L / 100, 70, 150), changed);
            reset = new Controls.Choice(RESET, "Reset " + option.label, () -> "↺", step -> {
                option.reset();
                changed.run();
            });
            reset.setTooltip(Tooltip.create(Component.literal("Back to the standard")));
            follow();
        }

        /** Another option may have changed what this one can do. */
        void follow() {
            blocked = option.blocked();
            control.active = blocked == null;
            if (control instanceof Controls.Choice choice) choice.update();
            String text = blocked == null ? option.explanation : option.explanation.isEmpty() ? blocked : option.explanation + "\n\n" + blocked;
            control.setTooltip(text.isEmpty() ? null : Tooltip.create(Component.literal(text)));
            reset.setVisible(reset.active = blocked == null && option.changed());
        }

        @Override public void extractContent(GuiGraphicsExtractor graphics, boolean hovered) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
            var font = Minecraft.getInstance().font;
            if (System.nanoTime() < standsOutUntil) graphics.fill(getX(), getY(), getX() + getWidth(), getY() + getHeight(), 0x50FFE080);
            else if (hovered) graphics.fill(getX(), getY(), getX() + getWidth(), getY() + getHeight(), 0x20FFFFFF);
            reset.setPosition(getContentRight() - RESET, getContentY());
            control.setPosition(reset.getX() - 2 - control.getWidth(), getContentY());
            int room = control.getX() - getContentX() - 6;
            var lines = font.split(Component.literal(option.label), room);
            int shown = Math.min(lines.size(), 2);
            for (int i = 0; i < shown; i++) graphics.text(font, lines.get(i), getContentX() + 2, getContentY() + (Controls.HEIGHT - shown * 9) / 2 + i * 9, blocked == null ? 0xFFFFFFFF : 0xFFA0A0A0);
            control.extractRenderState(graphics);
            reset.extractRenderState(graphics);
            if (hovered && overName(mouseX) && !(blocked == null && option.explanation.isEmpty()))
                graphics.setTooltipForNextFrame(font, font.split(Component.literal(blocked == null ? option.explanation : option.explanation + "\n\n" + blocked), 200), mouseX, mouseY);
        }

        private boolean overName(double mouseX) { return mouseX >= getContentX() && mouseX < control.getX() - 2; }

        @Override public boolean mouseClicked(MouseButtonEvent event, boolean twice) {
            if (chosen != null && overName(event.x())) {
                chosen.accept(option);
                return true;
            }
            return super.mouseClicked(event, twice);
        }

        @Override public List<? extends GuiEventListener> children() { return List.of(control, reset); }
        @Override public List<? extends NarratableEntry> narratables() { return List.of(control, reset); }
    }
}
