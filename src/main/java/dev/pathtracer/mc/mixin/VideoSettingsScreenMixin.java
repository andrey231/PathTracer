package dev.pathtracer.mc.mixin;

import dev.pathtracer.core.render.DlssMode;
import dev.pathtracer.core.render.NgxRayReconstruction;
import dev.pathtracer.mc.Config.Denoiser;
import dev.pathtracer.mc.HdrDisplay;
import dev.pathtracer.mc.PathTracer;
import dev.pathtracer.mc.Reflex;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

@Mixin(VideoSettingsScreen.class)
public abstract class VideoSettingsScreenMixin extends OptionsSubScreen {
	protected VideoSettingsScreenMixin(Screen parent, Options options, Component title) {
		super(parent, options, title);
	}

	@Inject(method = "addOptions", at = @At(value = "INVOKE", ordinal = 1,
			target = "Lnet/minecraft/client/gui/components/OptionsList;addHeader(Lnet/minecraft/network/chat/Component;)V"))
	private void pathtracer$addGraphics(CallbackInfo ci) {
		PathTracer tracer = PathTracer.get();
		var toggle = CycleButton.onOffBuilder(tracer.hdrRequested()).create(Component.translatable("pathtracer.hdr"),
				(button, enabled) -> tracer.setHdrRequested(enabled));
		toggle.setTooltip(Tooltip.create(Component.translatable(HdrDisplay.available()
				? "pathtracer.hdr.tooltip" : "pathtracer.hdr.unavailable")));
		list.addHeader(Component.translatable("pathtracer.graphics"));
		boolean nvidiaAvailable = NgxRayReconstruction.requested();
		Denoiser mode = tracer.denoiser();
		if (!nvidiaAvailable && mode == Denoiser.NVIDIA) mode = Denoiser.BUILTIN;
		var denoiser = CycleButton.builder(value -> Component.translatable(
						"pathtracer.denoiser." + value.name().toLowerCase(java.util.Locale.ROOT)), mode)
				.withValues(nvidiaAvailable ? Denoiser.values() : new Denoiser[]{Denoiser.OFF, Denoiser.BUILTIN})
				.create(Component.translatable("pathtracer.denoiser"), (button, value) -> tracer.setDenoiser(value));
		list.addSmall(toggle, denoiser);

		var reflex = CycleButton.builder(value -> Component.translatable(
						"pathtracer.reflex." + value.name().toLowerCase(java.util.Locale.ROOT)), tracer.reflexMode())
				.withValues(Reflex.Mode.values())
				.create(Component.literal("NVIDIA Reflex"), (button, value) -> tracer.setReflexMode(value));
		reflex.active = Reflex.available();
		reflex.setTooltip(Tooltip.create(Component.translatable(Reflex.available()
				? "pathtracer.reflex.tooltip" : "pathtracer.reflex.unavailable")));
		list.addBig(reflex);

		list.addSmall(pathtracer$toggle("diffuse_gi", tracer.diffuseGiEnabled(), tracer::setDiffuseGi),
				pathtracer$toggle("reflections", tracer.specularGiEnabled(), tracer::setSpecularGi));
		var rays = CycleButton.builder(value -> Component.literal(value.toString()), tracer.diffuseRays())
				.withValues(1, 2, 4)
				.create(Component.translatable("pathtracer.diffuse_rays"), (button, value) -> tracer.setDiffuseRays(value));
		rays.setTooltip(Tooltip.create(Component.translatable("pathtracer.diffuse_rays.tooltip")));
		var bounces = CycleButton.builder(value -> Component.literal(value.toString()), tracer.diffuseBounces())
				.withValues(1, 2)
				.create(Component.translatable("pathtracer.diffuse_bounces"), (button, value) -> tracer.setDiffuseBounces(value));
		bounces.setTooltip(Tooltip.create(Component.translatable("pathtracer.diffuse_bounces.tooltip")));
		list.addSmall(rays, bounces);

		var halfRes = pathtracer$toggle("half_res_rr_gi", tracer.halfResRrGiEnabled(), tracer::setHalfResRrGi);
		halfRes.setTooltip(Tooltip.create(Component.translatable("pathtracer.half_res_rr_gi.tooltip")));
		if (nvidiaAvailable) {
			var dlss = CycleButton.builder(value -> Component.translatable(
							"pathtracer.dlss." + value.name().toLowerCase(java.util.Locale.ROOT)), tracer.dlssMode())
					.withValues(DlssMode.values())
					.create(Component.literal("DLSS"), (button, value) -> tracer.setDlssMode(value));
			dlss.setTooltip(Tooltip.create(Component.translatable("pathtracer.dlss.tooltip")));
			list.addSmall(halfRes, dlss);
		} else {
			list.addBig(halfRes);
		}
	}

	@Unique
	private static CycleButton<Boolean> pathtracer$toggle(String key, boolean value, Consumer<Boolean> setter) {
		return CycleButton.onOffBuilder(value).create(Component.translatable("pathtracer." + key),
				(button, enabled) -> setter.accept(enabled));
	}
}
