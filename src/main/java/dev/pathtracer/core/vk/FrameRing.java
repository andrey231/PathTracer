package dev.pathtracer.core.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.ArrayDeque;

import static org.lwjgl.vulkan.VK12.*;

public final class FrameRing implements AutoCloseable {
	public static final int SLOTS = 3;

	private final VkCtx ctx;
	private final long pool;
	private final VkCommandBuffer[] cbs = new VkCommandBuffer[SLOTS];
	private final long[] slotValue = new long[SLOTS];
	public final long timeline;
	private long frameValue = 0;
	private int slot = 0;
	private long lastWaitNanos, lastCollectNanos;

	private record Retired(long value, AutoCloseable res) {}
	private final ArrayDeque<Retired> retired = new ArrayDeque<>();

	public FrameRing(VkCtx ctx) {
		this.ctx = ctx;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer p = stack.mallocLong(1);
			Vk.check(vkCreateCommandPool(ctx.device, VkCommandPoolCreateInfo.calloc(stack).sType$Default()
					.flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
					.queueFamilyIndex(ctx.queueFamily), null, p), "vkCreateCommandPool");
			pool = p.get(0);
			PointerBuffer pcb = stack.mallocPointer(SLOTS);
			Vk.check(vkAllocateCommandBuffers(ctx.device, VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
					.commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(SLOTS), pcb), "vkAllocateCommandBuffers");
			for (int i = 0; i < SLOTS; i++) cbs[i] = new VkCommandBuffer(pcb.get(i), ctx.device);

			VkSemaphoreTypeCreateInfo type = VkSemaphoreTypeCreateInfo.calloc(stack).sType$Default()
					.semaphoreType(VK_SEMAPHORE_TYPE_TIMELINE).initialValue(0);
			Vk.check(vkCreateSemaphore(ctx.device, VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(type), null, p), "vkCreateSemaphore");
			timeline = p.get(0);
		}
	}

	public int begin() {
		slot = (int) (frameValue % SLOTS);
		long started = System.nanoTime();
		waitFor(slotValue[slot]);
		lastWaitNanos = System.nanoTime() - started;
		frameValue++;
		slotValue[slot] = frameValue;
		started = System.nanoTime();
		collect();
		lastCollectNanos = System.nanoTime() - started;
		VkCommandBuffer cb = cbs[slot];
		try (MemoryStack stack = MemoryStack.stackPush()) {
			vkResetCommandBuffer(cb, 0);
			Vk.check(vkBeginCommandBuffer(cb, VkCommandBufferBeginInfo.calloc(stack).sType$Default()
					.flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
		}
		return slot;
	}

	public void awaitCurrent() {
		waitFor(frameValue);
		collect();
	}

	public long lastWaitNanos() { return lastWaitNanos; }

	public long lastCollectNanos() { return lastCollectNanos; }

	public VkCommandBuffer cb() {
		return cbs[slot];
	}

	public VkCommandBuffer end() {
		Vk.check(vkEndCommandBuffer(cbs[slot]), "vkEndCommandBuffer");
		return cbs[slot];
	}

	public long frameValue() {
		return frameValue;
	}

	public void retire(AutoCloseable res) {
		if (res != null) retired.add(new Retired(frameValue, res));
	}

	public long completed() {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer v = stack.mallocLong(1);
			vkGetSemaphoreCounterValue(ctx.device, timeline, v);
			return v.get(0);
		}
	}

	private void collect() {
		long done = completed();
		while (!retired.isEmpty() && retired.peek().value <= done) closeQuietly(retired.poll().res);
	}

	private void waitFor(long value) {
		if (value == 0) return;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkSemaphoreWaitInfo wi = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
					.semaphoreCount(1)
					.pSemaphores(stack.longs(timeline))
					.pValues(stack.longs(value));
			Vk.check(vkWaitSemaphores(ctx.device, wi, 5_000_000_000L), "vkWaitSemaphores(frame " + value + ")");
		}
	}

	private static void closeQuietly(AutoCloseable c) {
		try {
			c.close();
		} catch (Exception ignored) {
		}
	}

	@Override
	public void close() {
		while (!retired.isEmpty()) closeQuietly(retired.poll().res);
		vkDestroySemaphore(ctx.device, timeline, null);
		vkDestroyCommandPool(ctx.device, pool, null);
	}
}
