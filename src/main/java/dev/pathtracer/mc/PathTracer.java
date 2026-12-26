package dev.pathtracer.mc;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import dev.pathtracer.core.render.AccelManager;
import dev.pathtracer.core.render.CutoutAtlas;
import dev.pathtracer.core.render.DlssMode;
import dev.pathtracer.mc.entity.EntityCapture;
import dev.pathtracer.core.render.FrameParams;
import dev.pathtracer.core.render.LightGrid;
import dev.pathtracer.core.render.NgxRayReconstruction;
import dev.pathtracer.core.render.TraceRenderer;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import dev.pathtracer.mc.ShaderPreparation.PreparedShader;
import dev.pathtracer.mc.mixin.FrontendGpuDeviceAccessor;
import dev.pathtracer.mc.pack.PackCompiler;
import dev.pathtracer.mc.pack.ShaderPack;
import dev.pathtracer.mc.world.WorldTracker;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.chunk.LevelChunk;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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
	private EnvironmentTexture clouds;
	private EnvironmentTexture caustics;
	private dev.pathtracer.core.vk.GpuTimers timers;
	private final FrameStatistics statistics = new FrameStatistics();
	private final dev.pathtracer.core.CpuProfile.Section pTick = prof.section("world_tick"), pBlas = prof.section("blas_upload_record"),
			pDynamic = prof.section("entities_upload"), pTlas = prof.section("tlas_write"),
			pLights = prof.section("light_grid"), pLightUpload = prof.section("light_grid_upload"),
			pVanilla = prof.section("vanilla_render_level"), pHook = prof.section("tracer_hook"),
			pSlot = prof.section("frame_slot_begin"), pWait = prof.section("gpu_timeline_wait"),
			pRetire = prof.section("gpu_resource_retire"), pTrace = prof.section("trace_record"),
			pAtlas = prof.section("atlas_cloud_uploads"), pFrame = prof.section("total");
	private final FrameBenchmark benchmark = new FrameBenchmark();
	private boolean restirGi = true;

	private static final String DEBUG = String.valueOf(System.getenv("PATHTRACER_DEBUG"));

	private int anchorX = Integer.MIN_VALUE, anchorY, anchorZ;
	private EntityGeometry entities;
	private static final it.unimi.dsi.fastutil.floats.FloatArrayList EMPTY_EMITTERS = new it.unimi.dsi.fastutil.floats.FloatArrayList();
	private ShaderPack pack;
	private String packError;
	private String startupPackId;
	private boolean warmedFrameResources;
	private boolean resourceReload;
	private boolean switchingPack;
	private long switchStarted;
	private volatile long startupStarted;
	private int reportedProgress;
	private volatile boolean shaderPrepared;
	private CompletableFuture<Void> pipelineBuild;
	private boolean drewWorld;
	private int vignetteTint;
	private CompletableFuture<PreparedShader> startupShader;
	private record PreparedReload(PreparedShader shader, Throwable failure) {}

	private TextureAtlas blockAtlas;
	private SpriteLoader.Preparations blockAtlasPrep;

	private boolean f7Down, f8Down;
	private final FrameCapture frameCapture = new FrameCapture(frame);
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
		if (accel != null) prepareCutouts();
		if (pbr != null) pbr.invalidateSingles();
		if (clouds != null) clouds.invalidate();
		if (caustics != null) caustics.invalidate();
		world.invalidateAll();
	}

	private void prepareCutouts() {
		if (blockAtlasPrep == null || !accel.supportsOpacityMaps()) return;
		CutoutAtlas atlas = new CutoutAtlas();

		for (var sprite : blockAtlasPrep.regions().values()) {
			var contents = sprite.contents();
			if (contents.isAnimated() || contents.width() != 16 || contents.height() != 16) continue;
			if (!contents.transparency().hasTransparent() || contents.transparency().hasTranslucent()) continue;
			boolean[] opaque = new boolean[256];

			for (int pixel = 0; pixel < opaque.length; pixel++) {
				opaque[pixel] = !contents.isTransparent(0, pixel % 16, pixel / 16);
			}

			atlas.add(Math.round(sprite.getU0() * 65535), Math.round(sprite.getV0() * 65535),
					Math.round(sprite.getU1() * 65535), Math.round(sprite.getV1() * 65535), opaque);
		}

		accel.setCutouts(atlas);
	}

	public void onChunkLoad(ClientLevel level, LevelChunk chunk) {
		world.onChunkLoad(level, chunk);
	}

	public void onChunkUnload(ClientLevel level, LevelChunk chunk) {
		if (accel != null) world.onChunkUnload(level, chunk, accel, lights);
	}

	public void shutdown() {
		world.close();
		if (pipelineBuild != null) pipelineBuild.handle((ignored, error) -> null).join();
		if (state != State.ACTIVE && pipelineBuild == null) return;
		vkDeviceWaitIdle(ctx.device);
		renderer.close();
		pbr.close();
		clouds.close();
		caustics.close();
		timers.close();
		entities.close();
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

	public Reflex.Mode reflexMode() {
		return config.reflex == null ? Reflex.Mode.OFF : config.reflex;
	}

	public void setReflexMode(Reflex.Mode mode) {
		config.reflex = mode;
		config.save();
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
		benchmark.record(statistics.beginFrame(), isActive(), prof);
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
		if (switchingPack) return;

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

		if (!frameCapture.fillFrame(gameRenderer, cam, levelState.skyRenderState, level, blockAtlas, pack, config)) return;

		frame.diffuseRays = diffuseRays();
		frame.restirGi = restirGi;
		frame.giDenoise = giDenoiseEnabled();
		frame.rayReconstruction = rayReconstructionEnabled();
		frame.dlss = dlssMode();
		frame.halfResRrGi = config.halfResRrGi;
		frame.secondBounce = diffuseBounces() == 2;
		frame.renderDistanceBlocks = radius * 16;

		int blasBuilt;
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
			caustics.update(cb);
			prof.end(pAtlas);
			timers.mark(cb, slot, 1);
			prof.begin(pBlas);
			int pendingBefore = accel.pendingCount();
			accel.buildPending(cb, slot);
			accel.updateCamera(cam.pos.x, cam.pos.y, cam.pos.z);
			blasBuilt = Math.max(0, pendingBefore - accel.pendingCount());
			prof.end(pBlas);
			timers.mark(cb, slot, 2);
			updateAnchor(cam.pos.x, cam.pos.y, cam.pos.z);
			int ax = anchorX, ay = anchorY, az = anchorZ;
			EntityCapture capture = EntityCapture.get();
			prof.begin(pDynamic);
			boolean noEntities = DEBUG.contains("noentities");
			frame.weather = !noEntities && capture.captureWeather(levelState.weatherRenderState);
			frame.sunTexture = 0;
			frame.endSkyTexture = 0;
			frame.endFlash.zero();
			if (frame.celestial > 0) {
				var atlas = mc.getAtlasManager().getAtlasOrThrow(net.minecraft.data.AtlasIds.CELESTIALS);
				var id = net.minecraft.resources.Identifier.withDefaultNamespace("sun");
				var sprite = atlas.getSprite(id);
				frame.sunTexture = Math.max(0, capture.registerTexture(atlas.getTextureView(), id));
				frame.sunUv.set(sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1());
				var moon = atlas.getSprite(net.minecraft.resources.Identifier.withDefaultNamespace(
						"moon/" + levelState.skyRenderState.moonPhase.getSerializedName()));
				frame.moonUv.set(moon.getU1(), moon.getV1(), moon.getU0(), moon.getV0());
			} else if (frame.dimension == 2) {
				var skyId = net.minecraft.resources.Identifier.withDefaultNamespace("textures/environment/end_sky.png");
				var skyView = mc.getTextureManager().getTexture(skyId).getTextureView();
				frame.endSkyTexture = Math.max(0, capture.registerTexture(skyView, skyId));
				var flash = level.endFlashState();
				float intensity = flash == null ? 0.0f : flash.getIntensity(mc.getDeltaTracker().getGameTimeDeltaPartialTick(false));

				if (flash != null && intensity > 1.0e-5f) {
					var atlas = mc.getAtlasManager().getAtlasOrThrow(net.minecraft.data.AtlasIds.CELESTIALS);
					var id = net.minecraft.resources.Identifier.withDefaultNamespace("end_flash");
					var sprite = atlas.getSprite(id);
					frame.sunTexture = Math.max(0, capture.registerTexture(atlas.getTextureView(), id));
					frame.endFlashUv.set(sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1());
					frame.endFlash.set(flash.getXAngle(), flash.getYAngle(), intensity);
				}
			}
			entities.upload(cb, slot, capture, !noEntities, frame.rayReconstruction, ax, ay, az);
			prof.end(pDynamic);
			prof.begin(pTlas);
			long tlas = entities.buildTlas(cb, slot, ax, ay, az);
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
			frame.causticsView = caustics.view();
			frameCapture.fillClouds(levelState, gameRenderer.gameRenderState().optionsRenderState, clouds, ax, az);
			frame.hdr = HdrDisplay.active();
			prof.begin(pTrace);
			drewWorld = renderer.record(cb, slot, tlas, accel.tableAddress(slot), lights, frame,
					ax, ay, az, capture.textureViews, noEntities ? EMPTY_EMITTERS : capture.emitters);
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
		prof.end(pFrame);
		prof.endFrame();
		statistics.endFrame(cpuMs, blasBuilt);
		logStats();
	}

	private void updateAnchor(double x, double y, double z) {
		if (anchorX != Integer.MIN_VALUE && Math.abs(x - anchorX) < 1024 && Math.abs(y - anchorY) < 1024 && Math.abs(z - anchorZ) < 1024) return;
		anchorX = (int) Math.floor(x / 512) * 512;
		anchorY = (int) Math.floor(y / 512) * 512;
		anchorZ = (int) Math.floor(z / 512) * 512;
	}

	void warmStartupRenderer(Minecraft client) {
		if (client.level != null || !config.enabled || resourceReload || switchingPack) return;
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
					entities.prepareCapacity();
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
		startupShader = ShaderPreparation.prepare(shaderPackDirectory(), config, id, true, ForkJoinPool.commonPool());
	}

	public float loadingProgress(float vanilla) {
		long start = startupStarted;
		if (start == 0) return vanilla;

		float seconds = (System.nanoTime() - start) * 1.0e-9f;
		float shader = shaderPrepared ? 1.0f : Math.min(0.94f, seconds / 21.0f);
		float pipelines = renderer == null ? 0.0f : renderer.pipelineProgress();
		float progress = 0.18f * vanilla + 0.33f * shader + 0.46f * pipelines;
		if (progress * 100 >= reportedProgress + 5) {
			reportedProgress = (int) (progress * 100);
			PathTracerClient.LOGGER.debug("Loading overlay {}%, vanilla {}, pipelines {}", reportedProgress, vanilla, pipelines);
		}

		return progress;
	}

	CompletableFuture<Void> reloadRenderResources(ResourceManager resources, Executor prepare,
												 PreparableReloadListener.PreparationBarrier barrier, Executor apply) {
		if (!config.enabled || state == State.UNSUPPORTED || PathTracerClient.isBlockedByOtherMods()) {
			return barrier.wait(null).thenAccept(ignored -> {});
		}
		resourceReload = true;
		String id = selectedShaderPack();
		boolean initial = state == State.UNINITIALIZED;
		if (initial) {
			shaderPrepared = false;
			startupStarted = System.nanoTime();
		}

		return ShaderPreparation.prepare(shaderPackDirectory(), config, id, initial, prepare).handle((shader, failure) -> {
					if (initial) shaderPrepared = true;
					return new PreparedReload(shader, failure);
				})
				.thenCompose(barrier::wait)
				.thenComposeAsync(prepared -> {
					if (!config.enabled || !id.equals(selectedShaderPack())) return CompletableFuture.<Void>completedFuture(null);
					if (state == State.UNINITIALIZED) {
						startupPackId = id;
						startupShader = prepared.failure == null ? CompletableFuture.completedFuture(prepared.shader)
								: CompletableFuture.failedFuture(prepared.failure);
						return bootstrap(prepare, apply);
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
					return CompletableFuture.<Void>completedFuture(null);
				}, apply).thenComposeAsync(ignored -> {
					if (!config.enabled || !id.equals(selectedShaderPack()) || state != State.ACTIVE) {
						return CompletableFuture.completedFuture(null);
					}

					return pbr.prepareReload(resources, prepare).thenRunAsync(() -> {
						pbr.publishReload();
						uploadReloadTextures();
						PathTracerClient.LOGGER.info("[pathtracer] render resources ready before resource reload completion");
					}, apply);
				}, apply).whenCompleteAsync((ignored, failure) -> {
					startupStarted = 0;
					resourceReload = false;
				}, apply);
	}

	private void installPreparedShader(PreparedShader prepared) {
		buildPipelines(prepared);
		renderer.publishShader();
		pack = prepared.pack();
	}

	private void buildPipelines(PreparedShader prepared) {
		ByteBuffer code = MemoryUtil.memAlloc(prepared.spirv().length);
		try {
			renderer.prepareShader(code.put(prepared.spirv()).flip());
		} finally {
			MemoryUtil.memFree(code);
		}
	}

	private void uploadReloadTextures() {
		boolean lut = renderer.needsLutUpload();
		ring.begin();
		try {
			renderer.uploadLut(ring.cb());
			pbr.update(ring.cb());
			clouds.update(ring.cb());
			caustics.update(ring.cb());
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
		bootstrap(Runnable::run, Runnable::run).join();
	}

	private CompletableFuture<Void> bootstrap(Executor prepare, Executor apply) {
		if (PathTracerClient.isBlockedByOtherMods()) {
			disable("Iris is installed: the path tracer and Iris cannot run together (РЎ2)");
			return CompletableFuture.completedFuture(null);
		}
		GpuDevice device = RenderSystem.getDevice();
		if (!(device instanceof FrontendGpuDevice frontend)) {
			disable("unknown GPU device implementation");
			return CompletableFuture.completedFuture(null);
		}
		GpuDeviceBackend backend = ((FrontendGpuDeviceAccessor) frontend).pathtracer$backend();
		if (!(backend instanceof VulkanDevice vk)) {
			disable("the game is not running on the Vulkan backend (set Video Settings > Graphics API: Vulkan, or launch with --graphicsBackend vulkan)");
			return CompletableFuture.completedFuture(null);
		}
		var caps = vk.vkDevice().getCapabilities();
		if (!caps.VK_KHR_ray_query || !caps.VK_KHR_acceleration_structure) {
			disable("GPU " + vk.getDeviceInfo().name() + " does not support hardware ray tracing (NVIDIA RTX required)");
			return CompletableFuture.completedFuture(null);
		}
		try {
			PreparedShader prepared = startupShader.join();
			startupShader = null;
			vulkanDevice = vk;
			ctx = new VkCtx(vk.vkDevice(), vk.graphicsQueue().vkQueue(), vk.graphicsQueue().queueFamilyIndex());
			ring = new FrameRing(ctx);
			accel = new AccelManager(ctx, ring, prof);
			prepareCutouts();
			lights = new LightGrid(ctx, ring);
			renderer = new TraceRenderer(ctx, ring, prepared.lut(), prepared.hdrLut(), ShaderPreparation.shaderCache());
			pbr = new PbrLibrary(ctx, ring);
			EntityCapture.get().setPbrResolver(pbr::lookup);
			clouds = new EnvironmentTexture(ctx, ring, EnvironmentTexture.CLOUDS);
			caustics = new EnvironmentTexture(ctx, ring, EnvironmentTexture.CAUSTICS);
			timers = new dev.pathtracer.core.vk.GpuTimers(ctx, 5);
			entities = new EntityGeometry(ctx, ring, accel);
			pendingAtlases.forEach(pbr::onAtlasUploaded);
			pendingAtlases.clear();
			pipelineBuild = CompletableFuture.runAsync(() -> buildPipelines(prepared), prepare);
			return pipelineBuild.thenRunAsync(() -> {
				renderer.publishShader();
				pack = prepared.pack();
				if (prepared.fallbackReason() != null) {
					config.pack = "builtin";
					PathTracerClient.LOGGER.warn("Using the built-in shader pack: {}", prepared.fallbackReason());
					chat("pack error: " + prepared.fallbackReason(), ChatFormatting.RED);
				}
				state = State.ACTIVE;
				if (config.denoiser == null) {
					config.denoiser = NgxRayReconstruction.supportedOn(vk.vkDevice())
							? Config.Denoiser.NVIDIA : Config.Denoiser.BUILTIN;
					config.save();
				}
				PathTracerClient.LOGGER.info("[pathtracer] active on {}, shader '{}' ready", ctx.deviceName, pack.name);
				pipelineBuild = null;
			}, apply).exceptionallyAsync(failure -> {
				PathTracerClient.LOGGER.error("[pathtracer] initialization failed", failure);
				disable("initialization failed: " + failure);
				return null;
			}, apply);
		} catch (Throwable t) {
			PathTracerClient.LOGGER.error("[pathtracer] initialization failed", t);
			disable("initialization failed: " + t);
			return CompletableFuture.completedFuture(null);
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
		player.sendSystemMessage(Component.literal("[LuxelWave] disabled: " + unsupportedReason).withStyle(ChatFormatting.YELLOW));
		reasonShown = true;
	}

	public static Path shaderPackDirectory() {
		return Minecraft.getInstance().gameDirectory.toPath().resolve("shaderpacks");
	}

	public boolean shadersEnabled() {
		return config.enabled;
	}

	public String selectedShaderPack() {
		return config.pack == null ? "builtin" : config.pack;
	}

	public float packSwitchProgress() {
		if (!switchingPack) return 1.0f;

		if (pipelineBuild == null || renderer == null) {
			float elapsed = (System.nanoTime() - switchStarted) * 1.0e-9f;
			return 0.05f + 0.35f * elapsed / (elapsed + 10.0f);
		}

		return 0.4f + 0.6f * renderer.pipelineProgress();
	}

	public CompletableFuture<Void> selectShaderPack(String id) {
		if (switchingPack || resourceReload) {
			return CompletableFuture.failedFuture(new IllegalStateException("Reload already in progress"));
		}

		if (id == null || (state == State.ACTIVE && pack != null && id.equals(pack.id))) {
			setEnabled(id != null);
			return CompletableFuture.completedFuture(null);
		}

		if (state == State.UNSUPPORTED) {
			return CompletableFuture.failedFuture(new IllegalStateException(unsupportedReason));
		}

		switchStarted = System.nanoTime();
		switchingPack = true;
		Executor worker = ForkJoinPool.commonPool();
		Minecraft client = Minecraft.getInstance();
		boolean initial = state == State.UNINITIALIZED;

		return ShaderPreparation.prepare(shaderPackDirectory(), config, id, initial, false, worker)
				.thenComposeAsync(prepared -> {
					if (initial) {
						startupPackId = id;
						startupShader = CompletableFuture.completedFuture(prepared);
						return bootstrap(worker, client);
					}

					pipelineBuild = CompletableFuture.runAsync(() -> buildPipelines(prepared), worker);
					return pipelineBuild.thenRunAsync(() -> {
						renderer.publishShader();
						pack = prepared.pack();
					}, client);
				}, client)
				.thenRunAsync(() -> {
					if (state != State.ACTIVE) throw new IllegalStateException(unsupportedReason);

					config.pack = id;
					packError = null;
					setEnabled(true);
					PathTracerClient.LOGGER.info("[pathtracer] switched to shader pack '{}'", pack.name);
				}, client)
				.whenCompleteAsync((ignored, failure) -> {
					switchingPack = false;

					if (state == State.ACTIVE) pipelineBuild = null;

					if (failure != null) {
						packError = failure.toString();
						PathTracerClient.LOGGER.error("Failed to switch to shader pack {}", id, failure);
					}
				}, client);
	}

	public static ShaderPack readShaderPack(String id) throws java.io.IOException {
		return ShaderPreparation.read(shaderPackDirectory(), id);
	}

	public Map<String, String> shaderPackOptions(String id) {
		return config.optionsFor(id);
	}

	public String saveShaderPackOptions(ShaderPack candidate, Map<String, String> values) {
		if (values.equals(config.optionsFor(candidate.id))) return null;
		try {
			ByteBuffer spirv = PackCompiler.compile(candidate, values, ShaderPreparation.shaderCache());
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
			ByteBuffer spirv = PackCompiler.compile(candidate, config.optionsFor(candidate.id), ShaderPreparation.shaderCache());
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
		if (player != null) player.sendSystemMessage(Component.literal("[LuxelWave] " + msg).withStyle(color));
	}

	public void setEnabled(boolean enabled) {
		config.enabled = enabled;
		if (renderer != null) renderer.resetHistory();
		config.save();
		if (enabled) prepareStartupShader();
	}

	public void setRrProfileMask(int mask) {
		if (mask < 0 || mask > 127) {
			throw new IllegalArgumentException("Invalid RR profile mask");
		}

		frame.rrProfileMask = mask;
	}

	public boolean halfResRrGiEnabled() {
		return config.halfResRrGi;
	}

	public void setHalfResRrGi(boolean enabled) {
		config.halfResRrGi = enabled;
		if (renderer != null) renderer.resetHistory();
		config.save();
	}

	public void setRestirGi(boolean enabled) {
		restirGi = enabled;
		if (renderer != null) renderer.resetHistory();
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
	public DlssMode dlssMode() {
		return config.dlss == null ? DlssMode.DLAA : config.dlss;
	}

	public void setDlssMode(DlssMode mode) {
		config.dlss = mode;
		if (renderer != null) renderer.resetHistory();
		config.save();
	}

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
		if (state == State.ACTIVE && !switchingPack) loadPack();
	}

	public void startFrameBenchmark() {
		statistics.resetFrameClock();
		benchmark.start();
	}

	public com.google.gson.JsonObject finishFrameBenchmark() {
		return benchmark.finish();
	}

	public com.google.gson.JsonObject stats() {
		com.google.gson.JsonObject o = new com.google.gson.JsonObject();
		o.addProperty("state", state.name().toLowerCase(java.util.Locale.ROOT));
		o.addProperty("enabled", config.enabled);
		o.addProperty("active", isActive());
		o.addProperty("reflex_requested", reflexMode().name());
		o.addProperty("reflex_available", Reflex.available());
		o.addProperty("reflex_active", Reflex.activeMode().name());
		o.addProperty("hdr_requested", config.hdr);
		o.addProperty("hdr_available", HdrDisplay.available());
		o.addProperty("hdr_active", HdrDisplay.active());
		o.addProperty("diffuse_gi", config.diffuseGi);
		o.addProperty("specular_gi", config.specularGi);
		o.addProperty("gi_denoise", giDenoiseEnabled());
		o.addProperty("dlss", dlssMode().name());
		o.addProperty("render_width", renderer == null ? 0 : renderer.renderWidth());
		o.addProperty("render_height", renderer == null ? 0 : renderer.renderHeight());
		o.addProperty("denoiser", denoiser().name().toLowerCase(java.util.Locale.ROOT));
		o.addProperty("ray_reconstruction", renderer != null && renderer.rayReconstructionActive());
		o.addProperty("ray_reconstruction_requested", rayReconstructionEnabled());
		o.addProperty("diffuse_rays", diffuseRays());
		o.addProperty("restir_di", renderer != null && renderer.restirDiActive());
		o.addProperty("restir_gi", renderer != null && renderer.restirGiActive());
		o.addProperty("diffuse_bounces", diffuseBounces());
		o.addProperty("sky_light_percent", Double.parseDouble(config.effectiveOption(pack, "PT_SKY_LIGHT_PERCENT", "200")));
		o.addProperty("tone_mapping", !config.effectiveOption(pack, "PT_TONE_MAPPING", "1").equals("0"));
		o.addProperty("weather_traced", frame.weather);
		o.addProperty("underwater", frame.underwater);
		o.addProperty("entity_lights", EntityCapture.get().emitters.size() / 6);
		o.addProperty("world_gi_cache", config.worldGiCache);
		o.addProperty("half_res_rr_gi", config.halfResRrGi);
		o.addProperty("sample_gi_lights", config.sampleGiLights);
		o.addProperty("rr_profile_mask", frame.rrProfileMask);
		if (state != State.ACTIVE) {
			o.addProperty("reason", unsupportedReason);
			return o;
		}
		o.addProperty("pack", pack == null ? null : pack.name);
		if (frame.dimension == 2) {
			ClientLevel level = Minecraft.getInstance().level;
			if (level != null) o.addProperty("end_clock_ticks", level.getDefaultClockTime());

			o.addProperty("end_sky_texture", frame.endSkyTexture);
			o.addProperty("end_flash_pitch", frame.endFlash.x);
			o.addProperty("end_flash_yaw", frame.endFlash.y);
			o.addProperty("end_flash_intensity", frame.endFlash.z);
		}
		o.addProperty("pack_error", packError);
		o.addProperty("sections", accel.sectionCount());
		o.addProperty("sections_pending", accel.pendingCount());
		o.addProperty("sections_dirty", world.dirtyCount());
		o.addProperty("sections_meshing", world.inFlight());
		o.addProperty("tlas_instances", accel.instanceCount());
		o.addProperty("block_lights", lights.lightCount());
		entities.addCounts(o);
		o.addProperty("entity_textures", EntityCapture.get().textureCount());
		o.add("timing", statistics.timing(timers, renderer, world, prof));
		o.add("memory", FrameStatistics.memory(ctx, vulkanDevice.vma(), accel, renderer, entities));
		return o;
	}

	private void watchSources() {
		if (state != State.ACTIVE || !net.fabricmc.loader.api.FabricLoader.getInstance().isDevelopmentEnvironment()) return;
		long now = System.nanoTime();
		if (now - lastSourceCheck < 1_000_000_000L) return;
		lastSourceCheck = now;
		try {
			ShaderPack p = readShaderPack(selectedShaderPack());
			int h = PackCompiler.sourceHash(p);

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
