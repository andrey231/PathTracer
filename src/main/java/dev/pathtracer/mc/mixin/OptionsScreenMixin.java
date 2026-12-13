package dev.pathtracer.mc.mixin;

import dev.pathtracer.mc.gui.ShaderPacksScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(OptionsScreen.class)
public class OptionsScreenMixin {
	@ModifyArg(method = "init", at = @At(value = "INVOKE", target =
			"Lnet/minecraft/client/gui/layouts/HeaderAndFooterLayout;addToContents(Lnet/minecraft/client/gui/layouts/LayoutElement;)Lnet/minecraft/client/gui/layouts/LayoutElement;"))
	private LayoutElement pathtracer$addShaderPacks(LayoutElement contents) {
		GridLayout grid = (GridLayout) contents;
		OptionsScreen parent = (OptionsScreen) (Object) this;
		grid.addChild(Button.builder(Component.translatable("pathtracer.shaderpacks"),
				button -> Minecraft.getInstance().gui.setScreen(new ShaderPacksScreen(parent))).build(), 5, 0, 1, 2);
		return grid;
	}
}
