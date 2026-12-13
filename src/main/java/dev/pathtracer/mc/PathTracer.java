package dev.pathtracer.mc;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import dev.pathtracer.core.render.AccelManager;
import dev.pathtracer.core.render.DynamicBlas;
import dev.pathtracer.mc.entity.EntityCapture;
import dev.pathtracer.core.render.FrameParams;
import dev.pathtracer.core.render.LightGrid;
import dev.pathtracer.core.render.NgxRayReconstruction;
import dev.pathtracer.core.render.TraceRenderer;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import dev.pathtracer.mc.mixin.FrontendGpuDeviceAccessor;
import dev.pathtracer.mc.pack.PackCompiler;
import dev.pathtracer.mc.pack.ShaderPack;
import dev.pathtracer.mc.world.WorldTracker;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;

import static org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT;
import static org.lwjgl.vulkan.VK13.vkDeviceWaitIdle;

public final class PathTracer {
	private static final PathTracer INSTANCE = new PathTracer();

	public static PathTracer get() {
		return INSTANCE;
	}

	private enum State {UNINITIALIZED, ACTIVE, UNSUPPORTED}

	private State state = State.UNINITIALIZED;
	private String unsupportedReason = "";
	private boolean reasonShown;
	private final Config config = Config.load();
	private final dev.pathtracer.core.CpuProfile prof = new dev.pathtracer.core.CpuProfile();
	private final WorldTracker world = new WorldTracker(prof);
	private final FrameParams frame = new FrameParams();

	private VkCtx ctx;
	private VulkanDevice vulkanDevice;
	private FrameRing ring;
	private AccelManager accel;
	private LightGrid lights;
	private TraceRenderer renderer;
	private PbrLibrary pbr;

	private final java.util.Map<net.minecraft.resources.Identifier, SpriteLoader.Preparations> pendingAtlases = new java.util.LinkedHashMap<>();
	private CloudTexture clouds;
	private dev.pathtracer.core.vk.GpuTimers timers;
	private double cpuRecordMs;
	private final dev.pathtracer.core.CpuProfile.Section pTick = prof.section("world_tick"), pBlas = prof.section("blas_upload_record"),
			pDynamic = prof.section("entities_upload"), pTlas = prof.section("tlas_write"),
			pLights = prof.section("light_grid"), pLightUpload = prof.section("light_grid_upload"),
			pVanilla = prof.section("vanilla_render_level"), pHook = prof.section("tracer_hook"),
			pSlot = prof.section("frame_slot_begin"), pWait = prof.section("gpu_timeline_wait"),
			pRetire = prof.section("gpu_resource_retire"), pTrace = prof.section("trace_record"),
			pAtlas = prof.section("atlas_cloud_uploads"), pFrame = prof.section("total");
	private int blasBuiltLastFrame, blasMaxPerSecond, blasWindow;
	private long lastFrameNanos;
	private static final int BENCHMARK_BUCKETS = 8192;
	private int[] benchmarkFrames;
	private int benchmarkCount;
	private double benchmarkMax;
	private final java.util.PriorityQueue<SlowFrame> slowFrames =
			new java.util.PriorityQueue<>(java.util.Comparator.comparingDouble(SlowFrame::ms));
	private java.util.List<java.lang.management.GarbageCollectorMXBean> benchmarkGc;
	private java.lang.management.ThreadMXBean benchmarkThread;
	private long previousGcMs, previousThreadNanos;
	private boolean previousTracing;
	private record SlowFrame(int number, double ms, long gcMs, long threadNanos, boolean tracing, Map<String, Long> stages) {}

	private static final String DEBUG = String.valueOf(System.getenv("PATHTRACER_DEBUG"));

	private int anchorX = Integer.MIN_VALUE, anchorY, anchorZ;
	private double frameMsWindowMax, frameMsMaxLastSecond, frameMsAvg;
	private long blasWindowStart;
	private DynamicBlas entityCasters, entityOverlays, playerShadow;
	private final DynamicBlas[] dynamic = new DynamicBlas[3];
	private static final it.unimi.dsi.fastutil.floats.FloatArrayList EMPTY_EMITTERS = new it.unimi.dsi.fastutil.floats.FloatArrayList();
	private static final EntityCapture.Quads EMPTY_QUADS = new EntityCapture.Quads();
	private static final int[] DYNAMIC_MASKS = {AccelManager.MASK_CASTERS, AccelManager.MASK_NON_CASTERS, AccelManager.MASK_SHADOW_ONLY};
	private ShaderPack pack;
	private String packError;
	private String startupPackId;
	private boolean warmedFrameResources;
	private boolean resourceReload;
	private boolean drewWorld;
	private int vignetteTint;
	private CompletableFuture<StartupShader> startupShader;
	private record StartupShader(ShaderPack pack, byte[] spirv, byte[] lut, byte[] hdrLut, String fallbackReason) {}
	private record PreparedReload(StartupShader shader, Throwable failure) {}

	private TextureAtlas blockAtlas;
	private SpriteLoader.Preparations blockAtlasPrep;

	private boolean f7Down, f8Down;
	private long startNanos = System.nanoTime();
	private long lastStatsLog;
	private long lastSourceCheck;
	private int sourceHash;

	private PathTracer() {}

	public WorldTracker world() {
		return world;
	}

	public boolean isActive() {
		return state == State.ACTIVE && config.enabled;
	}

	public void onAtlasUploaded(TextureAtlas atlas, SpriteLoader.Preparations prep) {
		if (pbr != null) pbr.onAtlasUploaded(atlas.location(), prep);
		else pendingAtlases.put(atlas.location(), prep);
		if (!atlas.location().equals(TextureAtlas.LOCATION_BLOCKS)) return;
		blockAtlas = atlas;
		blockAtlasPrep = prep;
		if (pbr != null) pbr.invalidateSingles();
		if (clouds != null) clouds.invalidate();
		world.invalidateAll();
	}

	public void onChunkLoad(ClientLevel level, LevelChunk chunk) {
		world.onChunkLoad(level, chunk);
	}

