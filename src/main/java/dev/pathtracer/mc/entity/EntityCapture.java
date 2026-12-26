package dev.pathtracer.mc.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.feature.FlameFeatureRenderer;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.feature.GizmoFeatureRenderer;
import net.minecraft.client.renderer.feature.LeashFeatureRenderer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.feature.ShadowFeatureRenderer;
import net.minecraft.client.renderer.feature.ShapeOutlineFeatureRenderer;
import net.minecraft.client.renderer.feature.TextFeatureRenderer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Locale;

public final class EntityCapture {
	public static final int FLAG_EMISSIVE = 1 << 6;
	public static final int MAX_TEXTURES = 1024;
	private static final int FULLBRIGHT = 0xF000F0;
	private static final int FLAG_BUBBLE = 1 << 25;
	private static final int FLAG_SUSPENDED_PARTICLE = 1 << 30;
	private static final int FLAG_CRYSTAL_BEAM = 1;
	private static final int FLAG_HURT = 2;
	private static final int FLAG_SKIN_LAYER = 4;
	private static final int FLAG_PARTICLE = 1 << 7;
	private static final String[] BUBBLE_SPRITES = {
			"bubble", "bubble_white", "bubble_pop_0", "bubble_pop_1", "bubble_pop_2", "bubble_pop_3", "bubble_pop_4"
	};

	public static final class Quads {
		public Quads() {}

		public final FloatArrayList pos = new FloatArrayList();
		public final FloatArrayList uv = new FloatArrayList();
		public final IntArrayList info = new IntArrayList();

		public int count() {
			return info.size() / 2;
		}

		void clear() {
			pos.clear();
			uv.clear();
			info.clear();
		}
	}

	private record TypeInfo(boolean capture, Quads target, int texIndex, boolean emissiveType,
			boolean emissiveIfFullbright, boolean bannerPattern, boolean crystalBeam, int emitterColor, SkinLayer skin) {}

	private enum SkinLayer {
		NONE, BASE, DECAL, PROFESSION, BADGE;

		static SkinLayer of(String path) {
			if (path.contains("/villager/") || path.contains("/zombie_villager/")) {
				if (path.contains("/profession_level/")) return BADGE;
				if (path.contains("/profession/")) return PROFESSION;
				if (path.contains("/type/") || path.contains("/baby/")) return DECAL;
				return BASE;
			}

			if (path.contains("/horse/horse_markings_") || path.endsWith("/enderman/enderman_eyes.png")) return DECAL;
			if (path.contains("/horse/horse_") || path.endsWith("/enderman/enderman.png")) return BASE;
			return NONE;
		}
	}

	private record SkinFace(float x, float y, float z, float x2, float y2, float z2, float u, float v) {}

	private static final class SkinStack {
		final int index;
		final int[] textures = new int[4];

		SkinStack(int index) {
			this.index = index;
		}

		boolean add(Quads quads, SkinLayer layer, int texture, boolean hurt) {
			int slot = layer.ordinal() - 1;
			if (textures[slot] != 0) return false;

			textures[slot] = texture;
			if (index == quads.info.size()) return false;

			int base = 0;
			int overlays = 0;
			int count = 0;

			for (int id : textures) {
				if (id == 0) continue;

				if (base == 0) {
					base = id;
				} else {
					overlays |= (id - 1) << (10 * count++);
				}
			}

			int flags = quads.info.getInt(index + 1);
			flags = (flags & ~(0xFFF << 8)) | (base << 8) | FLAG_SKIN_LAYER;
			if (hurt) flags |= FLAG_HURT;
			quads.info.set(index, overlays | (count << 30));
			quads.info.set(index + 1, flags);
			return true;
		}
	}

	private record BannerFace(float x, float y, float z, float nx, float ny, float nz) {}

	private static final java.util.Set<String> LOGGED = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private static final TypeInfo SKIP = new TypeInfo(false, null, 0, false, false, false, false, 0, SkinLayer.NONE);

