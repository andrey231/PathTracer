package dev.pathtracer.mc;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.pathtracer.core.render.FrameParams;
import dev.pathtracer.mc.pack.ShaderPack;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.material.FogType;

final class FrameCapture {
	private final FrameParams frame;
	private final long startNanos = System.nanoTime();

	FrameCapture(FrameParams frame) {
		this.frame = frame;
	}

	void fillClouds(LevelRenderState levelState, OptionsRenderState options, EnvironmentTexture clouds, int ax, int az) {
		var status = options.cloudStatus;
		boolean visible = status != CloudStatus.OFF && ((levelState.cloudColor >>> 24) & 0xFF) > 0
				&& levelState.skyRenderState.skybox == DimensionType.Skybox.OVERWORLD;
		frame.cloudMode = !visible ? 0 : status == CloudStatus.FANCY ? 2 : 1;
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

	boolean fillFrame(GameRenderer gameRenderer, CameraRenderState cam, SkyRenderState sky, ClientLevel level,
			TextureAtlas blockAtlas, ShaderPack pack, Config config) {
		var target = gameRenderer.mainRenderTarget();
		GpuTexture color = target.getColorTexture();
		if (!(color instanceof VulkanGpuTexture vkColor)) return false;

		frame.targetImage = vkColor.vkImage();
		frame.targetFormat = VulkanConst.toVk(color.getFormat());
		frame.diffuseGi = config.diffuseGi;
		frame.specularGi = config.specularGi;
		frame.worldGiCache = config.worldGiCache;
		frame.sampleGiLights = config.sampleGiLights;
		frame.width = target.width;
		frame.height = target.height;
		if (blockAtlas == null || !(blockAtlas.getTextureView() instanceof VulkanGpuTextureView atlasView)) return false;

		frame.albedoView = atlasView.vkImageView();

		frame.worldToView.set(cam.viewRotationMatrix);
		frame.viewToClip.set(cam.projectionMatrix);
		frame.invViewProj.set(frame.viewToClip).mul(frame.worldToView).invert();
		frame.camX = cam.pos.x;
		frame.camY = cam.pos.y;
		frame.camZ = cam.pos.z;

		boolean overworldSky = sky.skybox == DimensionType.Skybox.OVERWORLD;
		frame.celestial = overworldSky ? 1 : 0;
		frame.sunDir.set(0, 1, 0).rotateX(sky.sunAngle).rotateY((float) Math.toRadians(-90));
		frame.moonDir.set(0, 1, 0).rotateX(sky.moonAngle).rotateY((float) Math.toRadians(-90));
		frame.moonBrightness = overworldSky ? 0.15f + 0.85f * Math.abs(4 - sky.moonPhase.index()) / 4f : 0;

		if (sky.skyColor != null) {
			frame.skyColor.set(sky.skyColor);
		} else {
			frame.skyColor.set(0.02f);
		}

		if (sky.sunriseAndSunsetColor != null) {
			frame.sunsetColor.set(sky.sunriseAndSunsetColor);
		} else {
			frame.sunsetColor.zero();
		}

		frame.rainBrightness = overworldSky ? sky.rainBrightness : 1;
		frame.thunder = overworldSky ? level.getThunderLevel(1.0f) : 0;
		boolean nether = level.dimension() == Level.NETHER && pack != null && pack.options.containsKey("PT_NETHER_FOG");

		if (nether) {
			var fogColor = cam.fogData.color;
			frame.skyColor.set(fogColor.x, fogColor.y, fogColor.z);
		}

		boolean end = level.dimension() == Level.END && pack != null && pack.options.containsKey("PT_END_FOG");
		frame.volumetricFog = "1".equals(config.effectiveOption(pack, "PT_VOLUMETRIC_FOG", "0"))
				&& (overworldSky || (nether && "1".equals(config.effectiveOption(pack, "PT_NETHER_FOG", "0")))
				|| (end && "1".equals(config.effectiveOption(pack, "PT_END_FOG", "0"))));
		frame.starBrightness = end ? 0.25f : sky.starBrightness;
		frame.starAngle = end ? 0.0f : sky.starAngle;
		frame.underwater = cam.fogType == FogType.WATER;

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
}
