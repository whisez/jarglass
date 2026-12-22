package sample.fabric;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import sample.fabric.item.ModItems;
import sample.fabric.spell.SpellBook;

final class TickHandler {
    private final ModConfig config;
    private final SpellBook spells;
    private final Map<ServerPlayer, Integer> charge = new HashMap<>();
    private UUID last;

    TickHandler(ModConfig config, SpellBook spells) {
        this.config = config;
        this.spells = spells;
    }

    void onTick(MinecraftServer server) {
        int now = server.getTickCount();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            spells.tick(p, now);
            ItemStack held = p.getMainHandItem();
            if (held.isEmpty() || !held.is(ModItems.RUBY_WAND)) {
                charge.remove(p);
                continue;
            }
            int c = charge.merge(p, p.isShiftKeyDown() ? 2 : 1, Integer::sum);
            if (c % 40 == 0) p.addEffect(new MobEffectInstance(MobEffects.NIGHT_VISION, 300, 0));
            if (c >= 200) {
                charge.put(p, 0);
                p.displayClientMessage(Component.translatable("rubymod.charged", c / 20).withStyle(ChatFormatting.GOLD), true);
            }
        }
        if (now % 6000 == 0 && config.mode != ModConfig.Mode.PEACEFUL) {
            server.getPlayerList().getPlayers().stream()
                    .filter(p -> p.getHealth() > 0 && !p.isCreative())
                    .min(Comparator.comparingDouble(LivingEntity::getHealth))
                    .ifPresent(p -> {
                        p.heal(config.mode.multiplier * 2.0F);
                        last = UUID.nameUUIDFromBytes(p.getName().getString().getBytes());
                    });
        }
    }

    UUID last() {
        return last;
    }
}
