package dev.pathtracer.mc;

import com.mojang.blaze3d.platform.NativeImage;
import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Img;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.io.InputStream;

import static org.lwjgl.vulkan.VK13.*;

public final class CloudTexture implements AutoCloseable {
	private static final Identifier LOCATION = Identifier.withDefaultNamespace("textures/environment/clouds.png");

	private final VkCtx ctx;
	private final FrameRing ring;
	private Img image;
	private boolean dirty = true;
	public int width = 256, height = 256;

	public CloudTexture(VkCtx ctx, FrameRing ring) {
		this.ctx = ctx;
		this.ring = ring;
	}

	public void invalidate() {
		dirty = true;
	}

	public long view() {
		return image == null ? 0 : image.view;
	}

	public void update(VkCommandBuffer cb) {
		if (!dirty) return;
		dirty = false;
		try (InputStream in = Minecraft.getInstance().getResourceManager().open(LOCATION); NativeImage img = NativeImage.read(in)) {
			int w = img.getWidth(), h = img.getHeight();
			int[] px = img.getPixelsABGR();
			Buf staging = Buf.staging(ctx, (long) w * h * 4);
			org.lwjgl.system.MemoryUtil.memIntBuffer(staging.mapped, px.length).put(px);
			ring.retire(image);
			image = new Img(ctx, w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
			image.toGeneral(cb);
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
				region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
				region.imageExtent().set(w, h, 1);
				vkCmdCopyBufferToImage(cb, staging.handle, image.image, VK_IMAGE_LAYOUT_GENERAL, region);
			}
			Vk.barrier(cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
					VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT);
			ring.retire(staging);
			width = w;
			height = h;
		} catch (Exception e) {
			PathTracerClient.LOGGER.warn("[pathtracer] cannot load {}: {}", LOCATION, e.toString());
		}
	}

	@Override
	public void close() {
		if (image != null) image.close();
	}
}
