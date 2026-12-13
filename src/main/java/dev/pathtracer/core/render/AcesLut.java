package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Img;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.zip.GZIPInputStream;

import static org.lwjgl.vulkan.VK13.*;

final class AcesLut implements AutoCloseable {
	private static final int SIZE = 65;
	private static final int BYTES = SIZE * SIZE * SIZE * 8;
	private static final String ROOT = "/assets/pathtracer/luts/";

	private final VkCtx ctx;
	private final FrameRing ring;
	private final Img image;
	final long sampler;
	private Buf staging;

	AcesLut(VkCtx ctx, FrameRing ring, byte[] data) {
		this.ctx = ctx;
		this.ring = ring;
		image = new Img(ctx, SIZE, SIZE, SIZE, VK_FORMAT_R16G16B16A16_SFLOAT,
				VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var handle = stack.mallocLong(1);
			Vk.check(vkCreateSampler(ctx.device, VkSamplerCreateInfo.calloc(stack).sType$Default()
					.minFilter(VK_FILTER_LINEAR).magFilter(VK_FILTER_LINEAR)
					.mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
					.addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE), null, handle), "create ACES LUT sampler");
			sampler = handle.get(0);
		}
		staging = Buf.staging(ctx, BYTES);
		MemoryUtil.memByteBuffer(staging.mapped, BYTES).put(data);
	}

	static byte[] read(boolean hdr) {
		String path = ROOT + (hdr ? "aces2-scrgb.rgba16f.gz" : "aces2-srgb.rgba16f.gz");
		try (var resource = AcesLut.class.getResourceAsStream(path)) {
			if (resource == null) throw new IOException("Missing " + path);
			try (var gzip = new GZIPInputStream(resource)) {
				byte[] data = gzip.readNBytes(BYTES + 1);
				if (data.length != BYTES) throw new IOException("Invalid ACES LUT size " + data.length);
				return data;
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	boolean needsUpload() { return staging != null; }

	long view() {
		return image.view;
	}

	void upload(VkCommandBuffer cb) {
		if (staging == null) return;
		image.toGeneral(cb);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var copy = VkBufferImageCopy.calloc(1, stack);
			copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			copy.imageExtent().set(SIZE, SIZE, SIZE);
			vkCmdCopyBufferToImage(cb, staging.handle, image.image, VK_IMAGE_LAYOUT_GENERAL, copy);
		}
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT);
		ring.retire(staging);
		staging = null;
	}

	@Override
	public void close() {
		if (staging != null) staging.close();
		vkDestroySampler(ctx.device, sampler, null);
		image.close();
	}
}
