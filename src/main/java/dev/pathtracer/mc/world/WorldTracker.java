package dev.pathtracer.mc.world;

import dev.pathtracer.core.CpuProfile;
import dev.pathtracer.core.render.AccelManager;
import dev.pathtracer.core.render.LightGrid;
import dev.pathtracer.core.world.SectionMeshData;
import dev.pathtracer.mc.PathTracerClient;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public final class WorldTracker implements AutoCloseable {
	private static final int MAX_SCHEDULE_PER_FRAME = 96;

	private static final long SCHEDULE_BUDGET_NANOS = 1_500_000L;
	private static final int MAX_IN_FLIGHT = 192;
	private static final int[] NO_LIGHTS = new int[0];

	private record Result(long key, long generation, int worldEpoch, SectionMeshData mesh) {}

	private final LongOpenHashSet dirty = new LongOpenHashSet();

	private final LongOpenHashSet farDirty = new LongOpenHashSet();
	private int lastCamSX = Integer.MIN_VALUE, lastCamSY, lastCamSZ, lastRadius;
	private boolean candidatesStale = true;
	private final Long2LongOpenHashMap generation = new Long2LongOpenHashMap();
	private final SectionSnapshots snapshots = new SectionSnapshots();
	private long nextGeneration;
	private final ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();
	private final AtomicInteger inFlight = new AtomicInteger();
	private final ExecutorService pool;
	private volatile int mesherEpoch;
	private volatile int worldEpoch;
	private volatile boolean closed;
	private final ThreadLocal<SectionMesher> mesher = new ThreadLocal<>();
	private final ThreadLocal<Integer> mesherThreadEpoch = ThreadLocal.withInitial(() -> -1);
	private ClientLevel level;
	private final LongArrayList candidates = new LongArrayList();
	private final LongArrayList unsortedCandidates = new LongArrayList();
	private final IntArrayList distances = new IntArrayList();
	private int[] offsets = new int[0];
	private boolean rescanPending;
	private int candidateCursor;
	private long lastSortNanos;

	private final CpuProfile profile;
	private final CpuProfile.Section order, snapshot;

	public WorldTracker(CpuProfile profile) {
		this.profile = profile;
		order = profile.section("section_order");
		snapshot = profile.section("region_copy");
		int threads = Math.clamp(Runtime.getRuntime().availableProcessors() / 4, 1, 6);
		AtomicInteger n = new AtomicInteger();
		this.pool = Executors.newFixedThreadPool(threads, r -> {
			Thread t = new Thread(r, "pathtracer-mesher-" + n.incrementAndGet());
			t.setDaemon(true);
			t.setPriority(Thread.NORM_PRIORITY - 1);
			return t;
		});
	}

	public ClientLevel level() {
		return level;
	}

	public void invalidateAll() {
		snapshots.clear();
		mesherEpoch++;
		rescanPending = level != null;
	}

	public void markDirty(int sx, int sy, int sz, boolean playerChanged) {
		if (level == null || sy < level.getMinSectionY() || sy > level.getMaxSectionY()) return;
		long key = SectionPos.asLong(sx, sy, sz);
		snapshots.invalidate(key);
		generation.put(key, ++nextGeneration);
		farDirty.remove(key);
		if (dirty.add(key)) candidatesStale = true;
		if (playerChanged && nearby(key, lastCamSX, lastCamSY, lastCamSZ)) lastSortNanos = 0;
	}

	public void onChunkLoad(ClientLevel lvl, LevelChunk chunk) {
		if (lvl != level) return;
		int cx = chunk.getPos().x(), cz = chunk.getPos().z();
		snapshots.invalidateColumn(level, cx, cz);
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				int x = cx + dx, z = cz + dz;
				if (dx == 0 && dz == 0) {
					markNonempty(chunk);
				} else if (level.getChunkSource().hasChunk(x, z)) {
					markNonempty(level.getChunk(x, z));
				}
			}
		}
	}

	public void onChunkUnload(ClientLevel lvl, LevelChunk chunk, AccelManager accel, LightGrid lights) {
		if (lvl != level) return;
		int cx = chunk.getPos().x(), cz = chunk.getPos().z();
		snapshots.invalidateColumn(level, cx, cz);
		for (int sy = level.getMinSectionY(); sy <= level.getMaxSectionY(); sy++) {
			long key = SectionPos.asLong(cx, sy, cz);
			dirty.remove(key);
			farDirty.remove(key);
			generation.remove(key);
			accel.remove(key);
			lights.setSectionLights(key, NO_LIGHTS, false);
		}
	}

	public void setLevel(ClientLevel lvl, AccelManager accel, LightGrid lights) {
		if (lvl == level) return;
		level = lvl;
		worldEpoch++;
		lastCamSX = Integer.MIN_VALUE;
		dirty.clear();
		farDirty.clear();
		candidates.clear();
		generation.clear();
		snapshots.clear();
		Result r;
		while ((r = results.poll()) != null) r.mesh.close();
		accel.clear();
		lights.clear();
		rescanPending = lvl != null;
	}

	private void rescan() {
		var mc = Minecraft.getInstance();
		if (mc.player == null) return;
		int r = mc.options.getEffectiveRenderDistance() + 1;
		int pcx = SectionPos.blockToSectionCoord(mc.player.getBlockX()), pcz = SectionPos.blockToSectionCoord(mc.player.getBlockZ());
		for (int cx = pcx - r; cx <= pcx + r; cx++) {
			for (int cz = pcz - r; cz <= pcz + r; cz++) {
				if (level.getChunkSource().hasChunk(cx, cz)) {
					markNonempty(level.getChunk(cx, cz));
				}
			}
		}
	}

	private void markNonempty(LevelChunk chunk) {
		LevelChunkSection[] sections = chunk.getSections();
		int firstY = level.getMinSectionY();
		for (int i = 0; i < sections.length; i++) {
			if (!sections[i].hasOnlyAir()) markDirty(chunk.getPos().x(), firstY + i, chunk.getPos().z(), false);
		}
	}

	public int dirtyCount() {
		return dirty.size() + farDirty.size();
	}

	public int inFlight() {
		return inFlight.get();
	}

	public long sectionSnapshotsCreated() {
		return snapshots.created();
	}

	public long sectionSnapshotsReused() {
		return snapshots.reused();
	}

	public void tick(int camSX, int camSY, int camSZ, int radiusSections, AccelManager accel, LightGrid lights) {
		tick(camSX, camSY, camSZ, radiusSections, accel, lights, true);
	}

	public void tick(int camSX, int camSY, int camSZ, int radiusSections, AccelManager accel, LightGrid lights, boolean schedule) {
		if (level == null) return;
		Result r;
		while ((r = results.poll()) != null) {
			if (r.worldEpoch != worldEpoch || generation.get(r.key) != r.generation || !dirtyOrLive(r.key)) {
				r.mesh.close();
				continue;
			}
			lights.setSectionLights(r.key, r.mesh.lights, nearby(r.key, camSX, camSY, camSZ));
			accel.submit(r.key, r.mesh);
		}

		if (!schedule) return;
		if (rescanPending) {
			rescanPending = false;
			rescan();
		}

		if (camSX != lastCamSX || camSY != lastCamSY || camSZ != lastCamSZ || radiusSections != lastRadius) {
			lastCamSX = camSX;
			lastCamSY = camSY;
			lastCamSZ = camSZ;
			lastRadius = radiusSections;
			var far = farDirty.iterator();
			while (far.hasNext()) {
				long key = far.nextLong();
				if (Math.abs(SectionPos.x(key) - camSX) <= radiusSections && Math.abs(SectionPos.z(key) - camSZ) <= radiusSections) {
					far.remove();
					dirty.add(key);
				}
			}
			candidatesStale = true;
		}
		int budget = Math.min(MAX_SCHEDULE_PER_FRAME, MAX_IN_FLIGHT - inFlight.get() - accel.pendingCount());
		if (dirty.isEmpty() || budget <= 0) return;

		boolean exhausted = candidateCursor >= candidates.size();
		if (candidatesStale && (exhausted || System.nanoTime() - lastSortNanos > 100_000_000L)) {
			candidatesStale = false;
			lastSortNanos = System.nanoTime();
			profile.begin(order);
			orderCandidates(camSX, camSY, camSZ, radiusSections);
			profile.end(order);
			candidateCursor = 0;
		}

		long t0 = System.nanoTime();
		while (candidateCursor < candidates.size() && budget > 0 && System.nanoTime() - t0 < SCHEDULE_BUDGET_NANOS) {
			long key = candidates.getLong(candidateCursor++);
			if (!dirty.remove(key)) continue;
			budget--;
			int sx = SectionPos.x(key), sy = SectionPos.y(key), sz = SectionPos.z(key);
			if (!level.getChunkSource().hasChunk(sx, sz)) continue;
			long gen = generation.get(key);
			LevelChunk chunk = level.getChunk(sx, sz);
			int index = level.getSectionIndexFromSectionY(sy);
			if (index < 0 || index >= chunk.getSections().length) continue;
			LevelChunkSection section = chunk.getSection(index);
			if (section.hasOnlyAir()) {
				lights.setSectionLights(key, NO_LIGHTS, nearby(key, camSX, camSY, camSZ));
				accel.remove(key);
				continue;
			}
			profile.begin(snapshot);
			RenderSectionRegion region = snapshots.region(level, sx, sy, sz);
			profile.end(snapshot);
			int epoch = mesherEpoch, submittedWorld = worldEpoch;
			inFlight.incrementAndGet();
			pool.execute(() -> {
				try {
					if (submittedWorld != worldEpoch || closed) return;
					var result = new Result(key, gen, submittedWorld, mesher(epoch).mesh(sx, sy, sz, region));
					results.add(result);
					if (closed && results.remove(result)) result.mesh.close();
				} catch (Throwable t) {
					PathTracerClient.LOGGER.error("[pathtracer] meshing section {} {} {} failed", sx, sy, sz, t);
				} finally {
					inFlight.decrementAndGet();
				}
			});
		}
	}

	private static boolean nearby(long key, int x, int y, int z) {
		return Math.abs(SectionPos.x(key) - x) <= 1 && Math.abs(SectionPos.y(key) - y) <= 1 && Math.abs(SectionPos.z(key) - z) <= 1;
	}

	private void orderCandidates(int x, int y, int z, int radius) {
		int sortY = Math.clamp(y, level.getMinSectionY() - radius, level.getMaxSectionY() + radius);
		unsortedCandidates.clear();
		distances.clear();
		int farthest = 0;
		var it = dirty.iterator();
		while (it.hasNext()) {
			long key = it.nextLong();
			int dx = SectionPos.x(key) - x, dz = SectionPos.z(key) - z;
			if (Math.abs(dx) > radius || Math.abs(dz) > radius) {
				it.remove();
				farDirty.add(key);
				continue;
			}
			int dy = SectionPos.y(key) - sortY;
			int distance = dx * dx + dy * dy + dz * dz;
			farthest = Math.max(farthest, distance);
			unsortedCandidates.add(key);
			distances.add(distance);
		}
		int buckets = farthest + 1;
		if (offsets.length < buckets) offsets = new int[buckets];
		else Arrays.fill(offsets, 0, buckets, 0);
		for (int i = 0; i < distances.size(); i++) offsets[distances.getInt(i)]++;
		int count = 0;
		for (int i = 0; i < buckets; i++) {
			int next = count + offsets[i];
			offsets[i] = count;
			count = next;
		}
		candidates.size(count);
		for (int i = 0; i < distances.size(); i++) {
			candidates.set(offsets[distances.getInt(i)]++, unsortedCandidates.getLong(i));
		}
	}

	private boolean dirtyOrLive(long key) {
		return level != null && level.getChunkSource().hasChunk(SectionPos.x(key), SectionPos.z(key));
	}

	private SectionMesher mesher(int epoch) {
		SectionMesher m = mesher.get();
		if (m == null || mesherThreadEpoch.get() != epoch) {
			var mc = Minecraft.getInstance();
			m = new SectionMesher(mc.getModelManager().getBlockStateModelSet(), mc.getModelManager().getFluidStateModelSet(), mc.getBlockColors());
			mesher.set(m);
			mesherThreadEpoch.set(epoch);
		}
		return m;
	}

	@Override
	public void close() {
		closed = true;
		pool.shutdownNow();
		Result r;
		while ((r = results.poll()) != null) r.mesh.close();
	}
}
