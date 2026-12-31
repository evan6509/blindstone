package com.evanchubbuck.blindstone.mixin;

import net.minecraft.server.level.ThreadedLevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ThreadedLevelLightEngine.class)
public abstract class LightEngineMixin {
    @Shadow public abstract void tryScheduleUpdate();

    // This runs on the light executor after the task has actually been added.
    // A completion need not wait for the next main-thread chunk poll to wake
    // the engine. Vanilla coalesces wakeups and runs its ordered light passes.
    @Inject(method = "lambda$addTask$0", at = @At("RETURN"))
    private void blindstone$wakeForCompletion(@Coerce Object phase, Runnable task, CallbackInfo ci) {
        if (phase instanceof Enum<?> type && "POST_UPDATE".equals(type.name())) tryScheduleUpdate();
    }
}
