package sample.fabric.mixin;

import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = MinecraftServer.class, priority = 900)
public class MinecraftServerMixin {
    @Redirect(method = "tickServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;getTickCount()I", ordinal = 0))
    private int rubymod$ticks(MinecraftServer server) {
        return Math.max(server.getTickCount(), 1);
    }
}