	public final Quads casters = new Quads();

	public final Quads nonCasters = new Quads();
	public final Quads playerModel = new Quads();

	public final FloatArrayList emitters = new FloatArrayList();
	private final SubmitNodeStorage playerSubmits = new SubmitNodeStorage();
	private final PoseStack playerPose = new PoseStack();

	public final LongArrayList textureViews = new LongArrayList();

	private java.util.function.Function<net.minecraft.resources.Identifier, long[]> pbr = id -> new long[]{0, 0};
	private final Long2IntOpenHashMap textureIndex = new Long2IntOpenHashMap();
	private final IdentityHashMap<Object, TypeInfo> types = new IdentityHashMap<>();
	private final IdentityHashMap<Object, Capture> consumers = new IdentityHashMap<>();
	private final HashMap<SkinFace, SkinStack> skinFaces = new HashMap<>();
	private final HashMap<BannerFace, Integer> bannerLayers = new HashMap<>();
	private boolean active;
	private double camX, camY, camZ;
	private long blockAtlasView;

	private static final EntityCapture INSTANCE = new EntityCapture();

	public static EntityCapture get() {
		return INSTANCE;
	}

	public void setPbrResolver(java.util.function.Function<net.minecraft.resources.Identifier, long[]> resolver) {
		this.pbr = resolver;
	}

	public int textureCount() {
		return textureViews.size() / 3;
	}

	public VertexConsumer wrapParticles(net.minecraft.client.particle.SingleQuadParticle.Layer layer, VertexConsumer original) {
		if (!active) return original;
		TypeInfo info = types.computeIfAbsent(layer, l -> {
			var id = layer.textureAtlasLocation();
			var view = Minecraft.getInstance().getTextureManager().getTexture(id).getTextureView();
			int tex = textureIndex(view, id);
			return tex < 0 ? SKIP : new TypeInfo(true, nonCasters, tex, false, true, false, false, 0, SkinLayer.NONE);
		});
		if (!info.capture) return original;
		Capture c = consumers.computeIfAbsent(layer, l -> {
			Capture particles = new Capture(info);
			particles.particle = true;
			if (Minecraft.getInstance().getTextureManager().getTexture(layer.textureAtlasLocation()) instanceof TextureAtlas atlas) {
				var suspendedId = Identifier.withDefaultNamespace("generic_0");
				var suspended = atlas.getSprite(suspendedId);
				if (suspended.contents().name().equals(suspendedId)) particles.suspendedSprite = suspended;
				var dripId = Identifier.withDefaultNamespace("drip_fall");
				var drip = atlas.getSprite(dripId);
				if (drip.contents().name().equals(dripId)) particles.dripSprite = drip;

				particles.bubbleSprites = new TextureAtlasSprite[BUBBLE_SPRITES.length];
				for (int i = 0; i < BUBBLE_SPRITES.length; i++) {
					var id = Identifier.withDefaultNamespace(BUBBLE_SPRITES[i]);
					var sprite = atlas.getSprite(id);
					if (sprite.contents().name().equals(id)) particles.bubbleSprites[i] = sprite;
				}
			}
			return particles;
		});
		c.delegate = original;
		return c;
	}

	public int registerTexture(GpuTextureView view, net.minecraft.resources.Identifier id) {
		return textureIndex(view, id);
	}

	public boolean captureWeather(net.minecraft.client.renderer.state.level.WeatherRenderState weather) {
		return weatherColumns(weather.rainColumns, weather.radius, weather.intensity, "rain", 1.0f)
				| weatherColumns(weather.snowColumns, weather.radius, weather.intensity, "snow", 0.8f);
	}

