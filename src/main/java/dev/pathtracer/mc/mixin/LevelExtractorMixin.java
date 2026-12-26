package dev.pathtracer.mc.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.pathtracer.mc.PathTracer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelExtractor.class)
public class LevelExtractorMixin {
	@WrapOperation(method = "extractVisibleEntities", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;isEntityVisible(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDFJ)Z"))
	private boolean pathtracer$includeReflectedEntities(LevelExtractor extractor, Entity entity, Frustum frustum,
			double x, double y, double z, float partialTick, long fadeDuration, Operation<Boolean> original) {
		if (original.call(extractor, entity, frustum, x, y, z, partialTick, fadeDuration)) return true;
		if (!(entity instanceof LivingEntity) || entity.distanceToSqr(x, y, z) > 32.0 * 32.0) return false;

		PathTracer tracer = PathTracer.get();
		return tracer.isActive() && tracer.specularGiEnabled() && !entity.isSpectator()
				&& !entity.isInvisible() && entity.shouldRender(x, y, z);
	}

	@Inject(method = "setSectionDirty(IIIZ)V", at = @At("HEAD"))
	private void pathtracer$sectionDirty(int x, int y, int z, boolean playerChanged, CallbackInfo ci) {
		PathTracer.get().world().markDirty(x, y, z, playerChanged);
	}
}
