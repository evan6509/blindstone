package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.HookReadiness;
import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalBooleanRef;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Release a mining prediction only after the matching server update is on the wire. */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class MiningAcknowledgementMixin implements HookReadiness.RequiredHook {
    @Shadow private int ackBlockChangesUpTo;

    // This call site is after vanilla's server-thread and client-loaded checks.
    @Inject(method = "handlePlayerAction", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/server/level/ServerPlayerGameMode;handleBlockBreakAction(Lnet/minecraft/core/BlockPos;Lnet/minecraft/network/protocol/game/ServerboundPlayerActionPacket$Action;Lnet/minecraft/core/Direction;II)V"))
    private void blindstone$beforeBreak(ServerboundPlayerActionPacket packet, CallbackInfo ci,
            @Share("freshBreak") LocalBooleanRef eligible) {
        if (ackBlockChangesUpTo != -1) return;
        var action = packet.getAction();
        if (action != ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK
                && action != ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK) return;
        var player = ((ServerGamePacketListenerImpl) (Object) this).player;
        var runtime = BlindstoneRuntime.get(player.level().getServer());
        eligible.set(runtime != null && runtime.canExpediteBreak(player));
    }

    @WrapOperation(method = "handlePlayerAction", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;ackBlockChangesUpTo(I)V"))
    private void blindstone$acknowledgePublishedBreak(ServerGamePacketListenerImpl listener, int sequence,
            Operation<Void> original, @Local(argsOnly = true) ServerboundPlayerActionPacket packet,
            @Share("freshBreak") LocalBooleanRef eligible) {
        // Acknowledgements are cumulative. Never pull a pending use or placement forward.
        boolean single = eligible.get() && ackBlockChangesUpTo == -1;
        original.call(listener, sequence);
        if (!single || ackBlockChangesUpTo != sequence || !listener.isAcceptingMessages()) return;
        var player = listener.player;
        var runtime = BlindstoneRuntime.get(player.level().getServer());
        if (player.connection != listener || runtime == null || !runtime.publishedBreak(player, packet.getPos())) return;
        listener.send(new ClientboundBlockChangedAckPacket(sequence));
        ackBlockChangesUpTo = -1;
        ((ServerCommonListenerAccess) listener).blindstone$connection().flushChannel();
    }
}
