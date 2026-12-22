package sample.fabric;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public class ModConfig {
    public int range = 24;
    public double power = 1.5;
    public boolean particles = true;
    public Mode mode = Mode.NORMAL;

    public enum Mode {
        PEACEFUL(0), NORMAL(1), CHAOS(3);

        public final int multiplier;

        Mode(int multiplier) {
            this.multiplier = multiplier;
        }

        static Mode parse(String s) {
            for (Mode m : values()) if (m.name().equalsIgnoreCase(s)) return m;
            return NORMAL;
        }
    }

    public static ModConfig load(Path file) {
        ModConfig c = new ModConfig();
        if (!Files.exists(file)) {
            c.save(file);
            return c;
        }
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(file)) {
            p.load(r);
            c.range = clamp(Integer.parseInt(p.getProperty("range", "24")), 1, 128);
            c.power = Double.parseDouble(p.getProperty("power", "1.5"));
            c.particles = !"false".equals(p.getProperty("particles"));
            c.mode = Mode.parse(p.getProperty("mode"));
        } catch (IOException | NumberFormatException e) {
            RubyMod.LOG.error("config could not be read, using defaults", e);
            return new ModConfig();
        }
        return c;
    }

    public void save(Path file) {
        Properties p = new Properties();
        p.setProperty("range", Integer.toString(range));
        p.setProperty("power", String.valueOf(power));
        p.setProperty("particles", particles ? "true" : "false");
        p.setProperty("mode", mode.name().toLowerCase());
        try {
            Files.createDirectories(file.getParent());
            try (Writer w = Files.newBufferedWriter(file)) {
                p.store(w, RubyMod.ID);
            }
        } catch (IOException e) {
            RubyMod.LOG.warn("config not saved: {}", e.getMessage());
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : Math.min(v, hi);
    }
}
