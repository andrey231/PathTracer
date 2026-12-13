package dev.pathtracer.mc.mixin;

import dev.pathtracer.mc.PathTracer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkSectionsToRender.class)
public class ChunkSectionsToRenderMixin {
	@Inject(method = "renderGroup", at = @At("HEAD"), cancellable = true)
	private void pathtracer$skipTerrain(CallbackInfo ci) {
		if (PathTracer.get().isActive()) ci.cancel();
	}

	@Inject(method = "renderOit", at = @At("HEAD"), cancellable = true)
	private void pathtracer$skipTerrainOit(CallbackInfo ci) {
		if (PathTracer.get().isActive()) ci.cancel();
	}
}
