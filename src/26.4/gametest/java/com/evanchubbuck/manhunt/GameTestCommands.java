package com.evanchubbuck.manhunt;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseContext;

final class GameTestCommands {
    private GameTestCommands() {}

    static int execute(String command, CommandSourceStack source) throws CommandSyntaxException {
        // Use the registered server tree and let tests inspect Brigadier failures directly.
        return source.getServer().getCommands().parseBox().parse(command, ParseContext.of(source))
                .unpack().executeAll(source, (context, success, result) -> {});
    }
}
