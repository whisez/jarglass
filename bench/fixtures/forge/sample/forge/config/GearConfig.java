package sample.forge.config;

import net.minecraftforge.common.ForgeConfigSpec;
import org.apache.commons.lang3.tuple.Pair;

public final class GearConfig {
    public static final Server SERVER;
    public static final ForgeConfigSpec SPEC;

    static {
        Pair<Server, ForgeConfigSpec> p = new ForgeConfigSpec.Builder().configure(Server::new);
        SERVER = p.getLeft();
        SPEC = p.getRight();
    }

    private GearConfig() {}

    public static class Server {
        public final ForgeConfigSpec.IntValue capacity, perTick;
        public final ForgeConfigSpec.DoubleValue damage;
        public final ForgeConfigSpec.BooleanValue explode;

        Server(ForgeConfigSpec.Builder b) {
            b.comment("Generator").push("generator");
            capacity = b.comment("Buffer size in FE").defineInRange("capacity", 50_000, 1, Integer.MAX_VALUE);
            perTick = b.defineInRange("perTick", 40, 1, 10_000);
            b.pop().push("combat");
            damage = b.comment("Damage multiplier", "1.0 = vanilla").defineInRange("damage", 1.0, 0.0, 10.0);
            explode = b.define("explode", false);
            b.pop();
        }
    }
}
