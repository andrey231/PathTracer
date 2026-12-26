package dev.pathtracer.mc.mixin;

import dev.pathtracer.mc.Reflex;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftReflexMixin {
	@Inject(method = "run", at = @At(value = "INVOKE",
			target = "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents(Lcom/mojang/blaze3d/platform/SDLEventHandler;)V"))
	private void pathtracer$beforeInput(CallbackInfo ci) {
		Reflex.beforeInput();
	}

	@Inject(method = "renderFrame", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/GameRenderer;render()V"))
	private void pathtracer$beforeRender(boolean advanceGameTime, CallbackInfo ci) {
		Reflex.beforeRender();
	}
}
