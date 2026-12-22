package sample.fabric.block;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.IntegerProperty;

public class CrystalBlock extends Block {
    public static final IntegerProperty AGE = IntegerProperty.create("age", 0, 7);
    private static final Direction[] GROW = {Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};

    public CrystalBlock(Properties p) {
        super(p);
        registerDefaultState(stateDefinition.any().setValue(AGE, 0));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> b) {
        b.add(AGE);
    }

    @Override
    protected void neighborChanged(BlockState s, Level l, BlockPos p, Block b, BlockPos from, boolean moved) {
        if (!l.isClientSide && cluster(l, p, 65) > 64) l.scheduleTick(p, this, 2);
    }

    @Override
    protected void tick(BlockState s, ServerLevel l, BlockPos p, RandomSource r) {
        int age = s.getValue(AGE);
        if (age < 7) {
            l.setBlock(p, s.setValue(AGE, age + 1), 2);
            return;
        }
        Direction d = GROW[r.nextInt(GROW.length)];
        BlockPos to = p.relative(d);
        switch (d) {
            case UP:
                if (l.getBlockState(p.below()).is(this)) return;
                break;
            case NORTH, SOUTH:
                if (r.nextFloat() > 0.5F) to = to.above();
                break;
            default:
                if (!l.getBlockState(to.below()).is(Blocks.STONE)) return;
        }
        if (l.getBlockState(to).isAir()) l.setBlock(to, defaultBlockState(), 3);
    }

    private int cluster(Level l, BlockPos start, int limit) {
        Set<Long> seen = new HashSet<>();
        Deque<BlockPos> open = new ArrayDeque<>();
        open.add(start);
        int n = 0;
        while (!open.isEmpty() && n < limit) {
            BlockPos at = open.poll();
            if (!seen.add(at.asLong()) || !l.getBlockState(at).is(this)) continue;
            n++;
            for (Direction d : Direction.values()) open.add(at.relative(d));
        }
        return n;
    }
}