	private boolean weatherColumns(java.util.List<net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance> columns,
								   int radius, float intensity, String texture, float opacity) {
		if (columns.isEmpty() || radius <= 0 || intensity <= 0) return false;
		var id = net.minecraft.resources.Identifier.withDefaultNamespace("textures/environment/" + texture + ".png");
		int tex = textureIndex(Minecraft.getInstance().getTextureManager().getTexture(id).getTextureView(), id);
		if (tex <= 0) return false;
		for (var column : columns) {
			float x = (float) (column.x() + 0.5 - camX), z = (float) (column.z() + 0.5 - camZ);
			float distanceSq = x * x + z * z;
			if (distanceSq < 0.02f) continue;
			float s = 0.5f / (float) Math.sqrt(distanceSq);
			float dx = -z * s, dz = x * s;
			float y0 = (float) (column.bottomY() - camY), y1 = (float) (column.topY() - camY);
			float alpha = intensity * (opacity + (0.5f - opacity) * Math.min(1, distanceSq / (radius * radius)));
			float u0 = column.uOffset(), u1 = u0 + 1;
			float v0 = column.bottomY() * 0.25f + column.vOffset();
			float v1 = column.topY() * 0.25f + column.vOffset();
			weatherVertex(x - dx, y1, z - dz, u0, v0);
			weatherVertex(x + dx, y1, z + dz, u1, v0);
			weatherVertex(x + dx, y0, z + dz, u1, v1);
			weatherVertex(x - dx, y0, z - dz, u0, v1);
			int block = (column.lightCoords() >>> 4) & 15, sky = (column.lightCoords() >>> 20) & 15;
			nonCasters.info.add(Math.round(alpha * 255) << 24 | 0xFFFFFF);
			nonCasters.info.add(1 << 24 | tex << 8 | sky << 4 | block);
		}
		return true;
	}

	private void weatherVertex(float x, float y, float z, float u, float v) {
		nonCasters.pos.add(x);
		nonCasters.pos.add(y);
		nonCasters.pos.add(z);
		nonCasters.uv.add(u);
		nonCasters.uv.add(v);
	}

	private int textureIndex(GpuTextureView view, net.minecraft.resources.Identifier location) {
		if (!(view instanceof VulkanGpuTextureView vk)) return -1;
		long handle = vk.vkImageView();
		if (handle == blockAtlasView) return 0;
		if (textureIndex.containsKey(handle)) return textureIndex.get(handle);
		if (textureCount() >= MAX_TEXTURES) return -1;
		long[] maps = pbr.apply(location);
		textureViews.add(handle);
		textureViews.add(maps[0]);
		textureViews.add(maps[1]);
		int index = textureCount();
		textureIndex.put(handle, index);
		return index;
	}

	public boolean isActive() {
		return active;
	}

	public double camX() {
		return camX;
	}

	public double camY() {
		return camY;
	}

	public double camZ() {
		return camZ;
	}

	public void begin(double camX, double camY, double camZ) {
		casters.clear();
		nonCasters.clear();
		playerModel.clear();
		emitters.clear();
		textureViews.clear();
		textureIndex.clear();
		types.clear();
		consumers.clear();
		bannerLayers.clear();
		skinFaces.clear();
		this.camX = camX;
		this.camY = camY;
		this.camZ = camZ;
		var atlas = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
		blockAtlasView = atlas instanceof VulkanGpuTextureView v ? v.vkImageView() : 0;
		active = true;
	}

	public void captureFirstPersonPlayer(EntityRenderDispatcher dispatcher, LevelRenderState level) {
		var camera = level.cameraRenderState;
		var avatar = level.playerRenderState.avatarRenderState;
		var client = Minecraft.getInstance();
		var player = client.player;
		if (!active || !camera.isFirstPerson || avatar == null || avatar.isInvisible || player == null
				|| client.getCameraEntity() != player || player.isSpectator() || player.isSleeping()) return;

		playerPose.setIdentity();
		dispatcher.submit(avatar, camera, avatar.x - camX, avatar.y - camY, avatar.z - camZ, playerPose, playerSubmits);
		playerSubmits.drainPhases(phase -> phase.sortInto((node, ordered) -> {
			if (node instanceof ModelFeatureRenderer.Submit<?> model) capturePlayerModel(model);
		}));
	}

