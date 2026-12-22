package sample.fabric.block;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

public class PedestalBlock extends Block implements EntityBlock {
    public static final BooleanProperty LIT = BooleanProperty.create("lit");
    public static final IntegerProperty CHARGE = IntegerProperty.create("charge", 0, 3);
    private static final VoxelShape[] SHAPES = new VoxelShape[4];

    static {
        for (int i = 0; i < SHAPES.length; i++) SHAPES[i] = Shapes.or(box(1, 0, 1, 15, 3, 15), box(4, 3, 4, 12, 10 + i, 12));
    }

    public PedestalBlock(Properties p) {
        super(p);
        registerDefaultState(stateDefinition.any().setValue(LIT, false).setValue(CHARGE, 0));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> b) {
        b.add(LIT, CHARGE);
    }

    @Override
    protected VoxelShape getShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext c) {
        return SHAPES[s.getValue(CHARGE)];
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (!(level.getBlockEntity(pos) instanceof PedestalBlockEntity e)) return InteractionResult.PASS;
        if (level.isClientSide) return InteractionResult.SUCCESS;
        if (player.isShiftKeyDown()) {
            if (player instanceof ServerPlayer sp) sp.sendSystemMessage(Component.literal(e.describe()));
            return InteractionResult.CONSUME;
        }
        int next = (state.getValue(CHARGE) + 1) % 4;
        level.setBlock(pos, state.cycle(LIT).setValue(CHARGE, next), 3);
        e.swap(player, hit.getDirection());
        return InteractionResult.sidedSuccess(false);
    }

    @Override
    protected void onRemove(BlockState s, Level l, BlockPos p, BlockState now, boolean moved) {
        if (!s.is(now.getBlock()) && l.getBlockEntity(p) instanceof PedestalBlockEntity e) e.drop();
        super.onRemove(s, l, p, now, moved);
    }

    @Override
    public BlockEntity newBlockEntity(BlockPos p, BlockState s) {
        return new PedestalBlockEntity(p, s);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level l, BlockState s, BlockEntityType<T> t) {
        return t == ModBlocks.PEDESTAL_ENTITY && !l.isClientSide ? (BlockEntityTicker<T>) (BlockEntityTicker<PedestalBlockEntity>) PedestalBlockEntity::serverTick : null;
    }
}
