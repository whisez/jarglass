package sample.fabric.network;

import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import sample.fabric.RubyMod;

public record SpellPayload(String spell, int level, BlockPos target) implements CustomPacketPayload {
    public static final Type<SpellPayload> TYPE = new Type<>(RubyMod.id("spell"));
    public static final StreamCodec<RegistryFriendlyByteBuf, SpellPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, SpellPayload::spell,
            ByteBufCodecs.VAR_INT, SpellPayload::level,
            BlockPos.STREAM_CODEC, SpellPayload::target,
            SpellPayload::new);

    public SpellPayload {
        if (level < 0) level = 0;
    }

    @Override
    public Type<SpellPayload> type() {
        return TYPE;
    }
}
