package sample.fabric.network;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import sample.fabric.spell.SpellBook;

public final class ModNetworking {
    private ModNetworking() {}

    public static void register(SpellBook book) {
        PayloadTypeRegistry.playC2S().register(SpellPayload.TYPE, SpellPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(SpellPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            if (payload.target().distSqr(player.blockPosition()) > 64 * 64) return;
            player.serverLevel().getServer().getPlayerList();
            String error = book.cast(player, payload.spell(), payload.level(), payload.target());
            if (error != null) player.sendSystemMessage(Component.translatable("rubymod.spell." + error));
        });
    }
}
