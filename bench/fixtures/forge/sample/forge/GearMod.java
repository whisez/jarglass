package sample.forge;

import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sample.forge.event.GearEvents;
import sample.forge.init.ModBlockEntities;
import sample.forge.init.ModBlocks;
import sample.forge.init.ModItems;
import sample.forge.network.GearNetwork;

@Mod(GearMod.ID)
public class GearMod {
    public static final String ID = "gearmod";
    public static final Logger LOG = LoggerFactory.getLogger(GearMod.class.getSimpleName());

    public GearMod() {
        IEventBus bus = FMLJavaModLoadingContext.get().getModEventBus();
        ModBlocks.BLOCKS.register(bus);
        ModItems.ITEMS.register(bus);
        ModBlockEntities.TYPES.register(bus);
        bus.addListener(this::setup);
        MinecraftForge.EVENT_BUS.register(new GearEvents());
    }

    private void setup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            GearNetwork.register();
            LOG.info("{} messages", GearNetwork.count());
        });
    }

    public static ResourceLocation id(String path) {
        return new ResourceLocation(ID, path);
    }
}
