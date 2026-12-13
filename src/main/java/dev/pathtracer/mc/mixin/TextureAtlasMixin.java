package dev.pathtracer.mc.mixin;

import dev.pathtracer.mc.PathTracer;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TextureAtlas.class)
public class TextureAtlasMixin {
	@Inject(method = "upload", at = @At("TAIL"))
	private void pathtracer$afterUpload(SpriteLoader.Preparations preparations, CallbackInfo ci) {
		PathTracer.get().onAtlasUploaded((TextureAtlas) (Object) this, preparations);
	}
}
