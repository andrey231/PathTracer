package dev.pathtracer.mc.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.pathtracer.mc.entity.EntityCapture;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RenderTypeFeatureRenderer.class)
public class RenderTypeFeatureRendererMixin {
	@Inject(method = "getVertexBuilder", at = @At("RETURN"), cancellable = true)
	private void pathtracer$capture(RenderType renderType, CallbackInfoReturnable<VertexConsumer> cir) {
		EntityCapture capture = EntityCapture.get();
		if (capture.isActive()) {
			cir.setReturnValue(capture.wrap((RenderTypeFeatureRenderer<?>) (Object) this, renderType, cir.getReturnValue()));
		}
	}
}
