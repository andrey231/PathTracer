package dev.pathtracer.mc.gui;

import dev.pathtracer.mc.PathTracer;
import dev.pathtracer.mc.pack.ShaderPack;
import net.minecraft.client.Options;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class ShaderPackOptionsScreen extends OptionsSubScreen {
	private final ShaderPack pack;
	private final Map<String, String> draft = new LinkedHashMap<>();
	private Component status;
	private boolean failed;

	ShaderPackOptionsScreen(Screen parent, Options options, ShaderPack pack, Map<String, String> overrides) {
		super(parent, options, Component.translatable("pathtracer.shaderpacks.settings.title", pack.name));
		this.pack = pack;
		for (ShaderPack.Option option : pack.options.values()) {
			String value = option.normalize(overrides.get(option.id()));
			draft.put(option.id(), value == null ? option.fallback() : value);
		}
		layout.setFooterHeight(49);
	}

	@Override
	protected void addOptions() {
		if (pack.options.isEmpty()) {
			list.addHeader(Component.translatable("pathtracer.shaderpacks.settings.empty"));
			return;
		}
		Map<String, List<ShaderPack.Option>> groups = new LinkedHashMap<>();
		for (ShaderPack.Option option : pack.options.values()) {
			groups.computeIfAbsent(option.group(), group -> new ArrayList<>()).add(option);
		}
		for (var group : groups.entrySet()) {
			if (!group.getKey().isBlank()) {
				list.addHeader(text("group." + group.getKey(), group.getKey()));
			}
			List<AbstractWidget> row = new ArrayList<>(2);
			for (ShaderPack.Option option : group.getValue()) {
				Component label = text("option." + option.id(), option.label());
				AbstractWidget control = control(option, label);
				if (!option.description().isBlank()) {
					control.setTooltip(Tooltip.create(text("option." + option.id() + ".description", option.description())));
				}
				if (control instanceof EditBox) {
					flush(row);
					list.addSmall(new StringWidget(150, 20, label, font), control);
				} else {
					row.add(control);
					if (row.size() == 2) flush(row);
				}
			}
			flush(row);
		}
	}

	private void flush(List<AbstractWidget> row) {
		if (!row.isEmpty()) {
			list.addSmall(row.getFirst(), row.size() == 2 ? row.getLast() : null);
			row.clear();
		}
	}

	private Component text(String key, String fallback) {
		return pack.id.equals("builtin")
				? Component.translatableWithFallback("pathtracer.pack." + key, fallback) : Component.literal(fallback);
	}

	private AbstractWidget control(ShaderPack.Option option, Component label) {
		String initial = draft.get(option.id());
		if (option.type().equals("bool")) {
			return CycleButton.onOffBuilder(initial.equals("1")).create(label,
					(button, value) -> change(option.id(), value ? "1" : "0"));
		}
		if (!option.choices().isEmpty()) {
			return CycleButton.builder(Component::literal, initial).withValues(option.choices())
					.create(label, (button, value) -> change(option.id(), value));
		}
		if (option.slider()) return new OptionSlider(option, label, initial);
		EditBox field = new EditBox(font, 150, 20, label);
		field.setMaxLength(32);
		field.setValue(initial);
		field.setResponder(value -> change(option.id(), value));
		return field;
	}

	private void change(String id, String value) {
		draft.put(id, value);
		status = null;
	}

	@Override
	protected void addFooter() {
		LinearLayout buttons = layout.addToFooter(LinearLayout.horizontal().spacing(6));
		buttons.addChild(Button.builder(Component.translatable("pathtracer.shaderpacks.settings.reset"), button ->
				minecraft.gui.setScreen(new ShaderPackOptionsScreen(lastScreen, options, pack, Map.of())))
				.width(94).build()).active = !pack.options.isEmpty();
		buttons.addChild(Button.builder(Component.translatable("pathtracer.shaderpacks.settings.apply"), button -> apply(false))
				.width(94).build()).active = !pack.options.isEmpty();
		buttons.addChild(Button.builder(CommonComponents.GUI_DONE, button -> apply(true)).width(94).build());
	}

	private void apply(boolean close) {
		Map<String, String> overrides = new LinkedHashMap<>();
		for (ShaderPack.Option option : pack.options.values()) {
			String value = option.normalize(draft.get(option.id()));
			if (value == null) {
				failed = true;
				status = Component.translatable("pathtracer.shaderpacks.settings.invalid", text("option." + option.id(), option.label()));
				return;
			}
			if (!value.equals(option.fallback())) overrides.put(option.id(), value);
		}
		String error = PathTracer.get().saveShaderPackOptions(pack, overrides);
		failed = error != null;
		if (failed) {
			status = Component.translatable("pathtracer.shaderpacks.compile_error", error.lines().findFirst().orElse(""));
		} else if (close) {
			onClose();
		} else {
			status = Component.translatable("pathtracer.shaderpacks.settings.saved");
		}
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(lastScreen);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
		super.extractRenderState(graphics, mouseX, mouseY, delta);
		if (status != null) {
			graphics.centeredText(font, font.plainSubstrByWidth(status.getString(), width - 16), width / 2, height - 9,
					failed ? 0xFFFF7777 : 0xFFAAFFAA);
		}
	}

	private final class OptionSlider extends AbstractSliderButton {
		private final ShaderPack.Option option;
		private final Component label;

		OptionSlider(ShaderPack.Option option, Component label, String initial) {
			super(0, 0, 150, 20, Component.empty(),
					Math.clamp((Double.parseDouble(initial) - option.min()) / (option.max() - option.min()), 0.0, 1.0));
			this.option = option;
			this.label = label;
			updateMessage();
		}

		@Override
		protected void updateMessage() {
			setMessage(Component.translatable("options.generic_value", label, draft.get(option.id())));
		}

		@Override
		protected void applyValue() {
			double number = option.min() + value * (option.max() - option.min());
			if (option.type().equals("float") && value > 0 && value < 1) {
				number = Math.clamp(BigDecimal.valueOf(number).round(new MathContext(4)).doubleValue(), option.min(), option.max());
			}
			change(option.id(), option.numberToken(number));
		}
	}
}
