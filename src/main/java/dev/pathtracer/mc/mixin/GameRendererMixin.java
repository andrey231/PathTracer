package dev.pathtracer.mc.mixin;

import dev.pathtracer.mc.PathTracer;
import dev.pathtracer.mc.ChunkBorderPass;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public class GameRendererMixin {
	@Inject(method = "extract", at = @At("HEAD"))
	private void pathtracer$resetVignette(CallbackInfo ci) {
		PathTracer.get().setVignetteTint(0);
	}

	@Inject(method = "render", at = @At("HEAD"))
	private void pathtracer$beginPresentation(CallbackInfo ci) {
		PathTracer.get().beginPresentationFrame();
	}

	@Inject(method = "renderLevel", at = @At("HEAD"))
	private void pathtracer$beginLevel(CallbackInfo ci) {
		PathTracer.get().beginWorldFrame();
	}

	@Inject(method = "renderLevel", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;render3dHud"))
	private void pathtracer$afterLevel(CallbackInfo ci) {
		PathTracer tracer = PathTracer.get();
		tracer.onWorldRendered((GameRenderer) (Object) this);
		if (tracer.drewWorld()) {
			((ChunkBorderPass.Access) Minecraft.getInstance().levelRenderer).pathtracer$drawChunkBorders();
		}
	}
}
