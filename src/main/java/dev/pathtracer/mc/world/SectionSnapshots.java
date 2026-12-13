package dev.pathtracer.mc.world;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.core.SectionPos;

final class SectionSnapshots {
	private static final int CAPACITY = 512;

	private final Long2ObjectLinkedOpenHashMap<SectionCopy> copies = new Long2ObjectLinkedOpenHashMap<>(CAPACITY);
	private long reused;
	private long created;

	RenderSectionRegion region(ClientLevel level, int sx, int sy, int sz) {
		SectionCopy[] sections = new SectionCopy[27];
		int index = 0;
		for (int z = sz - 1; z <= sz + 1; z++) {
			for (int y = sy - 1; y <= sy + 1; y++) {
				for (int x = sx - 1; x <= sx + 1; x++) {
					sections[index++] = copy(level, x, y, z);
				}
			}
		}

		return new RenderSectionRegion(level, sx - 1, sy - 1, sz - 1, sections);
	}

	private SectionCopy copy(ClientLevel level, int x, int y, int z) {
		long key = SectionPos.asLong(x, y, z);
		SectionCopy copy = copies.getAndMoveToFirst(key);
		if (copy != null) {
			reused++;
			return copy;
		}

		var chunk = level.getChunk(x, z);
		copy = new SectionCopy(chunk, chunk.getSectionIndexFromSectionY(y));
		if (copies.size() == CAPACITY) {
			copies.removeLast();
		}

		copies.putAndMoveToFirst(key, copy);
		created++;
		return copy;
	}

	void invalidate(long key) {
		copies.remove(key);
	}

	void invalidateColumn(ClientLevel level, int x, int z) {
		for (int y = level.getMinSectionY() - 1; y <= level.getMaxSectionY() + 1; y++) {
			invalidate(SectionPos.asLong(x, y, z));
		}
	}

	void clear() {
		copies.clear();
	}

	long reused() {
		return reused;
	}

	long created() {
		return created;
	}
}
