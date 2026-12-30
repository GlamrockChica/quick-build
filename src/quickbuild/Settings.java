package quickbuild;

import java.nio.file.*;
import java.util.Properties;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.layouts.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** The settings, kept in config/quick-build.properties, and the screen for them. */
public final class Settings {
    public enum Ghost {
        SPAWNER("Spinning"), FAINT("Faint blocks"), OFF("Off");
        final String label;
        Ghost(String l) { label = l; }
    }
    public static Ghost ghost = Ghost.SPAWNER;
    public static boolean grid = true, through = true, spin = true, toggle = false, hollow = false, flat = false, replace = false, autoOff = true;
    public static double faint = 0.4, size = 0.45;

    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("quick-build.properties");

    static void load() {
        if (!Files.exists(FILE)) return;
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(FILE)) {
            p.load(in);
            ghost = Ghost.valueOf(p.getProperty("ghost", ghost.name()));
            grid = Boolean.parseBoolean(p.getProperty("grid", "true"));
            through = Boolean.parseBoolean(p.getProperty("through", "true"));
            spin = Boolean.parseBoolean(p.getProperty("spin", "true"));
            toggle = Boolean.parseBoolean(p.getProperty("toggle", "false"));
            hollow = Boolean.parseBoolean(p.getProperty("hollow", "false"));
            flat = Boolean.parseBoolean(p.getProperty("flat", "false"));
            replace = Boolean.parseBoolean(p.getProperty("replace", "false"));
            autoOff = Boolean.parseBoolean(p.getProperty("autoOff", "true"));
            faint = Math.clamp(Double.parseDouble(p.getProperty("faint", "0.4")), 0.1, 0.9);
            size = Math.clamp(Double.parseDouble(p.getProperty("size", "0.45")), 0.2, 0.8);
        } catch (Exception e) { System.err.println("[quick-build] couldn't read the settings: " + e); }
    }

    static void save() {
        Properties p = new Properties();
        p.setProperty("ghost", ghost.name()); p.setProperty("grid", "" + grid); p.setProperty("through", "" + through);
        p.setProperty("spin", "" + spin); p.setProperty("faint", "" + faint); p.setProperty("size", "" + size);
        p.setProperty("toggle", "" + toggle); p.setProperty("flat", "" + flat); p.setProperty("replace", "" + replace); p.setProperty("hollow", "" + hollow); p.setProperty("autoOff", "" + autoOff);
        try (var out = Files.newBufferedWriter(FILE)) { p.store(out, "Quick Build"); }
        catch (Exception e) { System.err.println("[quick-build] couldn't save the settings: " + e); }
    }

    /** A slider that shows a percentage. */
    private static final class Percent extends AbstractSliderButton {
        final String name; final double lo, hi; final java.util.function.DoubleConsumer set;
        Percent(String name, double lo, double hi, double now, java.util.function.DoubleConsumer set) {
            super(0, 0, 170, 20, Component.empty(), (now - lo) / (hi - lo));
            this.name = name; this.lo = lo; this.hi = hi; this.set = set; updateMessage();
        }
        private double real() { return lo + value * (hi - lo); }
        @Override protected void updateMessage() { setMessage(Component.literal(name + ": " + Math.round(real() * 100) + "%")); }
        @Override protected void applyValue() { set.accept(real()); }
    }

    public static final class Page extends Screen {
        private final Screen back;
        private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this);
        public Page(Screen back) { super(Component.literal("Quick Build")); this.back = back; }

        @Override protected void init() {
            layout.addTitleHeader(title, font);
            GridLayout.RowHelper g = layout.addToContents(new GridLayout().spacing(6)).createRowHelper(2);
            g.addChild(CycleButton.<Boolean>builder(x -> Component.literal(x ? "Tap on/off" : "Hold"), toggle).withValues(false, true)
                .create(0, 0, 170, 20, Component.literal("Keys"), (b, x) -> toggle = x));
            g.addChild(CycleButton.<Boolean>builder(x -> Component.literal(x ? "Turn off" : "Stay on"), autoOff).withValues(true, false)
                .create(0, 0, 170, 20, Component.literal("After each box"), (b, x) -> autoOff = x));
            g.addChild(CycleButton.<Boolean>builder(x -> Component.literal(x ? "Flat, then height" : "Any two"), flat).withValues(false, true)
                .create(0, 0, 170, 20, Component.literal("Corners"), (b, x) -> flat = x));
            g.addChild(CycleButton.<Boolean>builder(x -> Component.literal(x ? "Replace" : "Leave"), replace).withValues(false, true)
                .create(0, 0, 170, 20, Component.literal("Blocks in the way"), (b, x) -> replace = x));
            g.addChild(CycleButton.<Ghost>builder(x -> Component.literal(x.label), ghost).withValues(Ghost.values())
                .create(0, 0, 170, 20, Component.literal("Preview"), (b, x) -> ghost = x));
            g.addChild(CycleButton.onOffBuilder(spin).create(0, 0, 170, 20, Component.literal("Spin"), (b, x) -> spin = x));
            g.addChild(new Percent("Spinning block size", 0.2, 0.8, size, x -> size = x));
            g.addChild(new Percent("Faint block strength", 0.1, 0.9, faint, x -> faint = x));
            g.addChild(CycleButton.onOffBuilder(grid).create(0, 0, 170, 20, Component.literal("Outline every block"), (b, x) -> grid = x));
            g.addChild(CycleButton.onOffBuilder(through).create(0, 0, 170, 20, Component.literal("Outline through walls"), (b, x) -> through = x));
            layout.addToFooter(Button.builder(CommonComponents.GUI_DONE, b -> onClose()).width(200).build());
            layout.visitWidgets(this::addRenderableWidget);
            repositionElements();
        }
        @Override protected void repositionElements() { layout.arrangeElements(); }
        @Override public void onClose() { save(); minecraft.gui.setScreen(back); }
    }
}
