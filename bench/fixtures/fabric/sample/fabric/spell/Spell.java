package sample.fabric.spell;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

public sealed interface Spell permits Spell.Bolt, Spell.Shield, Spell.Chain {
    int cost();

    record Bolt(float damage, int cost) implements Spell {}

    record Shield(int ticks) implements Spell {
        @Override
        public int cost() {
            return ticks / 20;
        }
    }

    record Chain(Spell first, Spell then) implements Spell {
        @Override
        public int cost() {
            return first.cost() + then.cost();
        }
    }

    record Target(ServerPlayer caster, BlockPos pos) {
        double distance() {
            return caster.position().distanceTo(new Vec3(pos.getX(), pos.getY(), pos.getZ()));
        }
    }

    static String describe(Spell s) {
        return switch (s) {
            case Bolt(float d, int c) when d > 10 -> "heavy bolt/" + c;
            case Bolt b -> "bolt " + b.damage();
            case Shield(int t) -> "shield " + t / 20 + "s";
            case Chain(Bolt(var d, var c), Shield later) -> "bolt then shield " + (d + later.cost() + c);
            case Chain(Spell a, Spell b) -> describe(a) + " -> " + describe(b);
        };
    }

    default Spell then(Spell next) {
        return new Chain(this, next);
    }
}
