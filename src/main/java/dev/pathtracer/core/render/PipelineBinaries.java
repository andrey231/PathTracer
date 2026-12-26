package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.Vk;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;

import static org.lwjgl.vulkan.KHRPipelineBinary.*;
import static org.lwjgl.vulkan.VK13.*;

final class PipelineBinaries {
	private static final int MAX_COUNT = 32;
	private static final int MAX_BYTES = 32 * 1024 * 1024;
	private final VkDevice device;
	private final Path directory;

	PipelineBinaries(VkDevice device, Path directory) {
		this.device = device;
		this.directory = device.getCapabilities().VK_KHR_pipeline_binary ? directory : null;
	}

	boolean create(VkComputePipelineCreateInfo.Buffer info, long[] pipelines, int pass) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var handle = stack.callocLong(1);
			Path file = cacheFile(stack, info);
			if (file != null && restore(stack, file, info, handle)) {
				pipelines[pass] = handle.get(0);
				return true;
			}

			if (file != null) {
				var flags = VkPipelineCreateFlags2CreateInfoKHR.calloc(stack).sType$Default().flags(VK_PIPELINE_CREATE_2_CAPTURE_DATA_BIT_KHR);
				info.pNext(flags.address());
			}

			int result = vkCreateComputePipelines(device, VK_NULL_HANDLE, info, null, handle);
			info.pNext(VK_NULL_HANDLE);
			if (result != VK_SUCCESS && file != null) {
				file = null;
				result = vkCreateComputePipelines(device, VK_NULL_HANDLE, info, null, handle);
			}

