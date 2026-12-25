package dev.pathtracer.mc.gui;

import com.mojang.blaze3d.Blaze3D;
import com.mojang.blaze3d.platform.NativeImage;
import dev.pathtracer.mc.PathTracer;
import dev.pathtracer.mc.PathTracerClient;
import dev.pathtracer.mc.pack.ShaderPack;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ReloadInstance;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

public final class ShaderPacksScreen extends Screen {
	private static final Identifier BUILTIN_ICON = Identifier.fromNamespaceAndPath("pathtracer", "shaderpacks/default/pack.png");
	private static final Identifier OFF_ICON = Identifier.fromNamespaceAndPath("pathtracer", "textures/gui/shaders_off.png");
	private static final Identifier DEFAULT_ICON = Identifier.withDefaultNamespace("textures/misc/unknown_pack.png");

	private final Screen parent;
	private final List<Identifier> loadedIcons = new ArrayList<>();
	private PackList packs;
	private Button settingsButton;
	private Component error;
	private String selection;
	private boolean initialized;

	public ShaderPacksScreen(Screen parent) {
		super(Component.translatable("pathtracer.shaderpacks"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		releaseIcons();
		settingsButton = null;
		if (!initialized) {
			PathTracer tracer = PathTracer.get();
			selection = tracer.shadersEnabled() ? tracer.selectedShaderPack() : null;
			initialized = true;
		}
		Component previousError = error;
		packs = addRenderableWidget(new PackList());
		packs.add(new PackRow(null, Component.translatable("pathtracer.shaderpacks.off"),
				Component.translatable("pathtracer.shaderpacks.off.description"), new Icon(OFF_ICON, 32, 32)));
		packs.add(new PackRow("builtin", Component.translatable("pathtracer.shaderpacks.builtin"),
				Component.translatable("pathtracer.shaderpacks.builtin.description"), new Icon(BUILTIN_ICON, 32, 32)));
		loadExternalPacks();
		packs.centerSelection();
		error = previousError;
		int buttonWidth = Math.min(140, (width - 32) / 3);
		addRenderableWidget(Button.builder(Component.translatable("pack.openFolder"), button -> openFolder())
				.bounds(width / 2 - buttonWidth * 3 / 2 - 6, height - 27, buttonWidth, 20).build());
		settingsButton = addRenderableWidget(Button.builder(Component.translatable("pathtracer.shaderpacks.settings"), button -> openSettings())
				.bounds(width / 2 - buttonWidth / 2, height - 27, buttonWidth, 20).build());
		updateSettingsButton();
		addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> apply())
				.bounds(width / 2 + buttonWidth / 2 + 6, height - 27, buttonWidth, 20).build());
	}

	private void loadExternalPacks() {
		Path directory = PathTracer.shaderPackDirectory();
		if (!Files.isDirectory(directory)) return;
		try (var children = Files.list(directory)) {
			for (Path path : children.sorted().toList()) {
				String name = path.getFileName().toString();
				if (name.equals("builtin") || (!Files.isDirectory(path) && !name.toLowerCase(Locale.ROOT).endsWith(".zip"))) continue;
				try {
					ShaderPack pack = ShaderPack.fromPath(path);
					if (selection != null && selection.concat(".zip").equals(pack.id) && !Files.exists(directory.resolve(selection))) {
						selection = pack.id;
					}
					packs.add(new PackRow(pack.id, Component.literal(pack.name),
							Component.literal(pack.description.isBlank() ? pack.id : pack.description), loadIcon(path)));
				} catch (IOException | RuntimeException e) {
					PathTracerClient.LOGGER.debug("Skipping shader pack {}", path, e);
				}
			}
		} catch (IOException e) {
			error = Component.translatable("pathtracer.shaderpacks.folder_error");
		}
	}

	private Icon loadIcon(Path path) {
		try {
			byte[] png = ShaderPack.readIcon(path);
			if (png != null && png.length >= 24) {
				ByteBuffer header = ByteBuffer.wrap(png);
				int w = header.getInt(16), h = header.getInt(20);
				if (header.getLong(0) == 0x89504E470D0A1A0AL && w > 0 && w <= 512 && h > 0 && h <= 512) {
					NativeImage pixels = NativeImage.read(new ByteArrayInputStream(png));
					Identifier id = Identifier.fromNamespaceAndPath("pathtracer", "shaderpack_icon/" + loadedIcons.size());
					minecraft.getTextureManager().register(id, new DynamicTexture(id::toString, pixels));
					loadedIcons.add(id);
					return new Icon(id, w, h);
				}
			}
		} catch (IOException | RuntimeException e) {
			PathTracerClient.LOGGER.debug("Unable to load shader pack icon {}", path, e);
		}
		return new Icon(DEFAULT_ICON, 32, 32);
	}

