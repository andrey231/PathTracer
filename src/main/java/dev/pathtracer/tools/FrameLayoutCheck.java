package dev.pathtracer.tools;

import dev.pathtracer.core.render.FrameUniforms;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;

final class FrameLayoutCheck {
	private static final int HEADER_WORDS = 5;
	private static final int OP_NAME = 5;
	private static final int OP_MEMBER_NAME = 6;
	private static final int OP_MEMBER_DECORATE = 72;
	private static final int OFFSET = 35;

	private FrameLayoutCheck() {}

	static void verify(ByteBuffer spirv) {
		var words = spirv.slice().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
		var names = new HashMap<Integer, String>();
		var offsets = new HashMap<String, Integer>();
		int frame = -1;

		for (int i = HEADER_WORDS; i < words.limit();) {
			int instruction = words.get(i);
			int length = instruction >>> 16;
			int opcode = instruction & 0xffff;
			if (length == 0 || i + length > words.limit()) throw new IllegalStateException("Invalid SPIR-V instruction");

			if (opcode == OP_NAME && "PtFrameUBO".equals(string(spirv, i + 2))) {
				frame = words.get(i + 1);
			} else if (opcode == OP_MEMBER_NAME && words.get(i + 1) == frame) {
				names.put(words.get(i + 2), string(spirv, i + 3));
			} else if (opcode == OP_MEMBER_DECORATE && words.get(i + 1) == frame && words.get(i + 3) == OFFSET) {
				offsets.put(names.get(words.get(i + 2)), words.get(i + 4));
			}

			i += length;
		}

		var expected = FrameUniforms.offsets();

		if (!expected.equals(offsets)) {
			offsets.entrySet().removeAll(expected.entrySet());
			throw new IllegalStateException("PtFrameUBO mismatch, expected " + expected + ", differing SPIR-V fields " + offsets);
		}

		System.out.printf("PtFrameUBO verified %d offsets, Java buffer %d bytes%n", offsets.size(), FrameUniforms.BYTES);
	}

	private static String string(ByteBuffer spirv, int word) {
		return MemoryUtil.memUTF8(MemoryUtil.memAddress(spirv) + (long) word * Integer.BYTES);
	}
}
