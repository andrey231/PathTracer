package dev.pathtracer.mc.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import dev.pathtracer.core.render.NgxRayReconstruction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

@Mixin(VulkanInstance.class)
public class VulkanInstanceMixin {
	private static final String COLORSPACE = "VK_EXT_swapchain_colorspace";
	@Shadow @Final private Set<String> enabledExtensions;

	@Inject(method = "getSupportedInstanceExtensions", at = @At("RETURN"))
	private void pathtracer$enableHdrFormats(CallbackInfoReturnable<Set<String>> cir) {
		if (cir.getReturnValue().contains(COLORSPACE)) enabledExtensions.add(COLORSPACE);
		String properties = "VK_KHR_get_physical_device_properties2";
		if (NgxRayReconstruction.requested() && cir.getReturnValue().contains(properties)) enabledExtensions.add(properties);
	}
}
