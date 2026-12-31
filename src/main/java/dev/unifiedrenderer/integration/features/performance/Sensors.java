package dev.unifiedrenderer.integration.features.performance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reads the sensors of the computer, on a thread of its own. What it does not have is not a number. */
final class Sensors {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");

    record Reading(double cpuPercent, double cpuWatts, double gpuPercent, double gpuWatts, double gpuDegrees, double gpuMegahertz, double ram, double ramWhole, double vram, double vramWhole) {
        static final Reading NONE = new Reading(Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
    }

    private interface Source<T> { T open() throws Throwable; }

    private final GraphicsCard card;
    private final WindowsCounters counters;

    Sensors(String cardName) {
        card = open("graphics card", () -> new GraphicsCard(cardName));
        counters = open("processor", WindowsCounters::new);
    }

    private static <T> T open(String what, Source<T> source) {
        try { return source.open(); }
        catch (Throwable absent) {
            LOGGER.info("The sensors of the {} cannot be read: {}", what, absent.toString());
            return null;
        }
    }

    Reading read() {
        try {
            double[] ram = {Double.NaN, Double.NaN}, vram = ram;
            double cpuPercent = Double.NaN, cpuWatts = Double.NaN, gpuPercent = Double.NaN, gpuWatts = Double.NaN, degrees = Double.NaN, clock = Double.NaN;
            if (counters != null) {
                counters.next();
                cpuPercent = counters.percent();
                cpuWatts = counters.watts();
                ram = counters.memory();
            }
            if (card != null) {
                gpuPercent = card.percent();
                gpuWatts = card.watts();
                degrees = card.degrees();
                clock = card.megahertz();
                vram = card.memory();
            }
            return new Reading(cpuPercent, cpuWatts, gpuPercent, gpuWatts, degrees, clock, ram[0], ram[1], vram[0], vram[1]);
        } catch (Throwable failure) {
            LOGGER.warn("The sensors stopped answering", failure);
            return Reading.NONE;
        }
    }
}
