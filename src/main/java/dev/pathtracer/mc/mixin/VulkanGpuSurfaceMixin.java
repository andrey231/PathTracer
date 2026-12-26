package dev.pathtracer.mc.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.pathtracer.core.render.HdrPresenter;
import dev.pathtracer.core.vk.VkCtx;
import dev.pathtracer.mc.HdrDisplay;
import dev.pathtracer.mc.PathTracer;
import dev.pathtracer.mc.PathTracerClient;
import dev.pathtracer.mc.Reflex;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.sdl.SDLProperties.SDL_GetFloatProperty;
import static org.lwjgl.sdl.SDLVideo.SDL_GetWindowProperties;
import static org.lwjgl.sdl.SDLVideo.SDL_PROP_WINDOW_HDR_HEADROOM_FLOAT;
import static org.lwjgl.sdl.SDLVideo.SDL_PROP_WINDOW_SDR_WHITE_LEVEL_FLOAT;
import org.lwjgl.vulkan.*;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.EXTSwapchainColorspace.VK_COLOR_SPACE_EXTENDED_SRGB_LINEAR_EXT;
import static org.lwjgl.vulkan.KHRSurface.*;
import static org.lwjgl.vulkan.VK13.*;

@Mixin(VulkanGpuSurface.class)
public class VulkanGpuSurfaceMixin {
	@Shadow @Final private VulkanDevice device;
	@Shadow @Final private long surface;
	@Shadow @Final private int swapchainImageFormat;
	@Unique private boolean pathtracer$requested;
	@Unique private boolean pathtracer$supported;
	@Unique private boolean pathtracer$hdr;
	@Unique private HdrPresenter pathtracer$presenter;
	@Unique private int pathtracer$windowProperties;
	@Unique private Reflex.Mode pathtracer$reflexRequest = Reflex.Mode.OFF;
	@Unique private Reflex pathtracer$reflex;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void pathtracer$trackWindow(VulkanDevice device, long windowHandle, CallbackInfo ci) {
		pathtracer$windowProperties = SDL_GetWindowProperties(windowHandle);
	}

	@Inject(method = "configure", at = @At("HEAD"))
	private void pathtracer$chooseHdr(GpuSurface.Configuration config, CallbackInfo ci) {
		pathtracer$requested = PathTracer.get().hdrRequested();
		pathtracer$supported = pathtracer$supportsHdr();
		pathtracer$hdr = pathtracer$requested && pathtracer$supported;
	}

