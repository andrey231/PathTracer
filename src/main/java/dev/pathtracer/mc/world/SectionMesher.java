package dev.pathtracer.mc.world;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.pathtracer.core.world.SectionMeshData;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.TintedGlassBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.tags.FluidTags;
import org.jspecify.annotations.Nullable;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

public final class SectionMesher {
	private static final int GLASS = 1 << 20;
	private static final int WATER = 1 << 21;
	private static final int TINTED_GLASS = 1 << 22;
	private static final int STAINED_GLASS = 1 << 23;
	private static final int GRASS_OVERLAY = 1 << 24;
	private static final Identifier GRASS_SIDE_OVERLAY = Identifier.withDefaultNamespace("block/grass_block_side_overlay");
	private static final int FLAME = 1 << 25;
	private static final int NETHER_PORTAL = 1 << 31;
	private static final int LAYERS = 3;

	private final BlockStateModelSet blockModels;
	private final ModelBlockRenderer blockRenderer;
	private final FluidRenderer fluidRenderer;

	private final FloatArrayList[] pos = new FloatArrayList[LAYERS];
	private final FloatArrayList[] uv = new FloatArrayList[LAYERS];
	private final IntArrayList[] info = new IntArrayList[LAYERS];
	private final IntArrayList grassOverlayUvs = new IntArrayList();
	private int firstGrassFace = -1;
	private final IntArrayList lights = new IntArrayList();
	private final FluidCapture[] fluidCapture = new FluidCapture[LAYERS];

	public SectionMesher(BlockStateModelSet blockModels, FluidStateModelSet fluidModels, BlockColors blockColors) {
		this.blockModels = blockModels;

		this.blockRenderer = new ModelBlockRenderer(false, true, blockColors);
		this.fluidRenderer = new FluidRenderer(fluidModels);
		for (int i = 0; i < LAYERS; i++) {
			pos[i] = new FloatArrayList();
			uv[i] = new FloatArrayList();
			info[i] = new IntArrayList();
			fluidCapture[i] = new FluidCapture(i);
		}
	}

	static int layerOf(ChunkSectionLayer layer) {
		return switch (layer) {
			case SOLID -> 0;
			case CUTOUT -> 1;
			case TRANSLUCENT -> 2;
		};
	}

	static int materialFlags(Block block) {
		if (block == Blocks.NETHER_PORTAL) return NETHER_PORTAL;
		if (block == Blocks.FIRE || block == Blocks.SOUL_FIRE) return FLAME;
		if (block instanceof TintedGlassBlock) return GLASS | TINTED_GLASS;
		if (block instanceof StainedGlassBlock || block instanceof StainedGlassPaneBlock) return GLASS | STAINED_GLASS;
		if (block == Blocks.GLASS || block == Blocks.GLASS_PANE) return GLASS;
		return 0;
	}

	public SectionMeshData mesh(int sx, int sy, int sz, RenderSectionRegion region) {
		for (int i = 0; i < LAYERS; i++) {
			pos[i].clear();
			uv[i].clear();
			info[i].clear();
		}
		lights.clear();
		grassOverlayUvs.clear();

		BlockAndTintGetter level = new UnshadedRegion(region);
		BlockPos min = SectionPos.of(sx, sy, sz).origin();
		BlockPos max = min.offset(15, 15, 15);
		for (BlockPos p : BlockPos.betweenClosed(min, max)) {
			BlockState state = region.getBlockState(p);
			if (state.isAir()) continue;
			int emission = state.getLightEmission();
			int verticesBefore = emission > 0 ? vertexCount() : 0;
			FluidState fluid = state.getFluidState();
			if (!fluid.isEmpty()) {
				int flags = fluid.is(FluidTags.WATER) ? WATER : 0;
				for (FluidCapture c : fluidCapture) {
					c.blockLight = emission;
					c.flags = flags;
				}
				fluidRenderer.tesselate(level, p, layer -> fluidCapture[layerOf(layer)], state, fluid);
			}
			if (state.getRenderShape() == RenderShape.MODEL) {
				var block = state.getBlock();
				final int flags = materialFlags(block);
				final int glassColor = switch (block) {
					case StainedGlassBlock glass -> glass.getColor().getTextureDiffuseColor();
					case StainedGlassPaneBlock pane -> pane.getColor().getTextureDiffuseColor();
					default -> -1;
				};
				firstGrassFace = block == Blocks.GRASS_BLOCK ? info[0].size() / 2 : -1;
				blockRenderer.tesselateBlock(
						(x, y, z, quad, instance) -> putQuad(x, y, z, quad, instance, emission, flags, glassColor),
						SectionPos.sectionRelative(p.getX()), SectionPos.sectionRelative(p.getY()), SectionPos.sectionRelative(p.getZ()),
						level, p, state, blockModels.get(state), state.getSeed(p));
			}

			if (emission > 0 && (state.getBlock() != Blocks.LAVA || verticesBefore != vertexCount())) {
				lights.add(p.getX());
				lights.add(p.getY());
				lights.add(p.getZ());
				lights.add(emission);
				lights.add(LightColors.of(state));
			}
		}
		return build(sx, sy, sz);
	}

