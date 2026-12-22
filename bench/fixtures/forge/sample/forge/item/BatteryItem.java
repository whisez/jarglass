package sample.forge.item;

import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import sample.forge.network.GearNetwork;
import sample.forge.network.ModeMessage;
import sample.forgelib.Format;

public class BatteryItem extends Item {
    public enum Mode {
        CHARGE, DISCHARGE, OFF;

        private static final Mode[] ALL = values();

        public Mode next() {
            return ALL[(ordinal() + 1) % ALL.length];
        }

        public static Mode of(CompoundTag t) {
            int i = t.getInt("Mode");
            return i >= 0 && i < ALL.length ? ALL[i] : OFF;
        }
    }

    private final int capacity;

    public BatteryItem(Properties p, int capacity) {
        super(p);
        this.capacity = capacity;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack s = player.getItemInHand(hand);
        Mode mode = Mode.of(s.getOrCreateTag());
        if (level.isClientSide) {
            if (player.isShiftKeyDown()) GearNetwork.CHANNEL.sendToServer(new ModeMessage(hand, mode.next()));
        } else {
            switch (mode) {
                case CHARGE -> add(s, 100);
                case DISCHARGE -> player.heal(add(s, -200) / -100F);
                default -> {
                    return InteractionResultHolder.pass(s);
                }
            }
        }
        return InteractionResultHolder.success(s);
    }

    private int add(ItemStack s, int n) {
        CompoundTag t = s.getOrCreateTag();
        int old = t.getInt("Energy"), now = Math.max(0, Math.min(capacity, old + n));
        t.putInt("Energy", now);
        return now - old;
    }

    @Override
    public void appendHoverText(ItemStack s, Level l, List<Component> lines, TooltipFlag f) {
        CompoundTag t = s.getOrCreateTag();
        lines.add(Component.literal(Format.si(t.getInt("Energy")) + " / " + Format.si(capacity) + " FE").withStyle(ChatFormatting.AQUA));
        if (f.isAdvanced()) lines.add(Component.literal(Mode.of(t).name().toLowerCase()));
    }
}
