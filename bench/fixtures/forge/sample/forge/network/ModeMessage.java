package sample.forge.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;
import sample.forge.item.BatteryItem;

public record ModeMessage(InteractionHand hand, BatteryItem.Mode mode) {
    void encode(FriendlyByteBuf b) {
        b.writeVarInt(hand.ordinal()).writeUtf(mode.name());
    }

    static ModeMessage decode(FriendlyByteBuf b) {
        InteractionHand h = b.readVarInt() == 0 ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND;
        return new ModeMessage(h, BatteryItem.Mode.valueOf(b.readUtf()));
    }

    void handle(NetworkEvent.Context c) {
        ServerPlayer p = c.getSender();
        if (p == null) return;
        ItemStack s = p.getItemInHand(hand);
        if (s.getItem() instanceof BatteryItem) s.getOrCreateTag().putInt("Mode", mode.ordinal());
    }
}
