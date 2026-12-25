package dev.pathtracer.mc;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.pathtracer.core.CpuProfile;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

final class FrameBenchmark {
	private static final int BENCHMARK_BUCKETS = 8192;
	private int[] benchmarkFrames;
	private int benchmarkCount;
	private double benchmarkMax;
	private final PriorityQueue<SlowFrame> slowFrames =
			new PriorityQueue<>(Comparator.comparingDouble(SlowFrame::ms));
	private List<GarbageCollectorMXBean> benchmarkGc;
	private ThreadMXBean benchmarkThread;
	private long previousGcMs, previousThreadNanos;
	private boolean previousTracing;

	private record SlowFrame(int number, double ms, long gcMs, long threadNanos, boolean tracing, Map<String, Long> stages) {}

	void record(double ms, boolean tracing, CpuProfile prof) {
		if (benchmarkFrames == null) return;

		long gcMs = 0;

		for (var gc : benchmarkGc) {
			gcMs += Math.max(0, gc.getCollectionTime());
		}

		long cpuNanos = benchmarkThread.isCurrentThreadCpuTimeSupported() ? benchmarkThread.getCurrentThreadCpuTime() : -1;

		if (ms >= 0) {
			benchmarkFrames[Math.min((int) (ms * 8), BENCHMARK_BUCKETS - 1)]++;
			benchmarkCount++;
			benchmarkMax = Math.max(benchmarkMax, ms);

			if (slowFrames.size() < 12 || ms > slowFrames.peek().ms) {
				if (slowFrames.size() == 12) slowFrames.remove();
				long threadDelta = cpuNanos >= 0 && previousThreadNanos >= 0 ? cpuNanos - previousThreadNanos : -1;
				slowFrames.add(new SlowFrame(benchmarkCount, ms, gcMs - previousGcMs, threadDelta,
						previousTracing, prof.frameNanos()));
			}
		}

		previousGcMs = gcMs;
		previousThreadNanos = cpuNanos;
		previousTracing = tracing;
	}

	void start() {
		benchmarkFrames = new int[BENCHMARK_BUCKETS];
		benchmarkCount = 0;
		benchmarkMax = 0;
		slowFrames.clear();
		benchmarkGc = ManagementFactory.getGarbageCollectorMXBeans();
		benchmarkThread = ManagementFactory.getThreadMXBean();
	}

	JsonObject finish() {
		var report = new JsonObject();
		if (benchmarkFrames == null) return report;
		report.addProperty("frames", benchmarkCount);

		if (benchmarkCount > 0) {
			int rank = (int) Math.ceil(benchmarkCount * 0.99);
			int bucket = 0;

			while (bucket < BENCHMARK_BUCKETS - 1 && (rank -= benchmarkFrames[bucket]) > 0) {
				bucket++;
			}

			double p99 = bucket == BENCHMARK_BUCKETS - 1 ? benchmarkMax : Math.min((bucket + 1) / 8.0, benchmarkMax);
			report.addProperty("p99_ms", round2(p99));
			report.addProperty("worst_ms", round2(benchmarkMax));
		}

		var details = new JsonArray();
		slowFrames.stream().sorted(Comparator.comparingDouble(SlowFrame::ms).reversed()).forEach(sample -> {
			var entry = new JsonObject();
			entry.addProperty("frame", sample.number);
			entry.addProperty("ms", round2(sample.ms));
			entry.addProperty("gc_collection_ms_observed", sample.gcMs);
			if (sample.threadNanos >= 0) entry.addProperty("render_thread_cpu_ms", round2(sample.threadNanos / 1e6));
			entry.addProperty("tracing", sample.tracing);
			var stages = new JsonObject();
			sample.stages.forEach((name, nanos) -> stages.addProperty(name, round2(nanos / 1e6)));
			entry.add("stages_ms", stages);
			details.add(entry);
		});

		report.add("slowest_frames", details);
		slowFrames.clear();
		benchmarkFrames = null;
		return report;
	}

	private static double round2(double v) {
		return Math.round(v * 100) / 100.0;
	}
}
