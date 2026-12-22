package sample.fabric.block;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import sample.fabric.RubyMod;

public final class ModBlocks {
    public static final PedestalBlock PEDESTAL = add("pedestal", new PedestalBlock(BlockBehaviour.Properties.of().strength(3.0F, 6.0F).sound(SoundType.STONE).lightLevel(s -> s.getValue(PedestalBlock.LIT) ? 12 : 0).noOcclusion()));
    public static final Block CRYSTAL = add("crystal", new CrystalBlock(BlockBehaviour.Properties.of().strength(0.4F).sound(SoundType.AMETHYST).randomTicks()));
    public static final BlockEntityType<PedestalBlockEntity> PEDESTAL_ENTITY = Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, RubyMod.id("pedestal"),
            BlockEntityType.Builder.of(PedestalBlockEntity::new, PEDESTAL).build(null));

    private ModBlocks() {}

    private static <B extends Block> B add(String name, B block) {
        return Registry.register(BuiltInRegistries.BLOCK, RubyMod.id(name), block);
    }

    public static void register() {}
}
