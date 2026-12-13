package dev.pathtracer.mc.mixin;

import dev.pathtracer.mc.PathTracer;
import net.minecraft.client.renderer.ScreenEffectRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ScreenEffectRenderer.class)
abstract class ScreenEffectRendererMixin {
	@Inject(method = "submitWater", at = @At("HEAD"), cancellable = true)
	private static void pathtracer$skipWaterOverlay(CallbackInfo ci) {
		if (PathTracer.get().drewWorld()) {
			ci.cancel();
		}
	}
}
