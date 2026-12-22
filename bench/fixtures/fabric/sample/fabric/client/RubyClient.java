package sample.fabric.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import sample.fabric.network.SpellPayload;

@Environment(EnvType.CLIENT)
public class RubyClient implements ClientModInitializer {
    private static final KeyMapping CAST = new KeyMapping("key.rubymod.cast", 82, "category.rubymod");
    private final SpellHud hud = new SpellHud();

    @Override
    public void onInitializeClient() {
        HudRenderCallback.EVENT.register(hud);
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(Minecraft mc) {
        if (mc.player == null || mc.level == null) return;
        while (CAST.consumeClick()) {
            ClientPlayNetworking.send(new SpellPayload(hud.selected(), 1, mc.player.blockPosition()));
            hud.flash(mc.level.getGameTime());
        }
    }
}