	@Unique
	private boolean pathtracer$supportsHdr() {
		VkPhysicalDevice physical = device.vkDevice().getPhysicalDevice();
		if (!physical.getInstance().getCapabilities().VK_EXT_swapchain_colorspace) return false;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			int format = VK_FORMAT_R16G16B16A16_SFLOAT;
			var props = VkFormatProperties.calloc(stack);
			vkGetPhysicalDeviceFormatProperties(physical, format, props);
			int required = VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT | VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT;
			if ((props.optimalTilingFeatures() & required) != required) return false;
			var capabilities = VkSurfaceCapabilitiesKHR.calloc(stack);
			if (vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physical, surface, capabilities) != VK_SUCCESS
					|| (capabilities.supportedUsageFlags() & VK_IMAGE_USAGE_TRANSFER_DST_BIT) == 0) return false;
			var count = stack.mallocInt(1);
			if (vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface, count, null) != VK_SUCCESS || count.get(0) == 0) return false;
			var formats = VkSurfaceFormatKHR.calloc(count.get(0), stack);
			if (vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface, count, formats) != VK_SUCCESS) return false;
			for (int i = 0; i < count.get(0); i++) {
				var candidate = formats.get(i);
				if (candidate.format() == format && candidate.colorSpace() == VK_COLOR_SPACE_EXTENDED_SRGB_LINEAR_EXT) return true;
			}
			return false;
		}
	}

	@ModifyArg(method = "configure", at = @At(value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageFormat(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"))
	private int pathtracer$format(int original) {
		return pathtracer$hdr ? VK_FORMAT_R16G16B16A16_SFLOAT : original;
	}

	@ModifyArg(method = "configure", at = @At(value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageColorSpace(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"))
	private int pathtracer$colorSpace(int original) {
		return pathtracer$hdr ? VK_COLOR_SPACE_EXTENDED_SRGB_LINEAR_EXT : original;
	}

	@WrapOperation(method = "configure", at = @At(value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkCreateSwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
	private int pathtracer$fallback(VkDevice vkDevice, VkSwapchainCreateInfoKHR info, VkAllocationCallbacks allocator, LongBuffer swapchain,
									Operation<Integer> original) {
		pathtracer$reflexRequest = PathTracer.get().reflexMode();
		Reflex.Mode mode = vkDevice.getCapabilities().VK_NV_low_latency2 ? pathtracer$reflexRequest : Reflex.Mode.OFF;
		if (mode != Reflex.Mode.OFF) {
			long previous = info.pNext();
			try (MemoryStack stack = MemoryStack.stackPush()) {
				var latency = VkSwapchainLatencyCreateInfoNV.calloc(stack).sType$Default().latencyModeEnable(true).pNext(previous);
				info.pNext(latency.address());
				int result = pathtracer$createSwapchain(vkDevice, info, allocator, swapchain, original);
				if (result == VK_SUCCESS) {
					pathtracer$reflex = new Reflex(vkDevice, swapchain.get(0), mode);
					return result;
				}
				if (result == VK_ERROR_DEVICE_LOST) return result;
				PathTracerClient.LOGGER.warn("Retrying swapchain creation without NVIDIA Reflex: {}", result);
			} finally {
				info.pNext(previous);
			}
		}

		int result = pathtracer$createSwapchain(vkDevice, info, allocator, swapchain, original);
		if (result == VK_SUCCESS) pathtracer$reflex = new Reflex(vkDevice, swapchain.get(0), Reflex.Mode.OFF);
		return result;
	}

	@Unique
	private int pathtracer$createSwapchain(VkDevice vkDevice, VkSwapchainCreateInfoKHR info, VkAllocationCallbacks allocator,
			LongBuffer swapchain, Operation<Integer> original) {
		int result = original.call(vkDevice, info, allocator, swapchain);
		if (result < 0 && result != VK_ERROR_DEVICE_LOST && pathtracer$hdr) {
			pathtracer$supported = pathtracer$hdr = false;
			info.imageFormat(swapchainImageFormat).imageColorSpace(VK_COLOR_SPACE_SRGB_NONLINEAR_KHR);
			return original.call(vkDevice, info, allocator, swapchain);
		}
		return result;
	}

	@Inject(method = "configure", at = @At("RETURN"))
	private void pathtracer$publishHdr(GpuSurface.Configuration config, CallbackInfo ci) {
		HdrDisplay.configured(pathtracer$supported, pathtracer$hdr);
	}

	@Inject(method = "isSuboptimal", at = @At("HEAD"), cancellable = true)
	private void pathtracer$refreshMode(CallbackInfoReturnable<Boolean> cir) {
		if (pathtracer$reflexRequest != PathTracer.get().reflexMode()) cir.setReturnValue(true);
		if (pathtracer$requested != PathTracer.get().hdrRequested()) cir.setReturnValue(true);
	}

	@WrapOperation(method = "present", at = @At(value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkQueuePresentKHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkPresentInfoKHR;)I"))
	private int pathtracer$queuePresent(VkQueue queue, VkPresentInfoKHR info, Operation<Integer> original) {
		pathtracer$reflex.beforePresent();
		int result = original.call(queue, info);
		pathtracer$reflex.afterPresent();
		return result;
	}

	@Inject(method = "destroySwapchain", at = @At(value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkDestroySwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkAllocationCallbacks;)V"))
	private void pathtracer$releaseReflex(CallbackInfo ci) {
		if (pathtracer$reflex != null) {
			pathtracer$reflex.close();
			pathtracer$reflex = null;
		}
	}

	@WrapOperation(method = "blitFromTexture", at = @At(value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/VK12;vkCmdBlitImage(Lorg/lwjgl/vulkan/VkCommandBuffer;JIJILorg/lwjgl/vulkan/VkImageBlit$Buffer;I)V"))
	private void pathtracer$present(VkCommandBuffer cb, long source, int sourceLayout, long destination, int destinationLayout,
								   VkImageBlit.Buffer regions, int filter, Operation<Void> original,
								   @Local(argsOnly = true) CommandEncoderBackend encoder, @Local(argsOnly = true) GpuTextureView texture) {
		var world = PathTracer.get().presentationWorld();
		int colorMode = pathtracer$hdr ? 1 : switch (swapchainImageFormat) {
			case VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_B8G8R8A8_UNORM -> 0;
			case VK_FORMAT_R8G8B8A8_SRGB, VK_FORMAT_B8G8R8A8_SRGB -> 2;
			default -> -1;
		};
		if (pathtracer$hdr || world != null && colorMode >= 0) {
			var vkEncoder = (VulkanCommandEncoder) encoder;
			if (pathtracer$presenter == null) {
				var queue = device.graphicsQueue();
				pathtracer$presenter = new HdrPresenter(new VkCtx(device.vkDevice(), queue.vkQueue(), queue.queueFamilyIndex()));
			}
			long submit = ((VulkanCommandEncoderAccessor) vkEncoder).pathtracer$submitIndex();
			var view = (VulkanGpuTextureView) texture;
			float white = 1.0f;
			float peak = 1.0f;
			if (pathtracer$hdr) {
				white = HdrDisplay.updateSdrWhite(SDL_GetFloatProperty(
						pathtracer$windowProperties, SDL_PROP_WINDOW_SDR_WHITE_LEVEL_FLOAT, 1.0f));
				float headroom = SDL_GetFloatProperty(pathtracer$windowProperties, SDL_PROP_WINDOW_HDR_HEADROOM_FLOAT, 0.0f);
				peak = Float.isFinite(headroom) && headroom >= 1.0f ? white * headroom : Math.max(white, 12.5f);
			}
			source = pathtracer$presenter.record(cb, submit, view.vkImageView(), view.getWidth(0), view.getHeight(0),
					world, white, peak, colorMode, PathTracer.get().vignetteTint());
			sourceLayout = VK_IMAGE_LAYOUT_GENERAL;
		}
		original.call(cb, source, sourceLayout, destination, destinationLayout, regions, filter);
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void pathtracer$close(CallbackInfo ci) {
		if (pathtracer$presenter != null) pathtracer$presenter.close();
		HdrDisplay.configured(false, false);
	}
}
