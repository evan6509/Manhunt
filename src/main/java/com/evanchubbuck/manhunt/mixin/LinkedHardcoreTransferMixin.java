package com.evanchubbuck.manhunt.mixin;

import com.evanchubbuck.manhunt.LinkedHardcoreCompat;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

@Pseudo
@Mixin(targets = "dev.linkedhardcore.fabric.death.TransferCountdown", remap = false)
public abstract class LinkedHardcoreTransferMixin {
    // The companion validates the assignment and reservation before spectating the source.
    // An early return for a stale WAIT or PREPARE frame must leave the current hunt alone.
    private static final String SPECTATE = "Ldev/linkedhardcore/fabric/death/TransferCountdown;"
            + "spectateAll(Lnet/minecraft/server/MinecraftServer;)V";

    @Inject(method = "waitForServer", at = @At(value = "INVOKE", target = SPECTATE), remap = false)
    private void manhunt$waitForServer(MinecraftServer server, CallbackInfo ci) {
        LinkedHardcoreCompat.prepareTransfer(server);
    }

    @Inject(method = "start", at = @At(value = "INVOKE", target = SPECTATE), remap = false)
    private void manhunt$closeSource(MinecraftServer server, UUID token, CallbackInfo ci) {
        LinkedHardcoreCompat.prepareTransfer(server);
    }

    @Inject(method = "protect", at = @At("HEAD"), remap = false)
    private static void manhunt$respectCompanionHold(ServerPlayer player, CallbackInfo ci) {
        LinkedHardcoreCompat.cancelHunterRepair(player);
    }

    // Let Linked Hardcore persist admission and check its journal before enforcing our own latch.
    @Inject(method = "respawnOnJoin", at = @At("RETURN"), remap = false)
    private void manhunt$keepSourceClosed(ServerPlayer player, CallbackInfo ci) {
        if (LinkedHardcoreCompat.waiting(player.level().getServer())) {
            LinkedHardcoreCompat.holdPlayer(player);
        }
    }
}
