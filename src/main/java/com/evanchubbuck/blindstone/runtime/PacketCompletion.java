package com.evanchubbuck.blindstone.runtime;

import io.netty.channel.ChannelFutureListener;

/** Completes intentionally suppressed/deferred transport frames without generating network traffic. */
public interface PacketCompletion {
    /** A direct gate rejection can also surface as a failed deferred publication. */
    boolean blindstone$markDisconnected();
    void blindstone$complete(ChannelFutureListener callback, Throwable failure);
}
