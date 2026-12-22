package sample.forge.network;

import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;
import sample.forge.GearMod;

public final class GearNetwork {
    private static final String VERSION = "1";
    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(GearMod.id("main"), () -> VERSION, VERSION::equals, VERSION::equals);
    private static int next;

    private GearNetwork() {}

    public static void register() {
        add(ModeMessage.class, ModeMessage::encode, ModeMessage::decode, ModeMessage::handle);
    }

    private static <M> void add(Class<M> c, BiConsumer<M, FriendlyByteBuf> enc, Function<FriendlyByteBuf, M> dec, BiConsumer<M, NetworkEvent.Context> h) {
        CHANNEL.registerMessage(next++, c, enc, dec, (M m, Supplier<NetworkEvent.Context> s) -> {
            NetworkEvent.Context ctx = s.get();
            ctx.enqueueWork(() -> h.accept(m, ctx));
            ctx.setPacketHandled(true);
        });
    }

    public static int count() {
        return next;
    }
}
