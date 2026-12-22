package sample.forge.event;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import sample.forge.config.GearConfig;
import sample.forge.init.ModItems;

public class GearEvents {
    private final Map<Player, Integer> gears = new HashMap<>();

    @SubscribeEvent(priority = EventPriority.HIGH)
    public void onHurt(LivingHurtEvent e) {
        LivingEntity victim = e.getEntity();
        if (victim instanceof Player p && !p.isCreative()) {
            int n = gears.getOrDefault(p, 0);
            if (n >= 9) {
                e.setCanceled(true);
                return;
            }
            e.setAmount(e.getAmount() * (1 - n * 0.1F));
        } else if (e.getSource().getEntity() instanceof Player) {
            e.setAmount((float) (e.getAmount() * GearConfig.SERVER.damage.get()));
        }
    }

    @SubscribeEvent
    public void onTick(TickEvent.PlayerTickEvent e) {
        if (e.phase != TickEvent.Phase.END || e.player.tickCount % 10 != 0) return;
        int n = 0;
        for (int i = 0; i < e.player.getInventory().getContainerSize(); i++) {
            ItemStack s = e.player.getInventory().getItem(i);
            if (s.is(ModItems.GEAR.get())) n += s.getCount();
        }
        if (n == 0) gears.remove(e.player);
        else gears.put(e.player, Math.min(n, 9));
        if (n > 32) e.player.addEffect(new MobEffectInstance(MobEffects.GLOWING, 20, 0));
    }

    @SubscribeEvent
    public void onCommands(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("gears").requires(s -> s.hasPermission(2)).then(Commands.argument("n", IntegerArgumentType.integer(0, 9)).executes(c -> {
            Player p = c.getSource().getPlayerOrException();
            Integer old = gears.put(p, IntegerArgumentType.getInteger(c, "n"));
            c.getSource().sendSuccess(() -> Component.literal(old + " -> " + gears.get(p)), true);
            return old == null ? 0 : old;
        })));
    }
}