			pipelines[pass] = handle.get(0);
			Vk.check(result, "vkCreateComputePipelines");
			if (file != null) save(stack, file, pipelines[pass]);
			return false;
		}
	}

	private Path cacheFile(MemoryStack stack, VkComputePipelineCreateInfo.Buffer info) {
		if (directory == null) return null;
		var key = VkPipelineBinaryKeyKHR.calloc(stack).sType$Default();
		if (vkGetPipelineKeyKHR(device, null, key) != VK_SUCCESS || key.keySize() == 0) return null;
		MessageDigest hash = digest();
		hash.update(key.key().limit(key.keySize()));
		var request = VkPipelineCreateInfoKHR.calloc(stack).sType$Default().pNext(info.address());
		if (vkGetPipelineKeyKHR(device, request, key) != VK_SUCCESS || key.keySize() == 0) return null;
		hash.update(key.key().limit(key.keySize()));
		return directory.resolve(HexFormat.of().formatHex(hash.digest()) + ".bin");
	}

	private boolean restore(MemoryStack stack, Path file, VkComputePipelineCreateInfo.Buffer info, LongBuffer handle) {
		try {
			if (!Files.isRegularFile(file) || Files.size(file) > MAX_BYTES) return false;
			byte[] bytes = Files.readAllBytes(file);
			if (bytes.length < 36) return false;
			ByteBuffer input = ByteBuffer.wrap(bytes);
			byte[] expected = new byte[32];
			input.get(expected);
			MessageDigest hash = digest();
			hash.update(input.duplicate());
			if (!MessageDigest.isEqual(expected, hash.digest())) return false;
			int count = input.getInt();
			if (count < 1 || count > MAX_COUNT) return false;
			var keys = VkPipelineBinaryKeyKHR.calloc(count, stack);
			var data = VkPipelineBinaryDataKHR.calloc(count, stack);
			ByteBuffer[] payloads = new ByteBuffer[count];

			for (int i = 0; i < count; i++) {
				ByteBuffer key = read(input, VK_MAX_PIPELINE_BINARY_KEY_SIZE_KHR);
				keys.get(i).sType$Default().keySize(key.remaining()).key().put(key);
				ByteBuffer payload = read(input, MAX_BYTES);
				payloads[i] = ByteBuffer.allocateDirect(payload.remaining()).put(payload).flip();
				data.get(i).pData(payloads[i]);
			}

			if (input.hasRemaining()) return false;
			var source = VkPipelineBinaryKeysAndDataKHR.calloc(stack).binaryCount(count)
					.pPipelineBinaryKeys(keys).pPipelineBinaryData(data);
			var request = VkPipelineBinaryCreateInfoKHR.calloc(stack).sType$Default().pKeysAndDataInfo(source);
			var binaries = stack.callocLong(count);
			var out = VkPipelineBinaryHandlesInfoKHR.calloc(stack).sType$Default().pPipelineBinaries(binaries);

			long module = info.stage().module();

			try {
				int status = vkCreatePipelineBinariesKHR(device, request, null, out);
				if (status != VK_SUCCESS || out.pipelineBinaryCount() != count) {
					System.getLogger("pathtracer").log(System.Logger.Level.WARNING, "Pipeline binary import failed " + status);
					return false;
				}

				info.pNext(VkPipelineBinaryInfoKHR.calloc(stack).sType$Default().pPipelineBinaries(binaries).address());
				info.stage().module(VK_NULL_HANDLE);
				status = vkCreateComputePipelines(device, VK_NULL_HANDLE, info, null, handle);
				if (status != VK_SUCCESS && status != VK_PIPELINE_COMPILE_REQUIRED) {
					System.getLogger("pathtracer").log(System.Logger.Level.WARNING, "Pipeline restore failed " + status);
				}

				return status == VK_SUCCESS;
			} finally {
				info.stage().module(module);
				java.lang.ref.Reference.reachabilityFence(payloads);
				info.pNext(VK_NULL_HANDLE);
				destroy(binaries);
			}
		} catch (IOException | SecurityException ignored) {
			return false;
		}
	}

	private static ByteBuffer read(ByteBuffer input, int limit) throws IOException {
		if (input.remaining() < 4) throw new IOException();
		int size = input.getInt();
		if (size <= 0 || size > limit || size > input.remaining()) throw new IOException();
		ByteBuffer value = input.slice().limit(size);
		input.position(input.position() + size);
		return value;
	}

	private void save(MemoryStack stack, Path file, long pipeline) {
		var release = VkReleaseCapturedPipelineDataInfoKHR.calloc(stack).sType$Default().pipeline(pipeline);
		var request = VkPipelineBinaryCreateInfoKHR.calloc(stack).sType$Default().pipeline(pipeline);
		var out = VkPipelineBinaryHandlesInfoKHR.calloc(stack).sType$Default();
		var binaries = stack.callocLong(MAX_COUNT);

		try {
			if (vkCreatePipelineBinariesKHR(device, request, null, out) != VK_SUCCESS) return;
			int count = out.pipelineBinaryCount();
			if (count < 1 || count > MAX_COUNT) return;
			out.pPipelineBinaries(binaries.limit(count));
			if (vkCreatePipelineBinariesKHR(device, request, null, out) != VK_SUCCESS || out.pipelineBinaryCount() != count) return;
			var bytes = new ByteArrayOutputStream();
			var output = new DataOutputStream(bytes);
			output.writeInt(count);
			var query = VkPipelineBinaryDataInfoKHR.calloc(stack).sType$Default();
			var key = VkPipelineBinaryKeyKHR.calloc(stack).sType$Default();
			var size = stack.callocPointer(1);

			for (int i = 0; i < count; i++) {
				query.pipelineBinary(binaries.get(i));
				if (vkGetPipelineBinaryDataKHR(device, query, key, size, null) != VK_SUCCESS) return;
				if (size.get(0) <= 0 || size.get(0) > MAX_BYTES - bytes.size() - 128) return;
				ByteBuffer data = ByteBuffer.allocateDirect((int) size.get(0));
				if (vkGetPipelineBinaryDataKHR(device, query, key, size, data) != VK_SUCCESS) return;
				write(output, key.key().limit(key.keySize()));
				write(output, data.limit((int) size.get(0)));
			}

			byte[] content = bytes.toByteArray();
			Files.createDirectories(directory);
			Path temp = Files.createTempFile(directory, "pipeline-", ".tmp");

			try {
				Files.write(temp, ByteBuffer.allocate(content.length + 32).put(digest().digest(content)).put(content).array());
				Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} finally {
				Files.deleteIfExists(temp);
			}
		} catch (IOException | SecurityException failure) {
			System.getLogger("pathtracer").log(System.Logger.Level.WARNING, "Cannot store pipeline", failure);
		} finally {
			destroy(binaries);
			vkReleaseCapturedPipelineDataKHR(device, release, null);
		}
	}

	void trim() {
		if (directory == null) return;

		try (var files = Files.list(directory)) {
			var stale = files.filter(path -> path.getFileName().toString().matches("[0-9a-f]{64}[.]bin"))
					.sorted(Comparator.comparingLong((Path path) -> path.toFile().lastModified()).reversed())
					.skip(256).toList();

			for (Path path : stale) {
				Files.deleteIfExists(path);
			}
		} catch (IOException | SecurityException ignored) {}
	}

	private void destroy(LongBuffer binaries) {
		for (int i = 0; i < binaries.limit(); i++) {
			if (binaries.get(i) != VK_NULL_HANDLE) vkDestroyPipelineBinaryKHR(device, binaries.get(i), null);
		}
	}

	private static void write(DataOutputStream output, ByteBuffer data) throws IOException {
		output.writeInt(data.remaining());
		byte[] bytes = new byte[data.remaining()];
		data.get(bytes);
		output.write(bytes);
	}

	private static MessageDigest digest() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException impossible) {
			throw new AssertionError(impossible);
		}
	}
}
