package dev.pathtracer.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

public final class CpuProfile {
	private static final long WINDOW_NS = 1_000_000_000L;

	public static final class Section {
		public double avgMs;
		public double maxMs;
		private double windowMax;
		private long start;
		private long frameNanos;
	}

	private final Map<String, Section> sections = new LinkedHashMap<>();
	private final ArrayList<Section> sectionList = new ArrayList<>();
	private long windowStart = System.nanoTime();

	public Section section(String name) {
		return sections.computeIfAbsent(name, n -> {
			Section section = new Section();
			sectionList.add(section);
			return section;
		});
	}

	public void begin(Section s) {
		s.start = System.nanoTime();
	}

	public void end(Section s) {
		addNanos(s, System.nanoTime() - s.start);
	}

	public void addNanos(Section s, long elapsed) {
		s.frameNanos += elapsed;
		double ms = elapsed / 1e6;
		s.avgMs = s.avgMs == 0 ? ms : s.avgMs * 0.95 + ms * 0.05;
		s.windowMax = Math.max(s.windowMax, ms);
	}

	public void endFrame() {
		long now = System.nanoTime();
		if (now - windowStart < WINDOW_NS) return;
		windowStart = now;
		for (Section s : sections.values()) {
			s.maxMs = s.windowMax;
			s.windowMax = 0;
		}
	}

	public void resetFrame() {
		for (int i = 0; i < sectionList.size(); i++) sectionList.get(i).frameNanos = 0;
	}

	public Map<String, Long> frameNanos() {
		Map<String, Long> frame = new LinkedHashMap<>();
		for (var e : sections.entrySet()) {
			if (e.getValue().frameNanos > 0) frame.put(e.getKey(), e.getValue().frameNanos);
		}
		return frame;
	}

	public Map<String, Section> sections() {
		return sections;
	}
}