	private void openFolder() {
		try {
			Blaze3D.openPath(Files.createDirectories(PathTracer.shaderPackDirectory()));
		} catch (IOException e) {
			error = Component.translatable("pathtracer.shaderpacks.folder_error");
		}
	}

	private void updateSettingsButton() {
		if (settingsButton != null) settingsButton.active = packs.getSelected() != null && packs.getSelected().id != null;
	}

	private void openSettings() {
		PackRow row = packs.getSelected();
		if (row == null || row.id == null) return;
		try {
			ShaderPack selected = PathTracer.readShaderPack(row.id);
			minecraft.gui.setScreen(new ShaderPackOptionsScreen(this, minecraft.options, selected,
					PathTracer.get().shaderPackOptions(selected.id)));
		} catch (IOException | RuntimeException e) {
			error = Component.translatable("pathtracer.shaderpacks.compile_error", e.getMessage());
		}
	}

	private record PackReload(CompletableFuture<Void> done) implements ReloadInstance {
		@Override
		public float getActualProgress() {
			return done.isDone() ? 1.0f : PathTracer.get().packSwitchProgress();
		}
	}

	private void apply() {
		if (minecraft.gui.overlay() != null) return;

		PackRow row = packs.getSelected();
		if (row == null) {
			onClose();
			return;
		}

		error = null;
		var reload = new PackReload(PathTracer.get().selectShaderPack(row.id));
		if (reload.isDone() && !reload.done().isCompletedExceptionally()) {
			onClose();
			return;
		}

		minecraft.gui.setOverlay(new LoadingOverlay(minecraft, reload, failure -> {
			if (failure.isEmpty()) {
				onClose();
				return;
			}

			Throwable cause = failure.get();

			while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) {
				cause = cause.getCause();
			}

			String message = Objects.toString(cause.getMessage(), cause.toString());
			error = Component.translatable("pathtracer.shaderpacks.compile_error", message.lines().findFirst().orElse(""));
		}, true));
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(parent);
	}

	@Override
	public void removed() {
		releaseIcons();
	}

	private void releaseIcons() {
		for (Identifier id : loadedIcons) minecraft.getTextureManager().release(id);
		loadedIcons.clear();
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
		super.extractRenderState(graphics, mouseX, mouseY, delta);
		graphics.centeredText(font, title, width / 2, 15, 0xFFFFFFFF);
		if (error != null) {
			graphics.centeredText(font, font.plainSubstrByWidth(error.getString(), width - 16), width / 2, height - 41, 0xFFFF7777);
		}
	}

	private record Icon(Identifier texture, int width, int height) {}

	private final class PackList extends ObjectSelectionList<PackRow> {
		PackList() {
			super(ShaderPacksScreen.this.minecraft, ShaderPacksScreen.this.width, Math.max(0, ShaderPacksScreen.this.height - 77), 31, 40);
			centerListVertically = false;
		}

		void add(PackRow row) {
			addEntry(row);
			if (Objects.equals(selection, row.id)) setSelected(row);
		}

		void centerSelection() {
			if (getSelected() != null) centerScrollOn(getSelected());
		}

		@Override
		public int getRowWidth() {
			return Math.min(360, width - 44);
		}

		@Override
		public void setSelected(PackRow row) {
			super.setSelected(row);
			if (row != null) {
				selection = row.id;
				error = null;
			}
			updateSettingsButton();
		}
	}

	private final class PackRow extends ObjectSelectionList.Entry<PackRow> {
		final String id;
		final Component name;
		final Component description;
		final Icon icon;

		PackRow(String id, Component name, Component description, Icon icon) {
			this.id = id;
			this.name = name;
			this.description = description;
			this.icon = icon;
		}

		@Override
		public Component getNarration() {
			return name;
		}

		@Override
		public boolean keyPressed(KeyEvent event) {
			if (event.isSelection()) {
				packs.setSelected(this);
				apply();
				return true;
			}
			return super.keyPressed(event);
		}

		@Override
		public void extractContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float delta) {
			int x = getContentX(), y = getContentY();
			graphics.blit(RenderPipelines.GUI_TEXTURED, icon.texture, x, y, 0, 0, 32, 32,
					icon.width, icon.height, icon.width, icon.height);
			int available = getContentWidth() - 42;
			graphics.text(font, font.plainSubstrByWidth(name.getString(), available), x + 40, y + 5, 0xFFFFFFFF);
			graphics.text(font, font.plainSubstrByWidth(description.getString(), available), x + 40, y + 19, 0xFFAAAAAA);
		}
	}
}
