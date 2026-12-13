package dev.pathtracer.mc.mixin;

import dev.pathtracer.mc.PathTracer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Hud;
import net.minecraft.world.level.material.FogType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(Hud.class)
abstract class HudMixin {
	@ModifyArg(method = "extractVignette", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blit("
					+ "Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIFFIIIII)V"),
			index = 10)
	private int pathtracer$captureVignetteTint(int color) {
		var tracer = PathTracer.get();
		if (tracer.isActive()) {
			tracer.setVignetteTint(color & 0xFFFFFF);
			return 0xFF000000;
		}

		return color;
	}

	@ModifyArg(method = "extractVignette", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/util/Mth;clamp(FFF)F", ordinal = 0), index = 0)
	private float pathtracer$underwaterVignette(float brightness) {
		var camera = Minecraft.getInstance().gameRenderer.mainCamera();
		return PathTracer.get().isActive() && camera.getFluidInCamera() == FogType.WATER ? 0.0f : brightness;
	}
}
