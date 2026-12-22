package sample.fabric.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import sample.fabric.item.ModItems;
import sample.fabric.mixin.MinecraftServerAccessor;
import sample.fabric.spell.SpellBook;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

public final class RubyCommand {
    private static final SimpleCommandExceptionType FULL = new SimpleCommandExceptionType(Component.translatable("rubymod.command.full"));

    private RubyCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> d, SpellBook book) {
        d.register(literal("ruby")
                .requires(s -> s.hasPermission(2))
                .then(literal("give").then(argument("count", IntegerArgumentType.integer(1, 64)).executes(RubyCommand::give)))
                .then(literal("cast").then(argument("spell", StringArgumentType.word())
                        .suggests((c, b) -> {
                            for (String n : book.names()) if (n.startsWith(b.getRemaining().toLowerCase())) b.suggest(n);
                            return b.buildFuture();
                        })
                        .executes(c -> {
                            ServerPlayer p = c.getSource().getPlayerOrException();
                            String error = book.cast(p, StringArgumentType.getString(c, "spell"), 1, p.blockPosition());
                            if (error == null) return Command.SINGLE_SUCCESS;
                            c.getSource().sendFailure(Component.literal(error));
                            return 0;
                        })))
                .then(literal("help").executes(c -> {
                    c.getSource().sendSuccess(() -> Component.literal(book.help()), false);
                    return book.size();
                }))
                .then(literal("uptime").executes(c -> {
                    int ticks = ((MinecraftServerAccessor) c.getSource().getServer()).rubymod$tickCount();
                    c.getSource().sendSuccess(() -> Component.literal(ticks / 20 / 60 + ":" + ticks / 20 % 60), true);
                    return ticks;
                })));
    }

    private static int give(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        int n = IntegerArgumentType.getInteger(c, "count");
        ServerPlayer p = c.getSource().getPlayerOrException();
        if (!p.getInventory().add(new ItemStack(ModItems.RUBY, n))) throw FULL.create();
        return n;
    }
}
