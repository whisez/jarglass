package sample.forge.init;

import net.minecraft.world.item.Item;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;
import sample.forge.GearMod;
import sample.forge.item.BatteryItem;

public final class ModItems {
    public static final DeferredRegister<Item> ITEMS = DeferredRegister.create(ForgeRegistries.ITEMS, GearMod.ID);
    public static final RegistryObject<Item> GEAR = ITEMS.register("gear", () -> new Item(new Item.Properties()));
    public static final RegistryObject<BatteryItem> BATTERY = ITEMS.register("battery", () -> new BatteryItem(new Item.Properties().stacksTo(1), 10_000));

    private ModItems() {}
}
