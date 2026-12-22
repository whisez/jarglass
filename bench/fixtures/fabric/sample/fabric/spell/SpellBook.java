package sample.fabric.spell;

import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import sample.rubylib.Cooldowns;

public class SpellBook {
    private final Map<String, Spell> byName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final Cooldowns<ServerPlayer> cooldowns;

    public SpellBook(Cooldowns<ServerPlayer> cooldowns) {
        this.cooldowns = cooldowns;
        Spell bolt = new Spell.Bolt(6, 10), shield = new Spell.Shield(200);
        byName.put("bolt", bolt);
        byName.put("shield", shield);
        byName.put("combo", bolt.then(shield).then(new Spell.Bolt(12.5F, 30)));
    }

    public int size() {
        return byName.size();
    }

    public Collection<String> names() {
        return byName.keySet();
    }

    public void tick(ServerPlayer p, int now) {
        cooldowns.expire(p, now);
    }

    /** @return an error key, or null when the spell was cast */
    public String cast(ServerPlayer caster, String name, int level, BlockPos pos) {
        Spell s = byName.get(name);
        if (s == null) return "unknown";
        int now = caster.tickCount;
        if (!cooldowns.tryUse(caster, now, s.cost() * Math.max(1, 5 - level))) return "cooldown";
        Spell.Target t = new Spell.Target(caster, pos);
        return t.distance() > 48 ? "range" : apply(s, t, level) ? null : "failed";
    }

    private boolean apply(Spell s, Spell.Target t, int level) {
        if (s instanceof Spell.Chain c) return apply(c.first(), t, level) & apply(c.then(), t, level);
        if (s instanceof Spell.Shield(int ticks)) {
            t.caster().addEffect(new MobEffectInstance(MobEffects.GLOWING, ticks + level * 20, level));
            return true;
        }
        int hit = 0;
        for (LivingEntity e : t.caster().serverLevel().getEntitiesOfClass(LivingEntity.class, new AABB(t.pos()).inflate(1 + level))) {
            if (e == t.caster()) continue;
            e.setHealth(Math.max(0, e.getHealth() - ((Spell.Bolt) s).damage()));
            hit++;
        }
        return hit > 0;
    }

    public String help() {
        return byName.entrySet().stream().map(e -> e.getKey() + ": " + Spell.describe(e.getValue())).collect(Collectors.joining("\n"));
    }
}
