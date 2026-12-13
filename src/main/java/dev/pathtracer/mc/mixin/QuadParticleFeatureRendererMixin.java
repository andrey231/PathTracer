package dev.pathtracer.mc.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.pathtracer.mc.entity.EntityCapture;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(QuadParticleFeatureRenderer.class)
public class QuadParticleFeatureRendererMixin {
	@Redirect(method = "prepareGroup", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;buildLayer(Lnet/minecraft/client/particle/SingleQuadParticle$Layer;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V"))
	private void pathtracer$captureParticles(QuadParticleRenderState particles, SingleQuadParticle.Layer layer, VertexConsumer builder) {
		EntityCapture capture = EntityCapture.get();
		particles.buildLayer(layer, capture.isActive() ? capture.wrapParticles(layer, builder) : builder);
	}
}
