package sample.forge.block;

import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.phys.BlockHitResult;
import sample.forge.init.ModBlockEntities;

public class GeneratorBlock extends Block implements EntityBlock {
    public static final BooleanProperty RUNNING = BooleanProperty.create("running");
    private static final Map<Item, Integer> FUEL = Map.of(Items.DIAMOND, 1600, Items.EMERALD, 800);

    public GeneratorBlock(Properties p) {
        super(p);
        registerDefaultState(stateDefinition.any().setValue(RUNNING, Boolean.FALSE));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> b) {
        b.add(RUNNING);
    }

    @Override
    public InteractionResult use(BlockState state, Level level, BlockPos pos, Player player, InteractionHand hand, BlockHitResult hit) {
        ItemStack held = player.getItemInHand(hand);
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof GeneratorBlockEntity)) return InteractionResult.PASS;
        GeneratorBlockEntity gen = (GeneratorBlockEntity) be;
        Integer ticks = FUEL.get(held.getItem());
        if (ticks == null) {
            if (hand == InteractionHand.OFF_HAND) return InteractionResult.PASS;
            if (!level.isClientSide) {
                float full = gen.fill();
                ChatFormatting c = full < 0.25F ? ChatFormatting.RED : full < 0.75F ? ChatFormatting.GOLD : ChatFormatting.GREEN;
                player.displayClientMessage(Component.literal(Math.round(full * 100) + "%").withStyle(c), true);
            }
            return InteractionResult.sidedSuccess(level.isClientSide);
        }
        if (level.isClientSide) {
            for (Direction d : Direction.values()) {
                if (d.getStepY() != 0) continue;
                level.addParticle(ParticleTypes.FLAME, pos.getX() + 0.5 + d.getStepX() * 0.6, pos.getY() + 0.5, pos.getZ() + 0.5 + d.getStepZ() * 0.6, 0, 0, 0);
            }
            return InteractionResult.SUCCESS;
        }
        if (gen.burn(ticks) && !player.isCreative()) held.shrink(1);
        return InteractionResult.CONSUME;
    }

    @Override
    public void neighborChanged(BlockState s, Level l, BlockPos p, Block b, BlockPos from, boolean moved) {
        super.neighborChanged(s, l, p, b, from, moved);
        if (l.getBlockEntity(p) instanceof GeneratorBlockEntity g) g.neighbours();
    }

    @Override
    public BlockEntity newBlockEntity(BlockPos p, BlockState s) {
        return new GeneratorBlockEntity(p, s);
    }

    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level l, BlockState s, BlockEntityType<T> t) {
        if (l.isClientSide() || t != ModBlockEntities.GENERATOR.get()) return null;
        return (level, pos, state, e) -> ((GeneratorBlockEntity) e).tick(level, pos, state);
    }
}
