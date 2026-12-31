package dev.unifiedrenderer.integration.features.minimap;

import dev.unifiedrenderer.settings.Places;
import dev.unifiedrenderer.settings.WholeFile;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.GlobalPos;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * Where the player died last, until they are back at that block or five days of the game have passed. The game tells the place
 * but not the time, so that and the return are kept in a file, for each world.
 */
final class DeathPlace {
    static final long FORGOTTEN = 120_000;
    private static final Path FILE = Places.config("-deaths.properties");
    /** The place, the time and whether the player was back. */
    private static final Pattern KNOWN = Pattern.compile("(.+) (-?\\d{1,18}) (open|over)");

    private Properties file;
    private LocalPlayer seen;
    private boolean died;
    private GlobalPos place;
    private long time;
    private boolean over;

    /** Once per tick. */
    void look(Minecraft mc) {
        var player = mc.player;
        if (player != seen) {
            var last = player.getLastDeathLocation().orElse(null);
            String known = last == null ? null : file().getProperty(world(mc));
            var parts = KNOWN.matcher(known == null ? "" : known);
            boolean fresh = died || !parts.matches() || !parts.group(1).equals(text(last));
            place = last;
            if (last != null && fresh) {
                time = player.level().getGameTime();
                over = false;
                keep(mc);
            } else if (last != null) {
                time = Long.parseLong(parts.group(2));
                over = parts.group(3).equals("over");
            }
            seen = player;
            died = false;
        }
        died |= player.isDeadOrDying();
        if (place == null || over || died) return;
        long age = player.level().getGameTime() - time;
        if (age >= 0 && age <= FORGOTTEN && !(player.level().dimension() == place.dimension() && player.blockPosition().equals(place.pos()))) return;
        over = true;
        keep(mc);
    }

    /** The next world has a death of its own. */
    void left() {
        seen = null;
        place = null;
        died = false;
    }

    /** The place to show in this dimension, or null. */
    GlobalPos shown(LocalPlayer player) { return place != null && !over && player.level().dimension() == place.dimension() ? place : null; }

    private static String text(GlobalPos place) { return place.dimension().identifier() + " " + place.pos().getX() + " " + place.pos().getY() + " " + place.pos().getZ(); }

    private static String world(Minecraft mc) {
        var own = mc.getSingleplayerServer();
        if (own != null) return "world " + own.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize().getFileName();
        var server = mc.getCurrentServer();
        return "server " + (server == null ? "?" : server.ip);
    }

    private Properties file() {
        if (file != null) return file;
        file = new Properties();
        if (Files.exists(FILE)) try (var in = Files.newBufferedReader(FILE)) { file.load(in); }
        catch (IOException | IllegalArgumentException unreadable) { LoggerFactory.getLogger("protium").warn("The places of deaths cannot be read", unreadable); }
        return file;
    }

    private void keep(Minecraft mc) {
        file().setProperty(world(mc), text(place) + " " + time + (over ? " over" : " open"));
        try {
            var text = new StringWriter();
            file.store(text, "Where the player died last in each world, for the minimap");
            WholeFile.replace(FILE, text.toString().getBytes(StandardCharsets.UTF_8));
        }
        catch (IOException failure) { LoggerFactory.getLogger("protium").warn("The place of the death cannot be kept", failure); }
    }
}