	private void putQuad(float x, float y, float z, BakedQuad quad, QuadInstance instance, int blockLight, int flags, int glassColor) {
		int layer = (flags & GLASS) != 0 ? 2 : layerOf(quad.materialInfo().layer());
		if ((flags & FLAME) != 0) layer = 1;
		if (firstGrassFace >= 0 && layer == 1 && mergeGrassOverlay(x, y, z, quad, instance)) return;

		FloatArrayList ps = pos[layer], us = uv[layer];
		for (int v = 0; v < 4; v++) {
			Vector3fc p = quad.position(v);
			ps.add(p.x() + x);
			ps.add(p.y() + y);
			ps.add(p.z() + z);
			long packed = quad.packedUV(v);
			us.add(UVPair.unpackU(packed));
			us.add(UVPair.unpackV(packed));
		}
		int light = Math.max(blockLight, quad.materialInfo().lightEmission());
		int sky = 0;
		for (int v = 0; v < 4; v++) sky += (instance.getLightCoords(v) >> 20) & 15;
		info[layer].add((flags & STAINED_GLASS) != 0 ? glassColor : instance.getColor(0));
		info[layer].add((light & 15) | (layer << 4) | flags | (((sky + 2) / 4) << 26));
	}

	private boolean mergeGrassOverlay(float x, float y, float z, BakedQuad quad, QuadInstance instance) {
		if (!GRASS_SIDE_OVERLAY.equals(quad.materialInfo().sprite().contents().name())) return false;

		for (int face = firstGrassFace; face < info[0].size() / 2; face++) {
			if ((info[0].getInt(face * 2 + 1) & GRASS_OVERLAY) != 0 || !matchesFace(face, x, y, z, quad)) continue;

			int index = grassOverlayUvs.size() / 4;

			for (int v = 0; v < 4; v++) {
				long packed = quad.packedUV(v);
				grassOverlayUvs.add(packUv(UVPair.unpackU(packed), UVPair.unpackV(packed)));
			}

			info[0].set(face * 2, (instance.getColor(0) & 0xFFFFFF) | ((index >>> 12) << 24));
			info[0].set(face * 2 + 1, info[0].getInt(face * 2 + 1) | GRASS_OVERLAY | ((index & 0xFFF) << 8));
			return true;
		}

		return false;
	}

	private boolean matchesFace(int face, float x, float y, float z, BakedQuad quad) {
		for (int v = 0; v < 4; v++) {
			Vector3fc p = quad.position(v);
			int i = face * 12 + v * 3;
			if (pos[0].getFloat(i) != p.x() + x || pos[0].getFloat(i + 1) != p.y() + y || pos[0].getFloat(i + 2) != p.z() + z) {
				return false;
			}
		}

		return true;
	}

	private static int packUv(float u, float v) {
		int x = Math.round(Math.clamp(u, 0f, 1f) * 65535f);
		int y = Math.round(Math.clamp(v, 0f, 1f) * 65535f);
		return x | (y << 16);
	}