	private <S> void capturePlayerModel(ModelFeatureRenderer.Submit<S> submit) {
		TypeInfo type = classify(null, submit.renderType());
		if (!type.capture) return;
		Capture capture = new Capture(new TypeInfo(true, playerModel, type.texIndex, false, false, false, false, 0, SkinLayer.NONE));
		VertexConsumer vertices = submit.uvMapping() == null ? capture : submit.uvMapping().wrap(capture);
		playerPose.last().set(submit.pose());
		submit.model().setupAnim(submit.state());
		submit.model().renderToBuffer(playerPose, vertices, submit.lightCoords(), submit.overlayCoords(), submit.tintedColor());
		capture.flushPartial();
	}

	public void end() {
		for (Capture c : consumers.values()) c.flushPartial();
		active = false;
	}

	public VertexConsumer wrap(RenderTypeFeatureRenderer<?> renderer, RenderType type, VertexConsumer original) {
		if (!active) return original;
		TypeInfo info = types.computeIfAbsent(type, k -> {
			RenderType t = (RenderType) k;
			TypeInfo ti = classify(renderer, t);
			if (LOGGED.add(typeName(t)))
				dev.pathtracer.mc.PathTracerClient.LOGGER.debug("[pathtracer] capture {} via {} -> {}",
						typeName(t), renderer.getClass().getSimpleName(), ti.capture ? "texture " + ti.texIndex : "skip");
			return ti;
		});
		if (!info.capture) return original;
		Capture c = consumers.computeIfAbsent(type, t -> new Capture(info));
		c.delegate = original;
		return c;
	}

	private TypeInfo classify(RenderTypeFeatureRenderer<?> renderer, RenderType type) {
		if (renderer instanceof ShadowFeatureRenderer || renderer instanceof ShapeOutlineFeatureRenderer
				|| renderer instanceof GizmoFeatureRenderer || renderer instanceof LeashFeatureRenderer) return SKIP;
		if (type.primitiveTopology() != PrimitiveTopology.QUADS || type.isOutline()) return SKIP;
		String name = typeName(type);
		if (name.contains("see_through") || name.contains("crumbling") || name.contains("glint") || name.contains("outline")
				|| name.contains("background") || name.contains("debug") || name.contains("lines") || name.contains("water_mask"))
			return SKIP;
		PreparedRenderType prepared = type.prepare();
		GpuTextureView view = null;
		for (PreparedRenderType.Texture t : prepared.textures()) {
			if (t.name().equals("Sampler0")) view = t.textureView();
		}
		Object binding = ((dev.pathtracer.mc.mixin.RenderSetupAccessor) (Object) ((dev.pathtracer.mc.mixin.RenderTypeAccessor) type).pathtracer$state())
				.pathtracer$textures().get("Sampler0");
		var location = binding == null ? null : ((dev.pathtracer.mc.mixin.TextureBindingAccessor) binding).pathtracer$location();
		int texIndex = textureIndex(view, location);
		if (texIndex < 0) return SKIP;
		boolean text = renderer instanceof TextFeatureRenderer;
		String path = location == null ? "" : location.getPath();
		boolean crystalBeam = path.endsWith("/end_crystal_beam.png");
		boolean glowSquid = path.contains("/glow_squid");
		boolean lightning = name.contains("lightning");
		boolean flame = renderer instanceof FlameFeatureRenderer;
		boolean emissiveType = glowSquid || lightning || crystalBeam || name.contains("beacon_beam")
				|| name.contains("end_portal") || name.contains("end_gateway");
		boolean emissiveIfFullbright = text || flame;
		Quads target = emissiveIfFullbright ? nonCasters : casters;
		boolean bannerPattern = name.equals("banner_pattern") && Sheets.BANNER_SHEET.equals(location);
		int emitterColor = 0;

		if (glowSquid) {
			emitterColor = 0x47DCC3;
		} else if (flame) {
			emitterColor = 0xFF9A48;
		} else if (lightning) {
			emitterColor = 0xB6D7FF;
		}

		return new TypeInfo(true, target, texIndex, emissiveType, emissiveIfFullbright, bannerPattern,
				crystalBeam, emitterColor, SkinLayer.of(path));
	}

