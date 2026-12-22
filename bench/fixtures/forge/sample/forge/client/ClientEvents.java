package sample.forge.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import sample.forge.GearMod;
import sample.forge.item.BatteryItem;

@OnlyIn(Dist.CLIENT)
@Mod.EventBusSubscriber(modid = GearMod.ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientEvents {
    private static float smooth;

    private ClientEvents() {}

    @SubscribeEvent
    static void tick(TickEvent e) {
        if (e.phase == TickEvent.Phase.START) smooth += (target() - smooth) * 0.2F;
    }

    private static float target() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return 0;
        ItemStack s = mc.player.getItemInHand(InteractionHand.MAIN_HAND);
        return s.getItem() instanceof BatteryItem ? s.getOrCreateTag().getInt("Energy") / 10_000F : 0;
    }

    static void render(GuiGraphics g) {
        if (smooth < 0.01F) return;
        int w = (int) (smooth * 60), x = g.guiWidth() / 2 - 30, y = g.guiHeight() - 60;
        g.fill(x - 1, y - 1, x + 61, y + 5, 0xC0000000);
        for (int i = 0; i < w; i++) g.fill(x + i, y, x + i + 1, y + 4, 0xFF000000 | 255 - i * 4 << 16 | i * 4 << 8);
    }
}
