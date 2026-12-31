package com.evanchubbuck.manhunt;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;

final class GameTestCommands {
    private GameTestCommands() {}

    static int execute(String command, CommandSourceStack source) throws CommandSyntaxException {
        return source.getServer().getCommands().getDispatcher().execute(command, source);
    }
}
