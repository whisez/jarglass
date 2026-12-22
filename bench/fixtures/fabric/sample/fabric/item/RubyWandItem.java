package sample.fabric.item;

import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import sample.fabric.RubyMod;
import sample.fabric.util.Rays;

public class RubyWandItem extends Item {
    private final int range;

    public RubyWandItem(Properties p, int range) {
        super(p);
        this.range = range;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (player.getCooldowns().isOnCooldown(this)) return InteractionResultHolder.pass(stack);
        Vec3 eye = player.getEyePosition();
        BlockPos hit = Rays.firstSolid(level, eye, player.getLookAngle(), range);
        if (hit == null) {
            player.displayClientMessage(Component.translatable("rubymod.wand.miss").withStyle(ChatFormatting.RED), true);
            return InteractionResultHolder.fail(stack);
        }
        BlockPos above = hit.above();
        if (!level.isClientSide && level.getBlockState(above).isAir()) {
            level.setBlock(above, Blocks.FIRE.defaultBlockState(), 3);
            level.playSound(null, above, SoundEvents.ANVIL_LAND, SoundSource.PLAYERS, 0.4F, 1.0F + level.random.nextFloat() * 0.2F);
            if (!player.isCreative()) stack.shrink(1);
        } else if (RubyMod.get().config().particles) {
            for (int i = 0; i < 12; i++) {
                double a = i * Math.PI / 6;
                level.addParticle(ParticleTypes.FLAME, above.getX() + 0.5 + Math.cos(a), above.getY() + 0.1, above.getZ() + 0.5 + Math.sin(a), 0, 0.02, 0);
            }
        }
        player.getCooldowns().addCooldown(this, player.isShiftKeyDown() ? 40 : 10);
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> lines, TooltipFlag flag) {
        lines.add(Component.translatable("rubymod.wand.range", range).withStyle(ChatFormatting.GRAY));
        if (flag.isAdvanced()) lines.add(Component.literal("x" + stack.getCount()).append(" / ").append(Component.literal("1")));
    }
}
