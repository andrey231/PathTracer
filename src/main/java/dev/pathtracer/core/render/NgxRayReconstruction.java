package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.Img;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.lwjgl.vulkan.VK13.*;

public final class NgxRayReconstruction implements AutoCloseable {
	private static final int SUCCESS = 1;
	private static final int[] FORMATS = {
			VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R16G16B16A16_SFLOAT,
			VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R16G16B16A16_SFLOAT,
			VK_FORMAT_R32_SFLOAT, VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R32_SFLOAT,
			VK_FORMAT_R16G16B16A16_SFLOAT
	};

	private static final long RES_VIEW = 0, RES_IMAGE = 8, RES_ASPECT = 16, RES_MIP_LEVEL = 20,
			RES_LEVEL_COUNT = 24, RES_LAYER = 28, RES_LAYER_COUNT = 32, RES_FORMAT = 36,
			RES_WIDTH = 40, RES_HEIGHT = 44, RES_TYPE = 48, RES_READ_WRITE = 52;
	private static final int RESOURCE_SIZE = 56;

	private static final long COMMON_PATH_TABLE = 0, COMMON_PATH_COUNT = 8, COMMON_INTERNAL = 16,
			COMMON_LOG_CALLBACK = 24, COMMON_LOG_LEVEL = 32, COMMON_DISABLE_OTHER_SINKS = 36;
	private static final int COMMON_SIZE = 40;

	private static final String[] UNUSED_RESOURCES = {
			"TransparencyMask", "ExposureTexture", "DLSS.Input.Bias.Current.Color.Mask", "GBuffer.Albedo",
			"GBuffer.Metallic", "GBuffer.Specular", "GBuffer.Subsurface", "GBuffer.ShadingModelId",
			"GBuffer.MaterialId", "GBuffer.Attrib.8", "GBuffer.Attrib.9", "GBuffer.SpecularMvec",
			"GBuffer.Attrib.11", "GBuffer.Attrib.12", "GBuffer.Attrib.13", "GBuffer.Attrib.14", "GBuffer.Attrib.15",
			"GBuffer.Emissive", "MotionVectors3D", "IsParticleMask", "AnimatedTextureMask", "DepthHighRes",
			"Position.ViewSpace", "RayTracingHitDistance",
			"DLSSD.Alpha", "DLSSD.OutputAlpha", "DLSSD.ReflectedAlbedo", "DLSSD.ColorBeforeParticles",
			"DLSSD.ColorAfterParticles", "DLSSD.ColorBeforeTransparency", "DLSSD.ColorAfterTransparency",
			"DLSSD.ColorBeforeFog", "DLSSD.ColorAfterFog", "DLSSD.ScreenSpaceSubsurfaceScatteringGuide",
			"DLSSD.ColorBeforeScreenSpaceSubsurfaceScattering", "DLSSD.ColorAfterScreenSpaceSubsurfaceScattering",
			"DLSSD.ScreenSpaceRefractionGuide", "DLSSD.ColorBeforeScreenSpaceRefraction",
			"DLSSD.ColorAfterScreenSpaceRefraction", "DLSSD.DepthOfFieldGuide", "DLSSD.ColorBeforeDepthOfField",
			"DLSSD.ColorAfterDepthOfField", "DLSSD.DiffuseHitDistance", "DLSSD.DiffuseRayDirection",
			"DLSSD.SpecularRayDirection", "DLSSD.DiffuseRayDirectionHitDistance",
			"DLSSD.SpecularRayDirectionHitDistance", "DLSSD.ResponsivityMask", "DLSS.TransparencyLayer",
			"DLSS.TransparencyLayerOpacity", "DLSS.TransparencyLayerMvecs", "DLSS.DisocclusionMask"
	};

