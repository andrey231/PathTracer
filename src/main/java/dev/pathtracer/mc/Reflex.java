package dev.pathtracer.mc;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkLatencySleepInfoNV;
import org.lwjgl.vulkan.VkLatencySleepModeInfoNV;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSetLatencyMarkerInfoNV;

import static org.lwjgl.vulkan.NVLowLatency2.*;
import static org.lwjgl.vulkan.VK12.*;

public final class Reflex {
	public enum Mode {
		OFF, ON, BOOST
	}

	private enum Phase {
		IDLE, SIMULATION, RENDER, PRESENT
	}

	private static Reflex current;
	private static long frameId;
	private final VkDevice device;
	private final long swapchain;
	private long semaphore;
	private Mode mode = Mode.OFF;
	private Phase phase = Phase.IDLE;

	public Reflex(VkDevice device, long swapchain, Mode requested) {
		this.device = device;
		this.swapchain = swapchain;
		current = this;
		if (requested == Mode.OFF) return;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			var timeline = VkSemaphoreTypeCreateInfo.calloc(stack).sType$Default().semaphoreType(VK_SEMAPHORE_TYPE_TIMELINE);
			var create = VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(timeline);
			var handle = stack.mallocLong(1);
			int result = vkCreateSemaphore(device, create, null, handle);
			if (result != VK_SUCCESS) {
				fail("vkCreateSemaphore", result);
				return;
			}

			semaphore = handle.get(0);
			var settings = VkLatencySleepModeInfoNV.calloc(stack).sType$Default()
					.lowLatencyMode(true).lowLatencyBoost(requested == Mode.BOOST);
			result = vkSetLatencySleepModeNV(device, swapchain, settings);
			if (result != VK_SUCCESS) {
				fail("vkSetLatencySleepModeNV", result);
				return;
			}

			mode = requested;
			PathTracerClient.LOGGER.info("NVIDIA Reflex Low Latency active: {}", mode);
		}
	}

	public static boolean available() {
		return current != null && current.device.getCapabilities().VK_NV_low_latency2;
	}

	public static Mode activeMode() {
		return current == null ? Mode.OFF : current.mode;
	}

	public static void beforeInput() {
		if (activeMode() != Mode.OFF && current.phase == Phase.IDLE) current.beginFrame();
	}

	private void beginFrame() {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var sleep = VkLatencySleepInfoNV.calloc(stack).sType$Default().signalSemaphore(semaphore).value(++frameId);
			int result = vkLatencySleepNV(device, swapchain, sleep);
			if (result != VK_SUCCESS) {
				fail("vkLatencySleepNV", result);
				return;
			}

			var wait = VkSemaphoreWaitInfo.calloc(stack).sType$Default().semaphoreCount(1)
					.pSemaphores(stack.longs(semaphore)).pValues(stack.longs(frameId));
			result = vkWaitSemaphores(device, wait, 1_000_000_000L);
			if (result != VK_SUCCESS) {
				fail("vkWaitSemaphores", result);
				return;
			}
		}

		phase = Phase.SIMULATION;
		mark(VK_LATENCY_MARKER_SIMULATION_START_NV);
		mark(VK_LATENCY_MARKER_INPUT_SAMPLE_NV);
	}

	public static void beforeRender() {
		if (current == null || current.phase != Phase.SIMULATION) return;

		current.mark(VK_LATENCY_MARKER_SIMULATION_END_NV);
		current.mark(VK_LATENCY_MARKER_RENDERSUBMIT_START_NV);
		current.phase = Phase.RENDER;
	}

	public void beforePresent() {
		if (phase != Phase.RENDER) return;

		mark(VK_LATENCY_MARKER_RENDERSUBMIT_END_NV);
		mark(VK_LATENCY_MARKER_PRESENT_START_NV);
		phase = Phase.PRESENT;
	}

	public void afterPresent() {
		if (phase != Phase.PRESENT) return;

		mark(VK_LATENCY_MARKER_PRESENT_END_NV);
		phase = Phase.IDLE;
	}

	private void mark(int marker) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var info = VkSetLatencyMarkerInfoNV.calloc(stack).sType$Default().presentID(frameId).marker(marker);
			vkSetLatencyMarkerNV(device, swapchain, info);
		}
	}

	private void fail(String operation, int result) {
		PathTracerClient.LOGGER.warn("Disabling NVIDIA Reflex: {} returned {}", operation, result);
		mode = Mode.OFF;
	}

	public void close() {
		if (current == this) current = null;
		if (semaphore != 0L) vkDestroySemaphore(device, semaphore, null);
	}
}
