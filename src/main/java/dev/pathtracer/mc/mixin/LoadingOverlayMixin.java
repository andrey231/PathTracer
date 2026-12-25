package dev.pathtracer.mc.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.pathtracer.mc.PathTracer;
import net.minecraft.client.gui.screens.LoadingOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LoadingOverlay.class)
abstract class LoadingOverlayMixin {
	@ModifyExpressionValue(method = "extractRenderState", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/server/packs/resources/ReloadInstance;getActualProgress()F"))
	private float pathtracer$loadingProgress(float vanilla) {
		return PathTracer.get().loadingProgress(vanilla);
	}
}
