package com.evanchubbuck.blindstone.gametest.mixin;

import com.mojang.authlib.services.MinecraftServicesDiscoveryService;
import java.net.Proxy;
import net.minecraft.server.Main;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Selects Authlib's offline discovery factory for the isolated GameTest mod. */
@Mixin(Main.class)
public abstract class OfflineServicesDiscoveryMixin {
    // Pin both signatures: a changed/missing startup invocation must fail Mixin application.
    @Redirect(
            method = "main([Ljava/lang/String;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/authlib/services/MinecraftServicesDiscoveryService;create(Ljava/net/Proxy;)Lcom/mojang/authlib/services/MinecraftServicesDiscoveryService;",
                    remap = false),
            require = 1,
            allow = 1)
    private static MinecraftServicesDiscoveryService blindstone$offlineDiscovery(Proxy proxy) {
        return MinecraftServicesDiscoveryService.createOffline(proxy);
    }
}
