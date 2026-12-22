package sample.fabric;

import java.nio.file.Path;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sample.fabric.block.ModBlocks;
import sample.fabric.command.RubyCommand;
import sample.fabric.item.ModItems;
import sample.fabric.network.ModNetworking;
import sample.fabric.spell.SpellBook;
import sample.rubylib.Cooldowns;

public final class RubyMod implements ModInitializer {
    public static final String ID = "rubymod";
    public static final Logger LOG = LoggerFactory.getLogger(ID);
    private static RubyMod instance;

    private final SpellBook spells = new SpellBook(new Cooldowns<>());
    private ModConfig config = new ModConfig();

    @Override
    public void onInitialize() {
        instance = this;
        FabricLoader loader = FabricLoader.getInstance();
        Path file = loader.getConfigDir().resolve(ID + ".properties");
        config = ModConfig.load(file);
        ModBlocks.register();
        ModItems.register();
        ModNetworking.register(spells);
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> RubyCommand.register(dispatcher, spells));
        ServerTickEvents.END_SERVER_TICK.register(new TickHandler(config, spells)::onTick);
        LOG.info("{} loaded, {} spells, sodium: {}", ID, spells.size(), loader.isModLoaded("sodium"));
    }

    public static RubyMod get() {
        if (instance == null) throw new IllegalStateException("not initialized");
        return instance;
    }

    public static ResourceLocation id(String path) {
        return ResourceLocation.fromNamespaceAndPath(ID, path);
    }

    public ModConfig config() {
        return config;
    }
}
