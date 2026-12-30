package com.evanchubbuck.manhunt;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;

public final class ManhuntMod implements ModInitializer {
    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                ManhuntCommands.register(dispatcher));
        ServerTickEvents.END_SERVER_TICK.register(ManhuntService::tick);
        ServerLifecycleEvents.SERVER_STARTED.register(ManhuntService::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            ManhuntService.onServerStopped(server);
            ManhuntNetwork.onServerStopped(server);
            LinkedHardcoreCompat.onServerStopped(server);
        });
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof EnderDragon dragon) ManhuntService.dragonLoaded(level.getServer(), dragon);
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            if (entity instanceof EnderDragon dragon) ManhuntService.dragonUnloaded(level.getServer(), dragon);
        });
        ServerLivingEntityEvents.AFTER_DEATH.register(ManhuntService::afterDeath);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                ManhuntService.onPlayerReady(handler.getPlayer()));
        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
            LinkedHardcoreCompat.afterRespawn(newPlayer, alive);
            ManhuntService.onPlayerReady(newPlayer);
        });
    }
}
