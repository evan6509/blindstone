package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.ping.ClientboundPongResponsePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Covers listener sends, direct Connection sends, and pending actions before the Netty dispatch. */
@Mixin(Connection.class)
public abstract class ConnectionMixin implements com.evanchubbuck.blindstone.runtime.PacketCompletion {
    @org.spongepowered.asm.mixin.Unique
    private final java.util.concurrent.atomic.AtomicBoolean blindstone$rejected = new java.util.concurrent.atomic.AtomicBoolean();

    @Override public boolean blindstone$markDisconnected() {
        return blindstone$rejected.compareAndSet(false, true);
    }

    @org.spongepowered.asm.mixin.Unique
    private void blindstone$recordRejection(BlindstoneRuntime runtime) {
        if (runtime != null && blindstone$markDisconnected()) runtime.recordRejection();
    }

    @Shadow private Channel channel;
    @Shadow public abstract PacketListener getPacketListener();
    @Shadow public abstract void disconnect(Component reason);
    @Shadow public abstract void flushChannel();

    @WrapMethod(method = "sendPacket")
    private void blindstone$filterBeforeChannelDispatch(Packet<?> packet, ChannelFutureListener callback,
            boolean flush, Operation<Void> original) {
        if (!(getPacketListener() instanceof ServerGamePacketListenerImpl game) || transportSafe(packet)) {
            original.call(packet, callback, flush);
            return;
        }
        // Listener ownership is final; do not even dereference the player's mutable level off-thread.
        var server = ((ServerCommonListenerAccess) game).blindstone$server();
        // No mutable world content or viewer state may be consulted from a channel/worker thread.
        if (!server.isSameThread()) {
            blindstone$recordRejection(BlindstoneRuntime.get(server));
            disconnect(Component.literal("Blindstone rejected a world packet sent outside the owning server thread."));
            complete(callback, new IllegalStateException("Unsafe asynchronous world packet"));
            return;
        }
        try {
            var runtime = BlindstoneRuntime.get(server);
            if (runtime == null) throw new IllegalStateException("Blindstone runtime is not ready");
            if (runtime.intercept(game.player, packet, callback, flush)) return;
            Packet<?> safe = runtime.filter(game.player, packet);
            if (safe == null) {
                // Even a concealed frame can be the flush boundary for earlier writes.
                if (flush) flushChannel();
                complete(callback, null);
            }
            else original.call(safe, callback, flush);
        } catch (RuntimeException failure) {
            blindstone$recordRejection(BlindstoneRuntime.get(server));
            org.slf4j.LoggerFactory.getLogger("blindstone").error("Outgoing protection failed for {}",packet.getClass().getSimpleName(),failure);
            disconnect(Component.literal("Blindstone stopped an unsafe packet; protection could not maintain this connection."));
            complete(callback, failure);
        }
    }

    private static boolean transportSafe(Packet<?> packet) {
        return packet instanceof ClientboundDisconnectPacket || packet instanceof ClientboundKeepAlivePacket
                || packet instanceof ClientboundPingPacket || packet instanceof ClientboundPongResponsePacket
                || packet instanceof ClientboundSystemChatPacket
                || packet instanceof ClientboundPlayerChatPacket;
    }

    private void complete(ChannelFutureListener callback, Throwable failure) {
        blindstone$complete(callback, failure);
    }

    public void blindstone$complete(ChannelFutureListener callback, Throwable failure) {
        if (callback == null) return;
        channel.eventLoop().execute(() -> {
            try { callback.operationComplete(failure == null ? channel.newSucceededFuture() : channel.newFailedFuture(failure)); }
            catch (Exception exception) { disconnect(Component.literal("Blindstone packet completion failed.")); }
        });
    }
}
