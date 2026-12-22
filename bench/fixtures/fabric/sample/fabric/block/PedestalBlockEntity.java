package sample.fabric.block;

import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

public class PedestalBlockEntity extends BlockEntity {
    private ItemStack stack = ItemStack.EMPTY;
    private int age;
    private String owner = "";

    public PedestalBlockEntity(BlockPos p, BlockState s) {
        super(ModBlocks.PEDESTAL_ENTITY, p, s);
    }

    static void serverTick(Level level, BlockPos pos, BlockState state, PedestalBlockEntity e) {
        if (++e.age % 20 != 0 || !state.getValue(PedestalBlock.LIT)) return;
        int pulled = 0;
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(state.getValue(PedestalBlock.CHARGE) + 1.5), i -> !i.getItem().isEmpty())) {
            if (!e.stack.isEmpty() && !item.getItem().is(e.stack.getItem())) continue;
            if (e.stack.isEmpty()) e.stack = item.getItem().copy();
            else e.stack.grow(item.getItem().getCount());
            item.discard();
            if (++pulled == 4) break;
        }
        if (pulled > 0) {
            e.setChanged();
            if (level instanceof ServerLevel sl) sl.sendParticles(ParticleTypes.HAPPY_VILLAGER, pos.getX() + 0.5, pos.getY() + 1.2, pos.getZ() + 0.5, pulled * 3, 0.3, 0.1, 0.3, 0);
        }
    }

    void swap(Player player, Direction side) {
        ItemStack held = player.getItemInHand(InteractionHand.MAIN_HAND);
        ItemStack old = stack;
        stack = held.copy();
        held.setCount(0);
        if (!old.isEmpty() && !player.getInventory().add(old)) Block.popResource(level, worldPosition.relative(side), old);
        owner = player.getName().getString();
        setChanged();
    }

    void drop() {
        if (level != null && !stack.isEmpty()) {
            Block.popResource(level, worldPosition, stack);
            stack = ItemStack.EMPTY;
        }
    }

    String describe() {
        return String.format(Locale.ROOT, "%s x%d (%s, %.1fs)", owner.isEmpty() ? "?" : owner, stack.getCount(), getBlockState().getValue(PedestalBlock.CHARGE), age / 20F);
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.saveAdditional(tag, registries);
        tag.putInt("Age", age);
        if (!owner.isEmpty()) tag.putString("Owner", owner);
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        age = tag.getInt("Age");
        owner = tag.contains("Owner") ? tag.getString("Owner") : "";
    }
}
