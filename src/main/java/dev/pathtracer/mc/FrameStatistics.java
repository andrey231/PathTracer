package dev.pathtracer.mc;

import com.google.gson.JsonObject;
import dev.pathtracer.core.CpuProfile;
import dev.pathtracer.core.render.AccelManager;
import dev.pathtracer.core.render.TraceRenderer;
import dev.pathtracer.core.vk.GpuTimers;
import dev.pathtracer.core.vk.VkCtx;
import dev.pathtracer.mc.world.WorldTracker;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaBudget;
import org.lwjgl.util.vma.VmaTotalStatistics;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

import java.lang.management.ManagementFactory;

import static org.lwjgl.util.vma.Vma.*;
import static org.lwjgl.vulkan.VK10.*;

final class FrameStatistics {
	private long lastFrameNanos;
	private long blasWindowStart;
	private int blasMaxPerSecond;
	private int blasWindow;
	private double cpuRecordMs;
	private double frameMsWindowMax;
	private double frameMsMaxLastSecond;
	private double frameMsAvg;

	void resetFrameClock() {
		lastFrameNanos = 0;
	}

	double beginFrame() {
		long now = System.nanoTime();
		double ms = lastFrameNanos == 0 ? -1 : (now - lastFrameNanos) / 1e6;

		if (lastFrameNanos != 0) {
			frameMsWindowMax = Math.max(frameMsWindowMax, ms);
			frameMsAvg = frameMsAvg == 0 ? ms : frameMsAvg * 0.95 + ms * 0.05;
		}

		lastFrameNanos = now;
		return ms;
	}

	void endFrame(double cpuMs, int blasBuilt) {
		cpuRecordMs = cpuRecordMs == 0 ? cpuMs : cpuRecordMs * 0.9 + cpuMs * 0.1;
		blasWindow = Math.max(blasWindow, blasBuilt);
		long now = System.nanoTime();

		if (now - blasWindowStart > 1_000_000_000L) {
			blasMaxPerSecond = blasWindow;
			frameMsMaxLastSecond = frameMsWindowMax;
			frameMsWindowMax = 0;
			blasWindow = 0;
			blasWindowStart = now;
		}
	}

	JsonObject timing(GpuTimers timers, TraceRenderer renderer, WorldTracker world, CpuProfile prof) {
		JsonObject time = new JsonObject();
		time.addProperty("gpu_atlas_cloud_uploads_ms", round2(timers.ms(0)));
		time.addProperty("gpu_section_blas_ms", round2(timers.ms(1)));
		time.addProperty("gpu_entity_blas_tlas_ms", round2(timers.ms(2)));
		time.addProperty("gpu_trace_ms", round2(timers.ms(3)));
		time.addProperty("section_snapshots_created", world.sectionSnapshotsCreated());
		time.addProperty("section_snapshots_reused", world.sectionSnapshotsReused());
		var passTimings = new JsonObject();
		renderer.addPassTimings(passTimings);

		if (renderer.rrQueueFraction() >= 0) {
			time.addProperty("rr_queue_fraction", renderer.rrQueueFraction());
		}

		if (!passTimings.isEmpty()) time.add("gpu_pass_ms", passTimings);
		time.addProperty("blas_built_max_per_frame_last_s", blasMaxPerSecond);
		time.addProperty("frame_ms_avg", round2(frameMsAvg));
		time.addProperty("frame_ms_max_last_s", round2(frameMsMaxLastSecond));
		JsonObject cpu = new JsonObject();

		for (var e : prof.sections().entrySet()) {
			JsonObject sec = new JsonObject();
			sec.addProperty("avg_ms", round2(e.getValue().avgMs));
			sec.addProperty("max_ms_last_s", round2(e.getValue().maxMs));
			cpu.add(e.getKey(), sec);
		}

		time.add("cpu", cpu);
		long gcCount = 0, gcMs = 0;

		for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
			gcCount += Math.max(0, gc.getCollectionCount());
			gcMs += Math.max(0, gc.getCollectionTime());
		}

		time.addProperty("gc_collections", gcCount);
		time.addProperty("gc_time_ms_total", gcMs);
		time.addProperty("cpu_record_ms", round2(cpuRecordMs));
		time.addProperty("fps", Minecraft.getInstance().getFps());
		var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
		time.addProperty("resolution", target.width + "x" + target.height);
		return time;
	}

	static JsonObject memory(VkCtx ctx, long vanillaAllocator, AccelManager accel, TraceRenderer renderer, EntityGeometry entities) {
		JsonObject mem = new JsonObject();
		long[] sec = accel.sectionMemoryBytes();
		mem.addProperty("section_vertex_data", sec[0]);
		mem.addProperty("section_blas", sec[1]);
		mem.addProperty("section_blas_compaction_saved", sec[2]);
		mem.addProperty("entity_dynamic", entities.memoryBytes());
		mem.addProperty("diffuse_gi_buffers", renderer.giBufferBytes());
		mem.addProperty("world_gi_cache", renderer.worldCacheBytes());
		long tracerBytes = vmaAllocatedBytes(ctx.vma);
		mem.addProperty("pathtracer_total", tracerBytes);
		mem.addProperty("vanilla_total", vmaAllocatedBytes(vanillaAllocator));

		try (MemoryStack stack = MemoryStack.stackPush()) {
			var memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
			vkGetPhysicalDeviceMemoryProperties(ctx.physicalDevice, memProps);
			var budgets = VmaBudget.calloc(memProps.memoryHeapCount(), stack);
			vmaGetHeapBudgets(ctx.vma, budgets);
			long usage = 0, budget = 0, heapSize = 0;

			for (int h = 0; h < memProps.memoryHeapCount(); h++) {
				if ((memProps.memoryHeaps(h).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) == 0) continue;
				usage += budgets.get(h).usage();
				budget += budgets.get(h).budget();
				heapSize += memProps.memoryHeaps(h).size();
			}

			mem.addProperty("process_vram_usage", usage);
			mem.addProperty("process_vram_without_pathtracer", usage - tracerBytes);
			mem.addProperty("vram_budget", budget);
			mem.addProperty("vram_total", heapSize);
			mem.addProperty("memory_budget_ext", ctx.device.getCapabilities().VK_EXT_memory_budget);
		}

		return mem;
	}

	private static double round2(double v) {
		return Math.round(v * 100) / 100.0;
	}

	private static long vmaAllocatedBytes(long vma) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var stats = VmaTotalStatistics.calloc(stack);
			vmaCalculateStatistics(vma, stats);
			return stats.total().statistics().allocationBytes();
		}
	}
}