	private static final String[] ZERO_DIMENSIONS = {
			"TonemapperType", "DLSS.Input.Color.Subrect.Base.X", "DLSS.Input.Color.Subrect.Base.Y",
			"DLSS.Input.Depth.Subrect.Base.X", "DLSS.Input.Depth.Subrect.Base.Y",
			"DLSS.Input.MV.Subrect.Base.X", "DLSS.Input.MV.Subrect.Base.Y",
			"DLSS.Input.Translucency.Subrect.Base.X", "DLSS.Input.Translucency.Subrect.Base.Y",
			"DLSS.Input.Bias.Current.Color.Subrect.Base.X", "DLSS.Input.Bias.Current.Color.Subrect.Base.Y",
			"DLSS.Output.Subrect.Base.X", "DLSS.Output.Subrect.Base.Y",
			"DLSS.Input.DiffuseAlbedo.Subrect.Base.X", "DLSS.Input.DiffuseAlbedo.Subrect.Base.Y",
			"DLSS.Input.SpecularAlbedo.Subrect.Base.X", "DLSS.Input.SpecularAlbedo.Subrect.Base.Y",
			"DLSS.Input.Normals.Subrect.Base.X", "DLSS.Input.Normals.Subrect.Base.Y",
			"DLSS.Input.Roughness.Subrect.Base.X", "DLSS.Input.Roughness.Subrect.Base.Y",
			"DLSSD.Alpha.Subrect.Base.X", "DLSSD.Alpha.Subrect.Base.Y", "DLSSD.OutputAlpha.Subrect.Base.X",
			"DLSSD.OutputAlpha.Subrect.Base.Y", "DLSSD.ReflectedAlbedo.Subrect.Base.X",
			"DLSSD.ReflectedAlbedo.Subrect.Base.Y", "DLSSD.ColorBeforeParticles.Subrect.Base.X",
			"DLSSD.ColorBeforeParticles.Subrect.Base.Y", "DLSSD.ColorAfterParticles.Subrect.Base.X",
			"DLSSD.ColorAfterParticles.Subrect.Base.Y", "DLSSD.ColorBeforeTransparency.Subrect.Base.X",
			"DLSSD.ColorBeforeTransparency.Subrect.Base.Y", "DLSSD.ColorAfterTransparency.Subrect.Base.X",
			"DLSSD.ColorAfterTransparency.Subrect.Base.Y", "DLSSD.ColorBeforeFog.Subrect.Base.X",
			"DLSSD.ColorBeforeFog.Subrect.Base.Y", "DLSSD.ColorAfterFog.Subrect.Base.X",
			"DLSSD.ColorAfterFog.Subrect.Base.Y", "DLSSD.ScreenSpaceSubsurfaceScatteringGuide.Subrect.Base.X",
			"DLSSD.ScreenSpaceSubsurfaceScatteringGuide.Subrect.Base.Y",
			"DLSSD.ColorBeforeScreenSpaceSubsurfaceScattering.Subrect.Base.X",
			"DLSSD.ColorBeforeScreenSpaceSubsurfaceScattering.Subrect.Base.Y",
			"DLSSD.ColorAfterScreenSpaceSubsurfaceScattering.Subrect.Base.X",
			"DLSSD.ColorAfterScreenSpaceSubsurfaceScattering.Subrect.Base.Y",
			"DLSSD.ScreenSpaceRefractionGuide.Subrect.Base.X", "DLSSD.ScreenSpaceRefractionGuide.Subrect.Base.Y",
			"DLSSD.ColorBeforeScreenSpaceRefraction.Subrect.Base.X",
			"DLSSD.ColorBeforeScreenSpaceRefraction.Subrect.Base.Y",
			"DLSSD.ColorAfterScreenSpaceRefraction.Subrect.Base.X",
			"DLSSD.ColorAfterScreenSpaceRefraction.Subrect.Base.Y", "DLSSD.DepthOfFieldGuide.Subrect.Base.X",
			"DLSSD.DepthOfFieldGuide.Subrect.Base.Y", "DLSSD.ColorBeforeDepthOfField.Subrect.Base.X",
			"DLSSD.ColorBeforeDepthOfField.Subrect.Base.Y", "DLSSD.ColorAfterDepthOfField.Subrect.Base.X",
			"DLSSD.ColorAfterDepthOfField.Subrect.Base.Y", "DLSSD.DiffuseHitDistance.Subrect.Base.X",
			"DLSSD.DiffuseHitDistance.Subrect.Base.Y", "DLSSD.SpecularHitDistance.Subrect.Base.X",
			"DLSSD.SpecularHitDistance.Subrect.Base.Y", "DLSSD.DiffuseRayDirection.Subrect.Base.X",
			"DLSSD.DiffuseRayDirection.Subrect.Base.Y", "DLSSD.SpecularRayDirection.Subrect.Base.X",
			"DLSSD.SpecularRayDirection.Subrect.Base.Y", "DLSSD.DiffuseRayDirectionHitDistance.Subrect.Base.X",
			"DLSSD.DiffuseRayDirectionHitDistance.Subrect.Base.Y",
			"DLSSD.SpecularRayDirectionHitDistance.Subrect.Base.X",
			"DLSSD.SpecularRayDirectionHitDistance.Subrect.Base.Y", "DLSS.TransparencyLayer.Subrect.Base.X",
			"DLSS.TransparencyLayer.Subrect.Base.Y", "DLSS.TransparencyLayerOpacity.Subrect.Base.X",
			"DLSS.TransparencyLayerOpacity.Subrect.Base.Y", "DLSS.TransparencyLayerMvecs.Subrect.Base.X",
			"DLSS.TransparencyLayerMvecs.Subrect.Base.Y", "DLSS.DisocclusionMask.Subrect.Base.X",
			"DLSS.DisocclusionMask.Subrect.Base.Y", "DLSSD.ResponsivityMask.Subrect.Base.X",
			"DLSSD.ResponsivityMask.Subrect.Base.Y"
	};