	private int vertexCount() {
		return pos[0].size() + pos[1].size() + pos[2].size();
	}

	private SectionMeshData build(int sx, int sy, int sz) {
		int[] counts = new int[LAYERS];
		int total = 0;
		for (int i = 0; i < LAYERS; i++) {
			counts[i] = info[i].size() / 2;
			total += counts[i];
		}
		int[] lightArr = lights.toIntArray();
		if (total == 0) return new SectionMeshData(sx, sy, sz, 0, 0, 0, null, lightArr);

		ByteBuffer buf = MemoryUtil.memAlloc(total * SectionMeshData.QUAD_BYTES + grassOverlayUvs.size() * Integer.BYTES);
		long base = MemoryUtil.memAddress(buf);
		long posOff = base, uvOff = base + (long) total * SectionMeshData.POS_BYTES;
		long infoOff = uvOff + (long) total * SectionMeshData.UV_BYTES;
		for (int i = 0; i < LAYERS; i++) {
			float[] p = pos[i].elements();
			for (int k = 0, n = pos[i].size(); k < n; k++, posOff += 4) MemoryUtil.memPutFloat(posOff, p[k]);
			float[] u = uv[i].elements();
			for (int k = 0, n = uv[i].size(); k < n; k += 2, uvOff += 4) {
				MemoryUtil.memPutInt(uvOff, packUv(u[k], u[k + 1]));
			}
			int[] q = info[i].elements();
			for (int k = 0, n = info[i].size(); k < n; k++, infoOff += 4) MemoryUtil.memPutInt(infoOff, q[k]);
		}

		for (int i = 0; i < grassOverlayUvs.size(); i++, infoOff += Integer.BYTES) {
			MemoryUtil.memPutInt(infoOff, grassOverlayUvs.getInt(i));
		}

		return new SectionMeshData(sx, sy, sz, total, counts[0], counts[0] + counts[1], buf, lightArr);
	}

	private final class FluidCapture implements VertexConsumer {
		private final int layer;
		int blockLight, flags;
		private int vertex;
		private int color;

		FluidCapture(int layer) {
			this.layer = layer;
		}

		@Override
		public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light, float nx, float ny, float nz) {
			pos[layer].add(x);
			pos[layer].add(y);
			pos[layer].add(z);
			uv[layer].add(u);
			uv[layer].add(v);
			if (vertex == 0) this.color = color;
			if (++vertex == 4) {
				vertex = 0;
				info[layer].add(this.color);
				info[layer].add((blockLight & 15) | (layer << 4) | flags);
			}
		}

		@Override public VertexConsumer addVertex(float x, float y, float z) { throw new UnsupportedOperationException(); }
		@Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
		@Override public VertexConsumer setColor(int color) { return this; }
		@Override public VertexConsumer setUv(float u, float v) { return this; }
		@Override public VertexConsumer setUv1(int u, int v) { return this; }
		@Override public VertexConsumer setUv2(int u, int v) { return this; }
		@Override public VertexConsumer setUv3(float u, float v) { return this; }
		@Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
		@Override public VertexConsumer setLineWidth(float width) { return this; }
	}

	private record UnshadedRegion(RenderSectionRegion region) implements BlockAndTintGetter {
		private static final CardinalLighting FLAT = new CardinalLighting(1, 1, 1, 1, 1, 1);

		@Override public CardinalLighting cardinalLighting() { return FLAT; }
		@Override public int getBlockTint(BlockPos pos, ColorResolver color) { return region.getBlockTint(pos, color); }
		@Override public LevelLightEngine getLightEngine() { return region.getLightEngine(); }
		@Override public @Nullable BlockEntity getBlockEntity(BlockPos pos) { return region.getBlockEntity(pos); }
		@Override public BlockState getBlockState(BlockPos pos) { return region.getBlockState(pos); }
		@Override public FluidState getFluidState(BlockPos pos) { return region.getFluidState(pos); }
		@Override public int getHeight() { return region.getHeight(); }
		@Override public int getMinY() { return region.getMinY(); }
	}
}
