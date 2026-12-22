package sample.fabric.item;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import sample.fabric.RubyMod;
import sample.fabric.block.ModBlocks;

public final class ModItems {
    public static final Map<String, Item> ALL = new LinkedHashMap<>();
    public static final Item RUBY = register("ruby", Item::new, new Item.Properties());
    public static final RubyWandItem RUBY_WAND = register("ruby_wand", p -> new RubyWandItem(p, 24), new Item.Properties().stacksTo(1).fireResistant());
    public static final Item PEDESTAL = register("pedestal", p -> new BlockItem(ModBlocks.PEDESTAL, p), new Item.Properties());

    private ModItems() {}

    private static <T extends Item> T register(String name, Function<Item.Properties, T> factory, Item.Properties p) {
        T item = Registry.register(BuiltInRegistries.ITEM, RubyMod.id(name), factory.apply(p));
        ALL.put(name, item);
        return item;
    }

    public static void register() {
        RubyMod.LOG.info("{} items", ALL.size());
    }
}
