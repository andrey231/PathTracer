package dev.pathtracer.mc.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.MeshData;
import dev.pathtracer.core.render.VanillaStars;
import net.minecraft.client.renderer.SkyRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.nio.ByteBuffer;

@Mixin(SkyRenderer.class)
abstract class SkyRendererMixin {
	@WrapOperation(method = "buildStars", at = @At(value = "INVOKE",
			target = "Lcom/mojang/blaze3d/vertex/MeshData;vertexBuffer()Ljava/nio/ByteBuffer;"))
	private ByteBuffer pathtracer$captureStars(MeshData mesh, Operation<ByteBuffer> original) {
		ByteBuffer vertices = original.call(mesh);
		VanillaStars.capture(vertices);
		return vertices;
	}
}
