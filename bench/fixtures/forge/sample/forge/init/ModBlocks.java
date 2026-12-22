package sample.forge.init;

import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;
import sample.forge.GearMod;
import sample.forge.block.GeneratorBlock;

public final class ModBlocks {
    public static final DeferredRegister<Block> BLOCKS = DeferredRegister.create(ForgeRegistries.BLOCKS, GearMod.ID);

    public static final RegistryObject<GeneratorBlock> GENERATOR = block("generator",
            () -> new GeneratorBlock(BlockBehaviour.Properties.of().strength(3.5F).requiresCorrectToolForDrops().lightLevel(litLevel(GeneratorBlock.RUNNING, 13))),
            b -> new BlockItem(b, new Item.Properties().stacksTo(16)));
    public static final RegistryObject<Block> CASING = block("casing", () -> new Block(BlockBehaviour.Properties.of().strength(2, 8).sound(SoundType.STONE)), b -> new BlockItem(b, new Item.Properties()));

    private ModBlocks() {}

    private static <B extends Block, I extends Item> RegistryObject<B> block(String name, Supplier<? extends B> block, Function<? super B, ? extends I> item) {
        RegistryObject<B> r = BLOCKS.register(name, block);
        ModItems.ITEMS.register(name, () -> item.apply(r.get()));
        return r;
    }

    private static ToIntFunction<BlockState> litLevel(BooleanProperty p, int level) {
        return s -> s.getValue(p) ? level : 0;
    }
}
