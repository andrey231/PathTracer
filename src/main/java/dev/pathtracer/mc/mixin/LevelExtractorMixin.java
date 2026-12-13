package dev.pathtracer.mc.mixin;

import dev.pathtracer.mc.PathTracer;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelExtractor.class)
public class LevelExtractorMixin {
	@Inject(method = "setSectionDirty(IIIZ)V", at = @At("HEAD"))
	private void pathtracer$sectionDirty(int x, int y, int z, boolean playerChanged, CallbackInfo ci) {
		PathTracer.get().world().markDirty(x, y, z, playerChanged);
	}
}
