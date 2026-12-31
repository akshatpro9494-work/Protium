package dev.unifiedrenderer.integration.ui;

import dev.unifiedrenderer.settings.OptionSearch;
import dev.unifiedrenderer.settings.Page;
import net.minecraft.client.gui.components.AbstractWidget;

import java.util.function.Supplier;

/** One line of the settings: from the mod's own settings, from the game's options, or something to open. */
abstract class Option {
    final Page page;
    final String group, label, words, explanation;

    Option(Page page, String group, String label, String words, String explanation) {
        this.page = page;
        this.group = group;
        this.label = label;
        this.words = words;
        this.explanation = explanation;
    }

    /** @param changed after the player changed it */
    abstract AbstractWidget control(int width, Runnable changed);

    /** Whether it is not as it was delivered. */
    boolean changed() { return false; }
    void reset() {}

    /** Why it cannot be used now, or null. */
    String blocked() { return null; }

    /** Whether it can be reached at all; what a player cannot need is left out. */
    boolean shown() { return true; }

    OptionSearch.Words searched() { return new OptionSearch.Words(label, words + " " + group + " " + page.label, explanation); }

    /** Something to open. */
    static final class Action extends Option {
        private final Runnable action;
        private final String button;
        private final Supplier<String> blocked;

        Action(Page page, String group, String label, String words, String explanation, String button, Runnable action, Supplier<String> blocked) {
            super(page, group, label, words, explanation);
            this.button = button;
            this.action = action;
            this.blocked = blocked;
        }

        @Override AbstractWidget control(int width, Runnable changed) { return new Controls.Choice(width, label, () -> button, step -> action.run()); }
        @Override String blocked() { return blocked.get(); }
    }

    /** A switch that lives in the game and not in the mod's file, so that the game's own keys and this stay the same. */
    static final class Switch extends Option {
        private final Supplier<Boolean> on;
        private final java.util.function.Consumer<Boolean> set;
        private final boolean standard;

        Switch(Page page, String group, String label, String words, String explanation, boolean standard, Supplier<Boolean> on, java.util.function.Consumer<Boolean> set) {
            super(page, group, label, words, explanation);
            this.standard = standard;
            this.on = on;
            this.set = set;
        }

        @Override AbstractWidget control(int width, Runnable changed) {
            return new Controls.Choice(width, label, () -> Controls.onOff(on.get()), step -> {
                set.accept(!on.get());
                changed.run();
            });
        }
        @Override boolean changed() { return on.get() != standard; }
        @Override void reset() { set.accept(standard); }
    }

    /** One of the values that an option of the game has. */
    static final class Game<T> extends Option {
        private final net.minecraft.client.OptionInstance<T> option;
        private final java.util.List<T> values;
        private final java.util.function.Function<T, String> name;
        private final T standard;

        Game(Page page, String group, String label, String words, String explanation, net.minecraft.client.OptionInstance<T> option, java.util.List<T> values, T standard, java.util.function.Function<T, String> name) {
            super(page, group, label, words, explanation);
            this.option = option;
            this.values = values;
            this.standard = standard;
            this.name = name;
        }

        @Override AbstractWidget control(int width, Runnable changed) {
            return new Controls.Choice(width, label, () -> name.apply(option.get()), step -> {
                option.set(values.get(Math.floorMod(values.indexOf(option.get()) + step, values.size())));
                changed.run();
            });
        }
        @Override boolean changed() { return !option.get().equals(standard); }
        @Override void reset() { option.set(standard); }
    }
}