	private final VkCtx ctx;
	private final Arena library = Arena.ofShared();
	private final Map<String, MemorySegment> names = new HashMap<>();
	private final MemorySegment worldToView = library.allocate(64, 16);
	private final MemorySegment viewToClip = library.allocate(64, 16);
	private final MemorySegment resources = library.allocate(Ngx.RESOURCE_VK, FORMATS.length);
	final Img[] textures = new Img[FORMATS.length];
	private Ngx ngx;
	private MemorySegment parameters, feature;
	private boolean initialized;
	private int width, height, outputWidth, outputHeight;
	private DlssMode mode;

	public static boolean requested() {
		try {
			return Ngx.corePath().isPresent();
		} catch (Throwable failure) {
			return false;
		}
	}

	public static String driverSource() {
		try {
			return Ngx.corePath().map(Path::toString).orElse("unavailable");
		} catch (Throwable failure) {
			return "unavailable";
		}
	}

	public static boolean supportedOn(org.lwjgl.vulkan.VkDevice device) {
		var caps = device.getCapabilities();
		return caps.VK_NVX_binary_import && caps.VK_NVX_image_view_handle
				&& caps.VK_KHR_buffer_device_address && caps.VK_KHR_push_descriptor && requested();
	}

	NgxRayReconstruction(VkCtx ctx) throws Throwable {
		this.ctx = ctx;
		try {
			if (!supportedOn(ctx.device)) throw new IllegalStateException("NGX is unavailable on the Vulkan device");
			Path core = Ngx.corePath().orElseThrow(() -> new IllegalStateException("NVIDIA NGXCore not found"));
			ngx = Ngx.open(library, core);
			List<Path> models = Ngx.modelPaths(core);
			try (Arena args = Arena.ofConfined()) {
				MemorySegment pathTable = MemorySegment.NULL;
				if (!models.isEmpty()) {
					pathTable = args.allocate(ADDRESS, models.size());
					for (int i = 0; i < models.size(); i++)
						pathTable.setAtIndex(ADDRESS, i, args.allocateFrom(models.get(i).toString(), StandardCharsets.UTF_16LE));
				}
				MemorySegment common = args.allocate(COMMON_SIZE);
				common.set(ADDRESS, COMMON_PATH_TABLE, pathTable);
				common.set(JAVA_INT, COMMON_PATH_COUNT, models.size());
				common.set(ADDRESS, COMMON_INTERNAL, MemorySegment.NULL);
				common.set(ADDRESS, COMMON_LOG_CALLBACK, MemorySegment.NULL);
				common.set(JAVA_INT, COMMON_LOG_LEVEL, 0);
				common.set(ValueLayout.JAVA_BOOLEAN, COMMON_DISABLE_OTHER_SINKS, false);
				Path data = Path.of("config", "pathtracer-ngx").toAbsolutePath();
				Files.createDirectories(data);
				var provider = org.lwjgl.vulkan.VK.getFunctionProvider();
				check(ngx.init(args.allocateFrom(Ngx.PROJECT_ID, StandardCharsets.UTF_8),
						args.allocateFrom(Ngx.PROJECT_VERSION, StandardCharsets.UTF_8),
						args.allocateFrom(data.toString(), StandardCharsets.UTF_16LE),
						ctx.physicalDevice.getInstance().address(), ctx.physicalDevice.address(), ctx.device.address(),
						provider.getFunctionAddress("vkGetInstanceProcAddr"), provider.getFunctionAddress("vkGetDeviceProcAddr"), common), "init");
				initialized = true;
				MemorySegment out = args.allocate(ADDRESS);
				check(ngx.allocateParameters(out), "allocate parameters");
				parameters = ngx.parameters();
				check(ngx.capabilityParameters(out), "capability parameters");
				MemorySegment capabilitiesObject = out.get(ADDRESS, 0);
				ngx.bindParameters(capabilitiesObject);
				MemorySegment available = args.allocate(JAVA_INT);
				if (ngx.getI(capabilitiesObject, name("SuperSamplingDenoising.Available"), available) == SUCCESS
						&& available.get(JAVA_INT, 0) == 0) {
					MemorySegment reason = args.allocate(JAVA_INT);
					if (ngx.getI(capabilitiesObject, name("SuperSamplingDenoising.FeatureInitResult"), reason) == SUCCESS)
						throw new IllegalStateException("NGX Ray Reconstruction unavailable: 0x"
								+ Integer.toHexString(reason.get(JAVA_INT, 0)));
					throw new IllegalStateException("NGX Ray Reconstruction unavailable");
				}
				ngx.bindParameters(parameters);
			}
		} catch (Throwable failure) {
			try {
				close();
			} catch (Throwable cleanup) {
				failure.addSuppressed(cleanup);
			}
			throw failure;
		}
	}

