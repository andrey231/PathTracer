package dev.pathtracer.mc;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.debug.ChunkBorderRenderer;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.SimpleGizmoCollector;

import java.util.Optional;
import java.util.OptionalDouble;

public final class ChunkBorderPass {
	public interface Access {
		void pathtracer$drawChunkBorders();
	}

	private final SimpleGizmoCollector collector = new SimpleGizmoCollector();
	private final SubmitNodeStorage submits = new SubmitNodeStorage();

	public void draw(FeatureRenderDispatcher dispatcher, CameraRenderState camera) {
		Minecraft client = Minecraft.getInstance();
		if (client.level == null || client.getCameraEntity() == null || !camera.initialized
				|| !client.debugEntries.isCurrentlyEnabled(DebugScreenEntries.CHUNK_BORDERS)) return;
		var primitives = new DrawableGizmoPrimitives();
		try (var scope = Gizmos.withCollector(collector)) {
			new ChunkBorderRenderer(client).emitGizmos(camera.pos.x, camera.pos.y, camera.pos.z, null, camera.cullFrustum, 0);
		}
		for (var instance : collector.drainGizmos()) instance.gizmo().emit(primitives, 1);
		primitives.submit(submits, camera, true);
		var matrices = RenderSystem.getModelViewStack();
		matrices.pushMatrix();
		try {
			matrices.mul(camera.viewRotationMatrix);
			var target = client.gameRenderer.mainRenderTarget();
			try (var prepared = dispatcher.prepareFrame(submits);
				 var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Path Tracer chunk borders",
						 target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
				RenderSystem.bindDefaultUniforms(pass);
				prepared.executeAlwaysOnTop(pass);
			}
		} finally {
			matrices.popMatrix();
		}
	}
}