	private void addEmitter(float x, float y, float z, int color) {
		float r = ((color >> 16) & 255) / 255f, g = ((color >> 8) & 255) / 255f, b = (color & 255) / 255f;

		for (int i = 0; i < emitters.size(); i += 6) {
			float px = emitters.getFloat(i), py = emitters.getFloat(i + 1), pz = emitters.getFloat(i + 2);
			float dx = x - px, dy = y - py, dz = z - pz;
			if (dx * dx + dy * dy + dz * dz < 1.0f
					&& emitters.getFloat(i + 3) == r && emitters.getFloat(i + 4) == g && emitters.getFloat(i + 5) == b) return;
		}

		emitters.add(x);
		emitters.add(y);
		emitters.add(z);
		emitters.add(r);
		emitters.add(g);
		emitters.add(b);
	}

	static String typeName(RenderType type) {
		String s = type.toString();
		int start = s.indexOf('[') + 1, end = s.indexOf(':');
		return (end > start ? s.substring(start, end) : s).toLowerCase(Locale.ROOT);
	}

	private final class Capture implements VertexConsumer {
		private final TypeInfo info;
		private TextureAtlasSprite[] bubbleSprites;
		private TextureAtlasSprite suspendedSprite;
		private TextureAtlasSprite dripSprite;
		private boolean particle;
		VertexConsumer delegate;
		private final float[] vx = new float[4], vy = new float[4], vz = new float[4], vu = new float[4], vv = new float[4];
		private int color0 = -1, light0;
		private boolean hurt;
		private float nx0, ny0, nz0;
		private int n = -1;

		Capture(TypeInfo info) {
			this.info = info;
		}

		private void startVertex(float x, float y, float z) {
			if (n == 3) emitQuad();
			n = n == 3 ? 0 : n + 1;
			vx[n] = x;
			vy[n] = y;
			vz[n] = z;
			vu[n] = 0;
			vv[n] = 0;
			if (n == 0) {
				color0 = -1;
				light0 = 0;
				hurt = false;
			}
		}

		void flushPartial() {
			if (n == 3) emitQuad();
			n = -1;
		}

		private boolean mergeSkin(Quads q) {
			SkinFace face = new SkinFace(vx[0], vy[0], vz[0], vx[2], vy[2], vz[2], vu[0], vv[0]);
			SkinStack stack = skinFaces.computeIfAbsent(face, key -> new SkinStack(q.info.size()));
			return stack.add(q, info.skin, info.texIndex, hurt);
		}

		private void emitQuad() {
			Quads q = info.target;
			if (info.skin != SkinLayer.NONE && mergeSkin(q)) {
				n = -1;
				return;
			}

			float offset = 0;
			if (info.bannerPattern) {

				var face = new BannerFace(vx[0], vy[0], vz[0], nx0, ny0, nz0);
				offset = Math.min(17, bannerLayers.merge(face, 1, Integer::sum)) * 0.00008f;
			}
			for (int i = 0; i < 4; i++) {
				q.pos.add(vx[i] + nx0 * offset);
				q.pos.add(vy[i] + ny0 * offset);
				q.pos.add(vz[i] + nz0 * offset);
				q.uv.add(vu[i]);
				q.uv.add(vv[i]);
			}
			boolean emissive = info.emissiveType || (info.emissiveIfFullbright && light0 == FULLBRIGHT);
			if (info.emitterColor != 0 && (info.target != nonCasters || emissive)) {
				addEmitter((vx[0] + vx[1] + vx[2] + vx[3]) * 0.25f,
						(vy[0] + vy[1] + vy[2] + vy[3]) * 0.25f,
						(vz[0] + vz[1] + vz[2] + vz[3]) * 0.25f, info.emitterColor);
			}
			q.info.add(color0);
			int flags = (1 << 4) | (emissive ? FLAG_EMISSIVE : 0) | ((info.texIndex & 0xFFF) << 8)
					| (((light0 >> 20) & 15) << 26);
			if (info.crystalBeam) flags |= FLAG_CRYSTAL_BEAM;
			if (!particle && hurt) flags |= FLAG_HURT;
			if (particle) flags |= FLAG_PARTICLE | ((light0 >> 4) & 15);
			if (isBubble()) flags |= FLAG_BUBBLE;
			else if (matchesSprite(suspendedSprite) || isSpore()) flags |= FLAG_SUSPENDED_PARTICLE;
			q.info.add(flags);
			n = -1;
		}