	public void onChunkUnload(ClientLevel level, LevelChunk chunk) {
		if (accel != null) world.onChunkUnload(level, chunk, accel, lights);
	}

	public void shutdown() {
		world.close();
		if (state != State.ACTIVE) return;
		vkDeviceWaitIdle(ctx.device);
		renderer.close();
		pbr.close();
		clouds.close();
		timers.close();
		entityCasters.close();
		entityOverlays.close();
		playerShadow.close();
		lights.close();
		accel.close();
		ring.close();
		ctx.close();
		state = State.UNSUPPORTED;
		unsupportedReason = "shut down";
	}

	public void beginPresentationFrame() {
		drewWorld = false;
	}

	public boolean drewWorld() { return drewWorld; }

	public void setVignetteTint(int tint) {
		vignetteTint = tint;
	}

	public int vignetteTint() {
		return vignetteTint;
	}

	public boolean hdrRequested() { return config.hdr; }

	public void setHdrRequested(boolean hdr) {
		config.hdr = hdr;
		config.save();
	}

	public TraceRenderer.PresentationWorld presentationWorld() {
		return drewWorld && renderer != null ? renderer.presentationWorld() : null;
	}

	public void beginWorldFrame() {
		long now = System.nanoTime();
		long gcMs = 0, cpuNanos = -1;
		if (benchmarkFrames != null) {
			for (var gc : benchmarkGc) gcMs += Math.max(0, gc.getCollectionTime());
			if (benchmarkThread.isCurrentThreadCpuTimeSupported()) cpuNanos = benchmarkThread.getCurrentThreadCpuTime();
		}
		if (lastFrameNanos != 0) {
			double ms = (now - lastFrameNanos) / 1e6;
			frameMsWindowMax = Math.max(frameMsWindowMax, ms);
			if (benchmarkFrames != null) {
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
			frameMsAvg = frameMsAvg == 0 ? ms : frameMsAvg * 0.95 + ms * 0.05;
		}
		lastFrameNanos = now;
		previousGcMs = gcMs;
		previousThreadNanos = cpuNanos;
		previousTracing = isActive();
		prof.resetFrame();
		prof.begin(pVanilla);
	}

	public void onWorldRendered(GameRenderer gameRenderer) {
		prof.end(pVanilla);
		prof.begin(pHook);
		try {
			renderTracedWorld(gameRenderer);
		} finally {
			prof.end(pHook);
		}
	}

	private void renderTracedWorld(GameRenderer gameRenderer) {
		pollKeys();
		watchSources();
		if (state == State.UNINITIALIZED) {
			if (!config.enabled || resourceReload) return;
			prepareStartupShader();
			if (!startupShader.isDone()) return;
			bootstrap();
		}
		if (state != State.ACTIVE) {
			showReasonOnce();
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (!config.enabled && world.level() != mc.level) {

			if (world.level() != null) {
				renderer.resetWorldCache();
				world.setLevel(null, accel, lights);
			}
			return;
		}
		if (world.level() != mc.level) renderer.resetWorldCache();

		world.setLevel(mc.level, accel, lights);
		if (mc.level == null) return;

		var levelState = gameRenderer.gameRenderState().levelRenderState;
		CameraRenderState cam = levelState.cameraRenderState;
		if (!cam.initialized) return;
		ClientLevel level = mc.level;

		int camSX = SectionPos.blockToSectionCoord(cam.pos.x), camSY = SectionPos.blockToSectionCoord(cam.pos.y),
				camSZ = SectionPos.blockToSectionCoord(cam.pos.z);
		int radius = mc.options.getEffectiveRenderDistance();
		prof.begin(pFrame);
		prof.begin(pTick);
		world.tick(camSX, camSY, camSZ, radius, accel, lights, config.enabled);
		prof.end(pTick);
		if (!config.enabled) return;

		if (!fillFrame(gameRenderer, cam, levelState.skyRenderState, level)) return;

		long cpu0 = System.nanoTime();
		prof.begin(pSlot);
		int slot = ring.begin();
		prof.end(pSlot);
		prof.addNanos(pWait, ring.lastWaitNanos());
		prof.addNanos(pRetire, ring.lastCollectNanos());
		VkCommandBuffer cb = ring.cb();
		try {
			Vk.fullBarrier(cb);
			timers.beginSlot(cb, slot);
			timers.mark(cb, slot, 0);
			prof.begin(pAtlas);
			pbr.update(cb);
			clouds.update(cb);
			prof.end(pAtlas);
			timers.mark(cb, slot, 1);
			prof.begin(pBlas);
			int pendingBefore = accel.pendingCount();
			accel.buildPending(cb, slot);
			blasBuiltLastFrame = Math.max(0, pendingBefore - accel.pendingCount());
			prof.end(pBlas);
			timers.mark(cb, slot, 2);
			updateAnchor(cam.pos.x, cam.pos.y, cam.pos.z);
			int ax = anchorX, ay = anchorY, az = anchorZ;
			EntityCapture capture = EntityCapture.get();
			prof.begin(pDynamic);
			boolean noEntities = DEBUG.contains("noentities");
			frame.weather = !noEntities && capture.captureWeather(levelState.weatherRenderState);
			frame.sunTexture = 0;
			if (frame.celestial > 0) {
				var atlas = mc.getAtlasManager().getAtlasOrThrow(net.minecraft.data.AtlasIds.CELESTIALS);
				var id = net.minecraft.resources.Identifier.withDefaultNamespace("sun");
				var sprite = atlas.getSprite(id);
				frame.sunTexture = Math.max(0, capture.registerTexture(atlas.getTextureView(), id));
				frame.sunUv.set(sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1());
				var moon = atlas.getSprite(net.minecraft.resources.Identifier.withDefaultNamespace(
						"moon/" + levelState.skyRenderState.moonPhase.getSerializedName()));
				frame.moonUv.set(moon.getU1(), moon.getV1(), moon.getU0(), moon.getV0());
			}
			uploadDynamic(cb, slot, entityCasters, noEntities ? EMPTY_QUADS : capture.casters, capture, ax, ay, az);
			uploadDynamic(cb, slot, entityOverlays, noEntities ? EMPTY_QUADS : capture.nonCasters, capture, ax, ay, az);
			uploadDynamic(cb, slot, playerShadow, noEntities ? EMPTY_QUADS : capture.playerShadow, capture, ax, ay, az);
			prof.end(pDynamic);
			prof.begin(pTlas);
			long tlas = accel.buildTlas(cb, slot, ax, ay, az, dynamic, DYNAMIC_MASKS);
			prof.end(pTlas);
			timers.mark(cb, slot, 3);
			prof.begin(pLights);
			if (!DEBUG.contains("nolights"))
				lights.update(camSX, camSY, camSZ, Math.min(radius, 32), level.getMinSectionY(), level.getMaxSectionY(), ax, ay, az);
			prof.end(pLights);
			prof.begin(pLightUpload);
			lights.upload(ax, ay, az);
			prof.end(pLightUpload);
			long[] blockMaps = pbr.lookup(TextureAtlas.LOCATION_BLOCKS);
			frame.normalView = blockMaps[0];
			frame.specularView = blockMaps[1];
			pbr.update(cb);
			frame.cloudView = clouds.view();
			fillClouds(levelState, gameRenderer.gameRenderState().optionsRenderState, ax, az);
			prof.begin(pTrace);
			drewWorld = renderer.record(cb, slot, tlas, accel.tableAddress(slot), lights, frame,
					ax, ay, az, capture.textureViews, HdrDisplay.active(), config.diffuseGi, config.worldGiCache,
					config.sampleGiLights, config.specularGi, giDenoiseEnabled(), rayReconstructionEnabled(),
					noEntities ? EMPTY_EMITTERS : capture.emitters);
			prof.end(pTrace);
			timers.mark(cb, slot, 4);
			Vk.fullBarrier(cb);
		} finally {
			ring.end();
			VulkanCommandEncoder encoder = vulkanDevice.createCommandEncoder();
			encoder.execute(cb);
			encoder.signalSemaphore(ring.timeline, ring.frameValue(), VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
		}
		double cpuMs = (System.nanoTime() - cpu0) / 1e6;
		cpuRecordMs = cpuRecordMs == 0 ? cpuMs : cpuRecordMs * 0.9 + cpuMs * 0.1;
		prof.end(pFrame);
		prof.endFrame();
		blasWindow = Math.max(blasWindow, blasBuiltLastFrame);
		if (System.nanoTime() - blasWindowStart > 1_000_000_000L) {
			blasMaxPerSecond = blasWindow;
			frameMsMaxLastSecond = frameMsWindowMax;
			frameMsWindowMax = 0;
			blasWindow = 0;
			blasWindowStart = System.nanoTime();
		}
		logStats();
	}

	private void updateAnchor(double x, double y, double z) {
		if (anchorX != Integer.MIN_VALUE && Math.abs(x - anchorX) < 1024 && Math.abs(y - anchorY) < 1024 && Math.abs(z - anchorZ) < 1024) return;
		anchorX = (int) Math.floor(x / 512) * 512;
		anchorY = (int) Math.floor(y / 512) * 512;
		anchorZ = (int) Math.floor(z / 512) * 512;
	}

	private void uploadDynamic(VkCommandBuffer cb, int slot, DynamicBlas blas, EntityCapture.Quads q, EntityCapture capture,
			int ax, int ay, int az) {
		int n = Math.min(q.count(), AccelManager.MAX_QUADS);
		if (n == 0) {
			blas.build(cb, slot, 0);
			return;
		}
		long p = blas.map(slot, n);
		float ox = (float) (capture.camX() - ax), oy = (float) (capture.camY() - ay), oz = (float) (capture.camZ() - az);
		float[] pos = q.pos.elements();
		for (int i = 0, m = n * 12; i < m; i += 3, p += 12) {
			MemoryUtil.memPutFloat(p, pos[i] + ox);
			MemoryUtil.memPutFloat(p + 4, pos[i + 1] + oy);
			MemoryUtil.memPutFloat(p + 8, pos[i + 2] + oz);
		}
		MemoryUtil.memFloatBuffer(p, n * 8).put(q.uv.elements(), 0, n * 8);
		p += (long) n * 32;
		MemoryUtil.memIntBuffer(p, n * 2).put(q.info.elements(), 0, n * 2);
		blas.build(cb, slot, n);
	}

	private void fillClouds(net.minecraft.client.renderer.state.level.LevelRenderState levelState,
							net.minecraft.client.renderer.state.OptionsRenderState options, int ax, int az) {
		var status = options.cloudStatus;
		boolean visible = status != net.minecraft.client.CloudStatus.OFF && ((levelState.cloudColor >>> 24) & 0xFF) > 0
				&& levelState.skyRenderState.skybox == DimensionType.Skybox.OVERWORLD;
		frame.cloudMode = !visible ? 0 : status == net.minecraft.client.CloudStatus.FANCY ? 2 : 1;
		double offset = (levelState.gameTime % (clouds.width * 400L)) + levelState.worldPartialTicks;
		double wrapX = clouds.width * 12.0, wrapZ = clouds.height * 12.0;
		frame.cloudOffsetX = (float) floorMod(ax + offset * 0.030000001, wrapX);
		frame.cloudOffsetZ = (float) floorMod(az + 3.96, wrapZ);
		frame.cloudBottomY = levelState.cloudHeight;
		int c = levelState.cloudColor;
		frame.cloudColor.set(((c >> 16) & 255) / 255f, ((c >> 8) & 255) / 255f, (c & 255) / 255f);
		frame.cloudRange = options.cloudRange * 16f;
	}

	private static double floorMod(double v, double m) {
		return v - Math.floor(v / m) * m;
	}

	private boolean fillFrame(GameRenderer gameRenderer, CameraRenderState cam, SkyRenderState sky, ClientLevel level) {
		var target = gameRenderer.mainRenderTarget();
		GpuTexture color = target.getColorTexture();
		if (!(color instanceof VulkanGpuTexture vkColor)) return false;
		frame.targetImage = vkColor.vkImage();
		frame.targetFormat = VulkanConst.toVk(color.getFormat());
		frame.width = target.width;
		frame.height = target.height;
		if (blockAtlas == null || !(blockAtlas.getTextureView() instanceof VulkanGpuTextureView atlasView)) return false;
		frame.albedoView = atlasView.vkImageView();

		frame.invViewProj.set(cam.projectionMatrix).mul(cam.viewRotationMatrix).invert();
		frame.camX = cam.pos.x;
		frame.camY = cam.pos.y;
		frame.camZ = cam.pos.z;

		boolean overworldSky = sky.skybox == DimensionType.Skybox.OVERWORLD;
		frame.celestial = overworldSky ? 1 : 0;
		frame.sunDir.set(0, 1, 0).rotateX(sky.sunAngle).rotateY((float) Math.toRadians(-90));
		frame.moonDir.set(0, 1, 0).rotateX(sky.moonAngle).rotateY((float) Math.toRadians(-90));
		frame.moonBrightness = overworldSky ? 0.15f + 0.85f * Math.abs(4 - sky.moonPhase.index()) / 4f : 0;
		if (sky.skyColor != null) frame.skyColor.set(sky.skyColor);
		else frame.skyColor.set(0.02f);
		if (sky.sunriseAndSunsetColor != null) frame.sunsetColor.set(sky.sunriseAndSunsetColor);
		else frame.sunsetColor.zero();
		frame.rainBrightness = overworldSky ? sky.rainBrightness : 1;
		frame.thunder = overworldSky ? level.getThunderLevel(1.0f) : 0;
		frame.diffuseRays = diffuseRays();
		frame.secondBounce = diffuseBounces() == 2;
		frame.starBrightness = sky.starBrightness;
		frame.starAngle = sky.starAngle;
		frame.underwater = cam.fogType == net.minecraft.world.level.material.FogType.WATER;
		if (frame.underwater) {
			var fog = cam.fogData;
			frame.waterFogColor.set(fog.color.x, fog.color.y, fog.color.z);
			frame.waterFogStart = fog.environmentalStart;
			frame.waterFogEnd = fog.environmentalEnd;
		}
		frame.timeSeconds = (System.nanoTime() - startNanos) / 1e9f;
		frame.dimension = level.dimension() == Level.NETHER ? 1 : level.dimension() == Level.END ? 2 : 0;
		return true;
	}

	void warmStartupRenderer(Minecraft client) {
		if (client.level != null || !config.enabled || resourceReload) return;
		if (state == State.UNINITIALIZED) {
			prepareStartupShader();
			if (startupShader.isDone()) bootstrap();
		}
		if (state == State.ACTIVE) {
			pbr.prepareAtlases();
			if (!warmedFrameResources) {
				var target = client.gameRenderer.mainRenderTarget();
				if (target != null && target.width > 0 && target.height > 0) {
					renderer.prepareOutput(target.width, target.height);
					entityCasters.prepareCapacity(1024);
					entityOverlays.prepareCapacity(256);
					playerShadow.prepareCapacity(256);
					warmedFrameResources = true;
				}
			}
		}
	}

	void prepareStartupShader() {
		if (state != State.UNINITIALIZED || !config.enabled) return;
		String id = selectedShaderPack();
		if (startupShader != null && id.equals(startupPackId)) return;
		startupPackId = id;
		startupShader = prepareShader(id, true, ForkJoinPool.commonPool());
	}

	private CompletableFuture<StartupShader> prepareShader(String id, boolean initial, Executor executor) {
		var requested = new LinkedHashMap<>(config.optionsFor(id));
		var zip = new LinkedHashMap<>(config.optionsFor(id + ".zip"));
		var builtin = new LinkedHashMap<>(config.optionsFor("builtin"));
		return CompletableFuture.supplyAsync(() -> {
			byte[] lut = initial ? TraceRenderer.prepareLut(false) : null;
			byte[] hdrLut = initial ? TraceRenderer.prepareLut(true) : null;
			try {
				ShaderPack candidate = readShaderPack(id);
				return compileStartup(candidate, candidate.id.equals(id) ? requested : zip, lut, hdrLut, null);
			} catch (Exception e) {
				if (!initial || id.equals("builtin")) throw new CompletionException(e);
				try {
					return compileStartup(ShaderPack.builtin(), builtin, lut, hdrLut, e.toString());
				} catch (Exception fallback) {
					fallback.addSuppressed(e);
					throw new CompletionException(fallback);
				}
			}
		}, executor);
	}

	private static StartupShader compileStartup(ShaderPack pack, Map<String, String> options, byte[] lut, byte[] hdrLut, String fallbackReason) {
		long started = System.nanoTime();
		ByteBuffer code = PackCompiler.compile(pack, options);
		try {
			byte[] spirv = new byte[code.remaining()];
			code.get(spirv);
			PathTracerClient.LOGGER.info("[pathtracer] prepared '{}' on the shader worker in {} ms",
					pack.name, (System.nanoTime() - started) / 1_000_000);
			return new StartupShader(pack, spirv, lut, hdrLut, fallbackReason);
		} finally {
			MemoryUtil.memFree(code);
		}
	}

	CompletableFuture<Void> reloadRenderResources(ResourceManager resources, Executor prepare,
												 PreparableReloadListener.PreparationBarrier barrier, Executor apply) {
		if (!config.enabled || state == State.UNSUPPORTED || PathTracerClient.isBlockedByOtherMods()) {
			return barrier.wait(null).thenAccept(ignored -> {});
		}
		resourceReload = true;
		String id = selectedShaderPack();
		boolean initial = state == State.UNINITIALIZED;
		return prepareShader(id, initial, prepare).handle(PreparedReload::new)
				.thenCompose(barrier::wait)
				.thenComposeAsync(prepared -> {
					if (!config.enabled || !id.equals(selectedShaderPack())) return CompletableFuture.completedFuture(null);
					if (state == State.UNINITIALIZED) {
						startupPackId = id;
						startupShader = prepared.failure == null ? CompletableFuture.completedFuture(prepared.shader)
								: CompletableFuture.failedFuture(prepared.failure);
						bootstrap();
					} else if (prepared.failure != null) {
						packError = prepared.failure.toString();
						PathTracerClient.LOGGER.error("Shader preparation during resource reload failed", prepared.failure);
					} else {
						try {
							installPreparedShader(prepared.shader);
							packError = null;
						} catch (RuntimeException e) {
							packError = e.toString();
							PathTracerClient.LOGGER.error("Failed to install reloaded shader pack", e);
						}
					}
					if (state != State.ACTIVE) return CompletableFuture.completedFuture(null);
					return pbr.prepareReload(resources, prepare).thenRunAsync(() -> {
						pbr.publishReload();
						uploadReloadTextures();
						PathTracerClient.LOGGER.info("[pathtracer] render resources ready before resource reload completion");
					}, apply);
				}, apply).whenCompleteAsync((ignored, failure) -> resourceReload = false, apply);
	}

	private void installPreparedShader(StartupShader prepared) {
		ByteBuffer code = MemoryUtil.memAlloc(prepared.spirv.length);
		try {
			renderer.setShader(code.put(prepared.spirv).flip());
		} finally {
			MemoryUtil.memFree(code);
		}
		pack = prepared.pack;
	}

	private void uploadReloadTextures() {
		boolean lut = renderer.needsLutUpload();
		ring.begin();
		try {
			renderer.uploadLut(ring.cb());
			pbr.update(ring.cb());
			clouds.update(ring.cb());
		} finally {
			VulkanCommandEncoder encoder = vulkanDevice.createCommandEncoder();
			encoder.execute(ring.end());
			encoder.signalSemaphore(ring.timeline, ring.frameValue(), VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
			encoder.submit();
			ring.awaitCurrent();
		}
		if (lut) PathTracerClient.LOGGER.info("[pathtracer] ACES 2.0 LUT uploaded to GPU");
	}

	private void bootstrap() {
		if (PathTracerClient.isBlockedByOtherMods()) {
			disable("Iris is installed: the path tracer and Iris cannot run together (С2)");
			return;
		}
		GpuDevice device = RenderSystem.getDevice();
		if (!(device instanceof FrontendGpuDevice frontend)) {
			disable("unknown GPU device implementation");
			return;
		}
		GpuDeviceBackend backend = ((FrontendGpuDeviceAccessor) frontend).pathtracer$backend();
		if (!(backend instanceof VulkanDevice vk)) {
			disable("the game is not running on the Vulkan backend (set Video Settings > Graphics API: Vulkan, or launch with --graphicsBackend vulkan)");
			return;
		}
		var caps = vk.vkDevice().getCapabilities();
		if (!caps.VK_KHR_ray_query || !caps.VK_KHR_acceleration_structure) {
			disable("GPU " + vk.getDeviceInfo().name() + " does not support hardware ray tracing (NVIDIA RTX required)");
			return;
		}
		try {
			StartupShader prepared = startupShader.join();
			startupShader = null;
			vulkanDevice = vk;
			ctx = new VkCtx(vk.vkDevice(), vk.graphicsQueue().vkQueue(), vk.graphicsQueue().queueFamilyIndex());
			ring = new FrameRing(ctx);
			accel = new AccelManager(ctx, ring, prof);
			lights = new LightGrid(ctx, ring);
			renderer = new TraceRenderer(ctx, ring, prepared.lut, prepared.hdrLut);
			pbr = new PbrLibrary(ctx, ring);
			EntityCapture.get().setPbrResolver(pbr::lookup);
			clouds = new CloudTexture(ctx, ring);
			timers = new dev.pathtracer.core.vk.GpuTimers(ctx, 5);
			entityCasters = new DynamicBlas(ctx, ring, accel.indexBuffer(), AccelManager.MAX_QUADS);
			entityOverlays = new DynamicBlas(ctx, ring, accel.indexBuffer(), AccelManager.MAX_QUADS);
			dynamic[0] = entityCasters;
			dynamic[1] = entityOverlays;
			playerShadow = new DynamicBlas(ctx, ring, accel.indexBuffer(), AccelManager.MAX_QUADS);
			dynamic[2] = playerShadow;
			pendingAtlases.forEach(pbr::onAtlasUploaded);
			pendingAtlases.clear();
			installPreparedShader(prepared);
			if (prepared.fallbackReason != null) {
				config.pack = "builtin";
				PathTracerClient.LOGGER.warn("Using the built-in shader pack: {}", prepared.fallbackReason);
				chat("pack error: " + prepared.fallbackReason, ChatFormatting.RED);
			}
			state = State.ACTIVE;
			if (config.denoiser == null) {
				config.denoiser = NgxRayReconstruction.supportedOn(vk.vkDevice())
						? Config.Denoiser.NVIDIA : Config.Denoiser.BUILTIN;
				config.save();
			}
			PathTracerClient.LOGGER.info("[pathtracer] active on {}, shader '{}' ready", ctx.deviceName, pack.name);
		} catch (Throwable t) {
			PathTracerClient.LOGGER.error("[pathtracer] initialization failed", t);
			disable("initialization failed: " + t);
		}
	}

	private void disable(String reason) {
		state = State.UNSUPPORTED;
		unsupportedReason = reason;
		PathTracerClient.LOGGER.warn("[pathtracer] disabled: {}", reason);
	}

	private void showReasonOnce() {
		if (reasonShown || state != State.UNSUPPORTED) return;
		var player = Minecraft.getInstance().player;
		if (player == null) return;
		player.sendSystemMessage(Component.literal("[Path Tracer] disabled: " + unsupportedReason).withStyle(ChatFormatting.YELLOW));
		reasonShown = true;
	}

	public static Path shaderPackDirectory() {
		return Minecraft.getInstance().gameDirectory.toPath().resolve("shaderpacks").resolve("pathtracer");
	}

	public boolean shadersEnabled() {
		return config.enabled;
	}

	public String selectedShaderPack() {
		return config.pack == null ? "builtin" : config.pack;
	}

	public String selectShaderPack(String id) {
		if (id == null) {
			setEnabled(false);
			return null;
		}
		String previous = config.pack;
		config.pack = id;
		if (state == State.ACTIVE && (pack == null || !id.equals(pack.id)) && !loadPack(false)) {
			config.pack = previous;
			return packError;
		}
		setEnabled(true);
		return null;
	}

	public static ShaderPack readShaderPack(String id) throws java.io.IOException {
		if (id.equals("builtin")) return ShaderPack.builtin();
		Path dir = shaderPackDirectory();
		Path p = dir.resolve(id);
		if (!Files.exists(p)) p = dir.resolve(id + ".zip");
		if (!Files.exists(p)) throw new java.io.IOException("pack not found: " + dir.resolve(id));
		return ShaderPack.fromPath(p);
	}

	public Map<String, String> shaderPackOptions(String id) {
		return config.optionsFor(id);
	}

	private String effectivePackOption(String key, String fallback) {
		if (pack == null) return fallback;
		var option = pack.options.get(key);
		if (option == null) return fallback;
		String value = option.normalize(config.optionsFor(pack.id).get(key));
		return value == null ? option.fallback() : value;
	}

	public String saveShaderPackOptions(ShaderPack candidate, Map<String, String> values) {
		if (values.equals(config.optionsFor(candidate.id))) return null;
		try {
			ByteBuffer spirv = PackCompiler.compile(candidate, values);
			try {
				if (state == State.ACTIVE && pack != null && pack.id.equals(candidate.id)) {
					renderer.setShader(spirv);
					pack = candidate;
					packError = null;
				}
			} finally {
				MemoryUtil.memFree(spirv);
			}
			config.putOptions(candidate.id, values);
			if (state == State.UNINITIALIZED) startupShader = null;
			config.save();
			prepareStartupShader();
			return null;
		} catch (RuntimeException e) {
			PathTracerClient.LOGGER.error("Failed to apply options for shader pack {}", candidate.id, e);
			return e.getMessage() == null ? e.toString() : e.getMessage();
		}
	}

	private void loadPack() {
		loadPack(true);
	}

	private boolean loadPack(boolean fallback) {
		long t0 = System.nanoTime();
		try {
			ShaderPack candidate = readShaderPack(selectedShaderPack());
			ByteBuffer spirv = PackCompiler.compile(candidate, config.optionsFor(candidate.id));
			try {
				renderer.setShader(spirv);
			} finally {
				MemoryUtil.memFree(spirv);
			}
			pack = candidate;
			packError = null;
			PathTracerClient.LOGGER.info("[pathtracer] pack '{}' compiled in {} ms", pack.name, (System.nanoTime() - t0) / 1_000_000);
			chat("pack '" + pack.name + "' loaded", ChatFormatting.GREEN);
			return true;
		} catch (Throwable t) {
			packError = t.getMessage() != null ? t.getMessage() : t.toString();
			PathTracerClient.LOGGER.error("[pathtracer] pack failed to compile:\n{}", packError);
			chat("pack error: " + packError, ChatFormatting.RED);
			if (fallback && !renderer.hasPipeline() && (config.pack != null && !config.pack.equals("builtin"))) {
				config.pack = "builtin";
				return loadPack(false);
			}
			return false;
		}
	}

	private static void chat(String msg, ChatFormatting color) {
		var player = Minecraft.getInstance().player;
		if (player != null) player.sendSystemMessage(Component.literal("[Path Tracer] " + msg).withStyle(color));
	}

	public void setEnabled(boolean enabled) {
		config.enabled = enabled;
		if (renderer != null) renderer.resetHistory();
		config.save();
		if (enabled) prepareStartupShader();
	}

	public void setDiffuseGi(boolean enabled) {
		config.diffuseGi = enabled;
		if (renderer != null) renderer.resetHistory();
		config.save();
	}

	public void setSkyLightPercent(int percent) {
		try {
			ShaderPack selected = pack != null ? pack : readShaderPack(config.pack);
			if (!selected.options.containsKey("PT_SKY_LIGHT_PERCENT")) {
				throw new IllegalArgumentException("The selected pack has no sky bounce brightness setting");
			}
			var values = new java.util.LinkedHashMap<>(config.optionsFor(selected.id));
			values.put("PT_SKY_LIGHT_PERCENT", Integer.toString(Math.clamp(percent, 100, 300)));
			String error = saveShaderPackOptions(selected, values);
			if (error != null) throw new IllegalStateException(error);
		} catch (java.io.IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}

	public int diffuseBounces() { return config.diffuseBounces >= 2 ? 2 : 1; }

	public void setDiffuseBounces(int bounces) {
		config.diffuseBounces = bounces == 2 ? 2 : 1;
		if (renderer != null) renderer.resetWorldCache();
		config.save();
	}

	public int diffuseRays() {
		return config.diffuseRays >= 4 ? 4 : config.diffuseRays >= 2 ? 2 : 1;
	}

	public void setDiffuseRays(int rays) {
		config.diffuseRays = rays;
		if (renderer != null) renderer.resetHistory();
		config.save();
	}

	public boolean diffuseGiEnabled() { return config.diffuseGi; }
	public boolean specularGiEnabled() { return config.specularGi; }
	public Config.Denoiser denoiser() {
		return config.denoiser == null ? Config.Denoiser.BUILTIN : config.denoiser;
	}
	public boolean giDenoiseEnabled() { return denoiser() != Config.Denoiser.OFF; }
	public boolean rayReconstructionEnabled() { return denoiser() == Config.Denoiser.NVIDIA; }

	public void setDenoiser(Config.Denoiser mode) {
		if (config.denoiser == mode) return;
		config.denoiser = mode;
		if (renderer != null) renderer.resetHistory();
		config.save();
	}

	public void setRayReconstruction(boolean enabled) {
		if (enabled || rayReconstructionEnabled()) setDenoiser(enabled ? Config.Denoiser.NVIDIA : Config.Denoiser.BUILTIN);
	}

	public void setGiDenoise(boolean enabled) {
		setDenoiser(enabled ? Config.Denoiser.BUILTIN : Config.Denoiser.OFF);
	}

	public void setSpecularGi(boolean enabled) {
		config.specularGi = enabled;
		if (renderer != null) renderer.resetHistory();
		config.save();
	}

	public void setGiOptions(boolean cache, boolean sampleLights) {
		config.worldGiCache = cache;
		config.sampleGiLights = sampleLights;
		if (renderer != null) renderer.resetWorldCache();
		config.save();
	}

	public void reloadPack() {
		if (state == State.ACTIVE) loadPack();
	}

	public void startFrameBenchmark() {
		lastFrameNanos = 0;
		benchmarkFrames = new int[BENCHMARK_BUCKETS];
		benchmarkCount = 0;
		benchmarkMax = 0;
		slowFrames.clear();
		benchmarkGc = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans();
		benchmarkThread = java.lang.management.ManagementFactory.getThreadMXBean();
	}

	public com.google.gson.JsonObject finishFrameBenchmark() {
		var report = new com.google.gson.JsonObject();
		if (benchmarkFrames == null) return report;
		report.addProperty("frames", benchmarkCount);
		if (benchmarkCount > 0) {
			int rank = (int) Math.ceil(benchmarkCount * 0.99);
			int bucket = 0;
			while (bucket < BENCHMARK_BUCKETS - 1 && (rank -= benchmarkFrames[bucket]) > 0) bucket++;
			report.addProperty("p99_ms", round2(bucket == BENCHMARK_BUCKETS - 1
					? benchmarkMax : Math.min((bucket + 1) / 8.0, benchmarkMax)));
			report.addProperty("worst_ms", round2(benchmarkMax));
		}
		var details = new com.google.gson.JsonArray();
		slowFrames.stream().sorted(java.util.Comparator.comparingDouble(SlowFrame::ms).reversed()).forEach(sample -> {
			var entry = new com.google.gson.JsonObject();
			entry.addProperty("frame", sample.number);
			entry.addProperty("ms", round2(sample.ms));
			entry.addProperty("gc_collection_ms_observed", sample.gcMs);
			if (sample.threadNanos >= 0) entry.addProperty("render_thread_cpu_ms", round2(sample.threadNanos / 1e6));
			entry.addProperty("tracing", sample.tracing);
			var stages = new com.google.gson.JsonObject();
			sample.stages.forEach((name, nanos) -> stages.addProperty(name, round2(nanos / 1e6)));
			entry.add("stages_ms", stages);
			details.add(entry);
		});
		report.add("slowest_frames", details);
		slowFrames.clear();
		benchmarkFrames = null;
		return report;
	}

	public com.google.gson.JsonObject stats() {
		com.google.gson.JsonObject o = new com.google.gson.JsonObject();
		o.addProperty("state", state.name().toLowerCase(java.util.Locale.ROOT));
		o.addProperty("enabled", config.enabled);
		o.addProperty("active", isActive());
		o.addProperty("hdr_requested", config.hdr);
		o.addProperty("hdr_available", HdrDisplay.available());
		o.addProperty("hdr_active", HdrDisplay.active());
		o.addProperty("diffuse_gi", config.diffuseGi);
		o.addProperty("specular_gi", config.specularGi);
		o.addProperty("gi_denoise", giDenoiseEnabled());
		o.addProperty("denoiser", denoiser().name().toLowerCase(java.util.Locale.ROOT));
		o.addProperty("ray_reconstruction", renderer != null && renderer.rayReconstructionActive());
		o.addProperty("ray_reconstruction_requested", rayReconstructionEnabled());
		o.addProperty("diffuse_rays", diffuseRays());
		o.addProperty("diffuse_bounces", diffuseBounces());
		o.addProperty("sky_light_percent", Double.parseDouble(effectivePackOption("PT_SKY_LIGHT_PERCENT", "200")));
		o.addProperty("tone_mapping", !effectivePackOption("PT_TONE_MAPPING", "1").equals("0"));
		o.addProperty("weather_traced", frame.weather);
		o.addProperty("underwater", frame.underwater);
		o.addProperty("entity_lights", EntityCapture.get().emitters.size() / 6);
		o.addProperty("world_gi_cache", config.worldGiCache);
		o.addProperty("sample_gi_lights", config.sampleGiLights);
		if (state != State.ACTIVE) {
			o.addProperty("reason", unsupportedReason);
			return o;
		}
		o.addProperty("pack", pack == null ? null : pack.name);
		o.addProperty("pack_error", packError);
		o.addProperty("sections", accel.sectionCount());
		o.addProperty("sections_pending", accel.pendingCount());
		o.addProperty("sections_dirty", world.dirtyCount());
		o.addProperty("sections_meshing", world.inFlight());
		o.addProperty("tlas_instances", accel.instanceCount());
		o.addProperty("block_lights", lights.lightCount());
		o.addProperty("entity_quads", entityCasters.quadCount);
		o.addProperty("player_shadow_quads", playerShadow.quadCount);
		o.addProperty("overlay_quads", entityOverlays.quadCount);
		o.addProperty("entity_textures", EntityCapture.get().textureCount());
		com.google.gson.JsonObject time = new com.google.gson.JsonObject();
		time.addProperty("gpu_atlas_cloud_uploads_ms", round2(timers.ms(0)));
		time.addProperty("gpu_section_blas_ms", round2(timers.ms(1)));
		time.addProperty("gpu_entity_blas_tlas_ms", round2(timers.ms(2)));
		time.addProperty("gpu_trace_ms", round2(timers.ms(3)));
		time.addProperty("section_snapshots_created", world.sectionSnapshotsCreated());
		time.addProperty("section_snapshots_reused", world.sectionSnapshotsReused());
		var passTimings = new com.google.gson.JsonObject();
		renderer.addPassTimings(passTimings);
		if (!passTimings.isEmpty()) time.add("gpu_pass_ms", passTimings);
		time.addProperty("blas_built_max_per_frame_last_s", blasMaxPerSecond);
		time.addProperty("frame_ms_avg", round2(frameMsAvg));
		time.addProperty("frame_ms_max_last_s", round2(frameMsMaxLastSecond));
		com.google.gson.JsonObject cpu = new com.google.gson.JsonObject();
		for (var e : prof.sections().entrySet()) {
			com.google.gson.JsonObject sec = new com.google.gson.JsonObject();
			sec.addProperty("avg_ms", round2(e.getValue().avgMs));
			sec.addProperty("max_ms_last_s", round2(e.getValue().maxMs));
			cpu.add(e.getKey(), sec);
		}
		time.add("cpu", cpu);
		long gcCount = 0, gcMs = 0;
		for (var gc : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
			gcCount += Math.max(0, gc.getCollectionCount());
			gcMs += Math.max(0, gc.getCollectionTime());
		}
		time.addProperty("gc_collections", gcCount);
		time.addProperty("gc_time_ms_total", gcMs);
		time.addProperty("cpu_record_ms", round2(cpuRecordMs));
		time.addProperty("fps", Minecraft.getInstance().getFps());
		var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
		time.addProperty("resolution", target.width + "x" + target.height);
		o.add("timing", time);

		com.google.gson.JsonObject mem = new com.google.gson.JsonObject();
		long[] sec = accel.sectionMemoryBytes();
		mem.addProperty("section_vertex_data", sec[0]);
		mem.addProperty("section_blas", sec[1]);
		mem.addProperty("section_blas_compaction_saved", sec[2]);
		mem.addProperty("entity_dynamic", entityCasters.memoryBytes() + entityOverlays.memoryBytes() + playerShadow.memoryBytes());
		mem.addProperty("diffuse_gi_buffers", renderer.giBufferBytes());
		mem.addProperty("world_gi_cache", renderer.worldCacheBytes());
		mem.addProperty("pathtracer_total", vmaAllocatedBytes(ctx.vma));
		mem.addProperty("vanilla_total", vmaAllocatedBytes(vulkanDevice.vma()));
		try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {

			var memProps = org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties.calloc(stack);
			org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties(ctx.physicalDevice, memProps);
			var budgets = org.lwjgl.util.vma.VmaBudget.calloc(memProps.memoryHeapCount(), stack);
			org.lwjgl.util.vma.Vma.vmaGetHeapBudgets(ctx.vma, budgets);
			long usage = 0, budget = 0, heapSize = 0;
			for (int h = 0; h < memProps.memoryHeapCount(); h++) {
				if ((memProps.memoryHeaps(h).flags() & org.lwjgl.vulkan.VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) == 0) continue;
				usage += budgets.get(h).usage();
				budget += budgets.get(h).budget();
				heapSize += memProps.memoryHeaps(h).size();
			}
			mem.addProperty("process_vram_usage", usage);
			mem.addProperty("process_vram_without_pathtracer", usage - vmaAllocatedBytes(ctx.vma));
			mem.addProperty("vram_budget", budget);
			mem.addProperty("vram_total", heapSize);
			mem.addProperty("memory_budget_ext", ctx.device.getCapabilities().VK_EXT_memory_budget);
		}
		o.add("memory", mem);
		return o;
	}

	private static double round2(double v) {
		return Math.round(v * 100) / 100.0;
	}

	private static long vmaAllocatedBytes(long vma) {
		try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
			var stats = org.lwjgl.util.vma.VmaTotalStatistics.calloc(stack);
			org.lwjgl.util.vma.Vma.vmaCalculateStatistics(vma, stats);
			return stats.total().statistics().allocationBytes();
		}
	}

	private void watchSources() {
		if (state != State.ACTIVE || !net.fabricmc.loader.api.FabricLoader.getInstance().isDevelopmentEnvironment()) return;
		long now = System.nanoTime();
		if (now - lastSourceCheck < 1_000_000_000L) return;
		lastSourceCheck = now;
		try {
			ShaderPack p = readShaderPack(selectedShaderPack());
			int h = java.util.Objects.hashCode(ShaderPack.classpath("/assets/pathtracer/shaders/core/trace.comp"));
			h = h * 31 + java.util.Objects.hashCode(ShaderPack.classpath("/assets/pathtracer/shaders/pt/api.glsl"));
			h = h * 31 + java.util.Objects.hashCode(ShaderPack.classpath("/assets/pathtracer/shaders/pt/labpbr.glsl"));
			h = h * 31 + java.util.Objects.hashCode(p.read("pack.json"));
			for (String file : p.entryPoints.values()) h = h * 31 + java.util.Objects.hashCode(p.read(file));
			if (sourceHash != 0 && h != sourceHash) {
				PathTracerClient.LOGGER.info("[pathtracer] shader sources changed, reloading pack");
				loadPack();
			}
			sourceHash = h;
		} catch (Exception e) {
			PathTracerClient.LOGGER.warn("[pathtracer] source watch failed: {}", e.toString());
		}
	}

	private void pollKeys() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gui.screen() != null) return;
		boolean f7 = InputConstants.isKeyDown(InputConstants.KEY_F7);
		boolean f8 = InputConstants.isKeyDown(InputConstants.KEY_F8);
		if (f7 && !f7Down) {
			config.enabled = !config.enabled;
			config.save();
			chat(config.enabled ? "enabled" : "disabled (vanilla renderer)", ChatFormatting.GRAY);
		}
		if (f8 && !f8Down && state == State.ACTIVE) loadPack();
		f7Down = f7;
		f8Down = f8;
	}

	private void logStats() {
		long now = System.nanoTime();
		if (now - lastStatsLog < 5_000_000_000L) return;
		lastStatsLog = now;
		PathTracerClient.LOGGER.info("[pathtracer] sections {} (pending {}, dirty {}, meshing {}), instances {}, lights {}",
				accel.sectionCount(), accel.pendingCount(), world.dirtyCount(), world.inFlight(), accel.instanceCount(), lights.lightCount());
	}
}
