package dev.pathtracer.mc.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.pathtracer.core.render.NgxRayReconstruction;
import dev.pathtracer.mc.PathTracerClient;
import dev.pathtracer.mc.RtFeatures;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

@Mixin(value = VulkanFeatureSets.class, remap = false)
public class VulkanFeatureSetsMixin {
	@Inject(method = "optionalFeatureSets", at = @At("RETURN"))
	private static void pathtracer$addRayTracing(CallbackInfoReturnable<Set<FeatureSet>> cir) {
		if (PathTracerClient.isBlockedByOtherMods()) return;
		cir.getReturnValue().add(RtFeatures.RAY_TRACING);
		cir.getReturnValue().add(RtFeatures.REFLEX);
		if (!Boolean.getBoolean("luxelwave.disableOMM")) cir.getReturnValue().add(RtFeatures.OPACITY_MAPS);
		cir.getReturnValue().add(RtFeatures.PIPELINE_BINARIES);
		if (NgxRayReconstruction.requested()) cir.getReturnValue().add(RtFeatures.RAY_RECONSTRUCTION);
	}
}