		private boolean isSpore() {
			if (!matchesSprite(dripSprite)) return false;

			int green = color0 >> 8 & 255;
			return green > (color0 >> 16 & 255) && green > (color0 & 255);
		}

		private boolean isBubble() {
			if (bubbleSprites == null) return false;
			for (var sprite : bubbleSprites) {
				if (matchesSprite(sprite)) return true;
			}
			return false;
		}

		private boolean matchesSprite(TextureAtlasSprite sprite) {
			if (sprite == null) return false;
			float u = (vu[0] + vu[2]) * 0.5f;
			float v = (vv[0] + vv[2]) * 0.5f;
			return u >= sprite.getU0() && u <= sprite.getU1() && v >= sprite.getV0() && v <= sprite.getV1();
		}

		@Override
		public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light, float nx, float ny, float nz) {
			if (delegate != null) delegate.addVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz);
			startVertex(x, y, z);
			vu[n] = u;
			vv[n] = v;
			if (n == 0) {
				color0 = color;
				light0 = light;
				hurt = (overlay >>> 16) == net.minecraft.client.renderer.texture.OverlayTexture.v(true);
				nx0 = nx;
				ny0 = ny;
				nz0 = nz;
			}
			if (info.bannerPattern && n == 3) emitQuad();
		}

		@Override
		public VertexConsumer addVertex(float x, float y, float z) {
			if (delegate != null) delegate.addVertex(x, y, z);
			startVertex(x, y, z);
			return this;
		}

		@Override
		public VertexConsumer setColor(int r, int g, int b, int a) {
			if (delegate != null) delegate.setColor(r, g, b, a);
			if (n == 0) color0 = (a & 255) << 24 | (r & 255) << 16 | (g & 255) << 8 | (b & 255);
			return this;
		}

		@Override
		public VertexConsumer setColor(int color) {
			if (delegate != null) delegate.setColor(color);
			if (n == 0) color0 = color;
			return this;
		}

		@Override
		public VertexConsumer setUv(float u, float v) {
			if (delegate != null) delegate.setUv(u, v);
			if (n >= 0) {
				vu[n] = u;
				vv[n] = v;
			}
			return this;
		}

		@Override
		public VertexConsumer setUv1(int u, int v) {
			if (delegate != null) delegate.setUv1(u, v);
			if (n == 0) hurt = v == net.minecraft.client.renderer.texture.OverlayTexture.v(true);
			return this;
		}

		@Override
		public VertexConsumer setUv2(int u, int v) {
			if (delegate != null) delegate.setUv2(u, v);
			if (n == 0) light0 = (u & 0xFFFF) | (v << 16);
			return this;
		}

		@Override
		public VertexConsumer setUv3(float u, float v) {
			if (delegate != null) delegate.setUv3(u, v);
			return this;
		}

		@Override
		public VertexConsumer setNormal(float x, float y, float z) {
			if (delegate != null) delegate.setNormal(x, y, z);
			return this;
		}

		@Override
		public VertexConsumer setLineWidth(float width) {
			if (delegate != null) delegate.setLineWidth(width);
			return this;
		}
	}
}