	boolean prepare(VkCommandBuffer cb, int w, int h, int outW, int outH, DlssMode mode) throws Throwable {
		if (width == w && height == h && outputWidth == outW && outputHeight == outH && this.mode == mode) return false;
		if (width != 0) {
			Vk.check(vkDeviceWaitIdle(ctx.device), "wait for old NGX frame size");
			if (feature != null) {
				check(ngx.releaseFeature(feature), "release feature");
				feature = null;
			}
		}
		releaseImages();
		create(w, h, outW, outH, mode, cb.address());
		for (int i = 0; i < textures.length; i++) {
			boolean output = i == FORMATS.length - 1;
			Img image = textures[i] = new Img(ctx, output ? outW : w, output ? outH : h, FORMATS[i],
					VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
			image.toGeneral(cb);
			MemorySegment resource = resources.asSlice((long) i * RESOURCE_SIZE);
			resource.set(ADDRESS, RES_VIEW, MemorySegment.ofAddress(image.view));
			resource.set(ADDRESS, RES_IMAGE, MemorySegment.ofAddress(image.image));
			resource.set(JAVA_INT, RES_ASPECT, VK_IMAGE_ASPECT_COLOR_BIT);
			resource.set(JAVA_INT, RES_MIP_LEVEL, 0);
			resource.set(JAVA_INT, RES_LEVEL_COUNT, 1);
			resource.set(JAVA_INT, RES_LAYER, 0);
			resource.set(JAVA_INT, RES_LAYER_COUNT, 1);
			resource.set(JAVA_INT, RES_FORMAT, FORMATS[i]);
			resource.set(JAVA_INT, RES_WIDTH, image.width);
			resource.set(JAVA_INT, RES_HEIGHT, image.height);
			resource.set(JAVA_INT, RES_TYPE, 0);
			resource.set(ValueLayout.JAVA_BOOLEAN, RES_READ_WRITE, output);
		}
		width = w;
		height = h;
		outputWidth = outW;
		outputHeight = outH;
		this.mode = mode;
		return true;
	}

	private void create(int w, int h, int outW, int outH, DlssMode mode, long commandBuffer) throws Throwable {
		ngx.setUi(parameters, name("CreationNodeMask"), 1);
		ngx.setUi(parameters, name("VisibilityNodeMask"), 1);
		ngx.setUi(parameters, name("Width"), w);
		ngx.setUi(parameters, name("Height"), h);
		ngx.setUi(parameters, name("OutWidth"), outW);
		ngx.setUi(parameters, name("OutHeight"), outH);
		ngx.setI(parameters, name("PerfQualityValue"), mode.quality);
		ngx.setI(parameters, name("DLSS.Feature.Create.Flags"), Ngx.FLAGS_HDR_MV_LOWRES_AUTO_EXPOSURE);
		ngx.setI(parameters, name("DLSS.Enable.Output.Subrects"), 0);
		ngx.setI(parameters, name("DLSS.Denoise.Mode"), Ngx.DENOISE_DL_UNIFIED);
		ngx.setUi(parameters, name("DLSS.Roughness.Mode"), Ngx.ROUGHNESS_PACKED);
		ngx.setUi(parameters, name("DLSS.Use.HW.Depth"), Ngx.DEPTH_LINEAR);
		check(ngx.createFeature(ctx.device.address(), commandBuffer, parameters), "create");
		feature = ngx.createdFeature();
	}

	void record(VkCommandBuffer cb, FrameParams frame, boolean reset, float deltaMs,
			float sampleOffsetX, float sampleOffsetY) throws Throwable {
		frame.worldToView.getToAddress(worldToView.address());
		frame.viewToClip.getToAddress(viewToClip.address());
		ngx.setVoid(parameters, name("WorldToViewMatrix"), worldToView);
		ngx.setVoid(parameters, name("ViewToClipMatrix"), viewToClip);
		ngx.setVoid(parameters, name("Color"), resourcePointer(0));
		ngx.setVoid(parameters, name("DLSS.Input.DiffuseAlbedo"), resourcePointer(1));
		ngx.setVoid(parameters, name("DLSS.Input.SpecularAlbedo"), resourcePointer(2));
		ngx.setVoid(parameters, name("GBuffer.Normals"), resourcePointer(3));
		ngx.setVoid(parameters, name("GBuffer.Roughness"), resourcePointer(3));
		ngx.setVoid(parameters, name("Depth"), resourcePointer(4));
		ngx.setVoid(parameters, name("MotionVectors"), resourcePointer(5));
		ngx.setVoid(parameters, name("DLSSD.SpecularHitDistance"), resourcePointer(6));
		ngx.setVoid(parameters, name("Output"), resourcePointer(7));
		for (String unused : UNUSED_RESOURCES) ngx.setVoid(parameters, name(unused), MemorySegment.NULL);
		for (String zero : ZERO_DIMENSIONS) ngx.setUi(parameters, name(zero), 0);
		ngx.setF(parameters, name("Jitter.Offset.X"), -sampleOffsetX);
		ngx.setF(parameters, name("Jitter.Offset.Y"), -sampleOffsetY);
		ngx.setI(parameters, name("Reset"), reset ? 1 : 0);
		ngx.setF(parameters, name("MV.Scale.X"), 1.0f);
		ngx.setF(parameters, name("MV.Scale.Y"), 1.0f);
		ngx.setF(parameters, name("FrameTimeDeltaInMsec"), deltaMs);
		ngx.setUi(parameters, name("DLSS.Render.Subrect.Dimensions.Width"), width);
		ngx.setUi(parameters, name("DLSS.Render.Subrect.Dimensions.Height"), height);
		ngx.setF(parameters, name("DLSS.Pre.Exposure"), 1.0f);
		ngx.setF(parameters, name("DLSS.Exposure.Scale"), 1.0f);
		ngx.setI(parameters, name("DLSS.Indicator.Invert.X.Axis"), 0);
		ngx.setI(parameters, name("DLSS.Indicator.Invert.Y.Axis"), 0);
		check(ngx.evaluate(cb.address(), feature, parameters), "evaluate");
	}

	private MemorySegment resourcePointer(int index) {
		return resources.asSlice((long) index * RESOURCE_SIZE, RESOURCE_SIZE);
	}

	private MemorySegment name(String name) {
		return names.computeIfAbsent(name, key -> library.allocateFrom(key, StandardCharsets.UTF_8));
	}

	private void releaseImages() {
		for (int i = 0; i < textures.length; i++) {
			if (textures[i] != null) textures[i].close();
			textures[i] = null;
		}
	}

	@Override
	public void close() {
		try {
			if (feature != null && !feature.equals(MemorySegment.NULL)) ngx.releaseFeature(feature);
			if (parameters != null && !parameters.equals(MemorySegment.NULL)) ngx.destroyParameters();
			if (initialized) ngx.shutdown(ctx.device.address());
		} catch (Throwable failure) {
			throw new IllegalStateException("NGX shutdown failed", failure);
		} finally {
			releaseImages();
			library.close();
		}
	}

	private static void check(int result, String action) {
		if (result != SUCCESS) throw new IllegalStateException("NGX " + action + " failed: 0x" + Integer.toHexString(result));
	}
}
