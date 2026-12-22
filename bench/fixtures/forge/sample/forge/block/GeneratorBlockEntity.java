package sample.forge.block;

import java.util.EnumMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.common.capabilities.ICapabilityProvider;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.energy.EnergyStorage;
import net.minecraftforge.energy.IEnergyStorage;
import sample.forge.config.GearConfig;
import sample.forge.init.ModBlockEntities;

public class GeneratorBlockEntity extends BlockEntity implements ICapabilityProvider {
    private int burning;
    private final Buffer buffer = new Buffer(GearConfig.SERVER.capacity.get());
    private final Map<Direction, LazyOptional<IEnergyStorage>> cached = new EnumMap<>(Direction.class);
    private LazyOptional<IEnergyStorage> self = LazyOptional.of(() -> buffer);

    private final class Buffer extends EnergyStorage {
        Buffer(int capacity) {
            super(capacity, 0, 256);
        }

        void generate(int n) {
            int before = energy;
            energy = Math.min(capacity, energy + n);
            if (energy != before) setChanged();
        }

        void set(int n) {
            energy = n;
        }
    }

    public GeneratorBlockEntity(BlockPos p, BlockState s) {
        super(ModBlockEntities.GENERATOR.get(), p, s);
    }

    void tick(Level level, BlockPos pos, BlockState state) {
        boolean was = burning > 0;
        if (was) {
            burning--;
            buffer.generate(GearConfig.SERVER.perTick.get());
        }
        for (Direction d : Direction.values()) {
            if (buffer.getEnergyStored() == 0) break;
            LazyOptional<IEnergyStorage> o = cached.computeIfAbsent(d, k -> level.getBlockEntity(pos.relative(k)) instanceof ICapabilityProvider p ? p.getCapability(ForgeCapabilities.ENERGY, k.getOpposite()) : LazyOptional.empty());
            o.ifPresent(target -> {
                if (!target.canReceive()) return;
                int sent = target.receiveEnergy(buffer.extractEnergy(256, true), false);
                buffer.extractEnergy(sent, false);
            });
        }
        if (was != burning > 0) level.setBlock(pos, state.setValue(GeneratorBlock.RUNNING, !was), 3);
    }

    boolean burn(int ticks) {
        if (burning > 0) return false;
        burning += ticks;
        setChanged();
        return true;
    }

    void neighbours() {
        cached.clear();
    }

    float fill() {
        return buffer.getEnergyStored() / (float) buffer.getMaxEnergyStored();
    }

    @Override
    public <T> LazyOptional<T> getCapability(Capability<T> c, Direction side) {
        if (side != Direction.UP) {
            LazyOptional<T> r = ForgeCapabilities.ENERGY.orEmpty(c, self);
            if (r != null) return r;
        }
        return LazyOptional.empty();
    }

    @Override
    public void load(CompoundTag tag) {
        super.load(tag);
        burning = tag.getInt("Burning");
        CompoundTag e = tag.getCompound("Energy");
        if (e.contains("Stored")) buffer.set(e.getInt("Stored"));
    }

    @Override
    protected void saveAdditional(CompoundTag tag) {
        super.saveAdditional(tag);
        tag.putInt("Burning", burning);
        CompoundTag e = new CompoundTag();
        e.putInt("Stored", buffer.getEnergyStored());
        tag.put("Energy", e);
    }

    public void invalidate() {
        self.invalidate();
        self = LazyOptional.empty();
    }
}
