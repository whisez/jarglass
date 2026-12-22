package sample.fabric.client;

import java.util.List;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;

final class SpellHud implements HudRenderCallback {
    private static final List<String> SPELLS = List.of("bolt", "shield", "combo");
    private static final int WIDTH = 80;
    private long flashed = Long.MIN_VALUE;
    private int index;

    String selected() {
        return SPELLS.get(index);
    }

    void flash(long now) {
        flashed = now;
        index = (index + 1) % SPELLS.size();
    }

    @Override
    public void onHudRender(GuiGraphics g, DeltaTracker t) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        float partial = t.getGameTimeDeltaPartialTick(true);
        float age = mc.level.getGameTime() - flashed + partial;
        int alpha = (int) (255 * Math.max(0.35F, 1 - age / 20F));
        int x = g.guiWidth() - WIDTH - 4, y = 4;
        for (int i = 0; i < SPELLS.size(); i++) {
            String s = SPELLS.get(i);
            boolean on = i == index;
            g.fill(x, y, x + WIDTH, y + mc.font.lineHeight + 3, alpha << 24 | (on ? 0x802020 : 0x101010));
            g.drawString(mc.font, s, x + (WIDTH - mc.font.width(s)) / 2, y + 2, on ? 0xFFFFFF : 0xA0A0A0);
            y += mc.font.lineHeight + 4;
        }
    }
}
