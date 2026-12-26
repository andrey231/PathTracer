package dev.pathtracer.mc.mixin;

import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.pathtracer.mc.PathTracer;
import dev.pathtracer.mc.ChunkBorderPass;
import dev.pathtracer.mc.entity.EntityCapture;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public class LevelRendererMixin implements ChunkBorderPass.Access {
	@Shadow @Final private FeatureRenderDispatcher featureRenderDispatcher;
	@Unique private final ChunkBorderPass pathtracer$chunkBorders = new ChunkBorderPass();
	@Shadow @Final private EntityRenderDispatcher entityRenderDispatcher;
	@Shadow @Final private LevelRenderState levelRenderState;

	@Override
	public void pathtracer$drawChunkBorders() {
		pathtracer$chunkBorders.draw(featureRenderDispatcher, levelRenderState.cameraRenderState);
	}

	@Inject(method = "render", at = @At("HEAD"))
	private void pathtracer$beginCapture(GraphicsResourceAllocator resourceAllocator, boolean renderOutline, CameraRenderState cameraState,
										 GpuBufferSlice terrainFog, Vector4f fogColor, boolean shouldRenderSky, boolean consistentDepthRequired,
										 CallbackInfo ci) {
		if (PathTracer.get().isActive()) EntityCapture.get().begin(cameraState.pos.x, cameraState.pos.y, cameraState.pos.z);
	}

	@Inject(method = "render", at = @At("TAIL"))
	private void pathtracer$endCapture(CallbackInfo ci) {
		EntityCapture capture = EntityCapture.get();
		capture.captureFirstPersonPlayer(entityRenderDispatcher, levelRenderState);
		capture.end();
	}
}
