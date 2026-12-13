package dev.pathtracer.core.render;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.libffi.FFICIF;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.nio.charset.StandardCharsets;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.lwjgl.system.libffi.LibFFI.*;

final class Ngx {
	static final int FEATURE_RAY_RECONSTRUCTION = 13;
	static final int SDK_VERSION = 0x15;
	static final int ENGINE_TYPE_CUSTOM = 0;
	static final String PROJECT_ID = "6159cf62-b020-45af-928e-de46e160acd1";
	static final String PROJECT_VERSION = "0.1";

	private static final long SET_VOID_POINTER = 0x00, SET_I = 0x18, SET_UI = 0x20, SET_F = 0x30, GET_I = 0x58;

	static final int QUALITY_DLAA = 5, DENOISE_DL_UNIFIED = 1, ROUGHNESS_PACKED = 1, DEPTH_LINEAR = 0;

	static final int FLAGS_HDR_MV_LOWRES_AUTO_EXPOSURE = (1 << 0) | (1 << 1) | (1 << 6);

	static final StructLayout SUBRESOURCE_RANGE =
			MemoryLayout.structLayout(JAVA_INT.withName("aspectMask"), JAVA_INT.withName("baseMipLevel"),
					JAVA_INT.withName("levelCount"), JAVA_INT.withName("baseArrayLayer"),
					JAVA_INT.withName("layerCount"));
	static final StructLayout IMAGE_VIEW_INFO = MemoryLayout.structLayout(
			ADDRESS.withName("imageView"), ADDRESS.withName("image"), SUBRESOURCE_RANGE.withName("subresource"),
			JAVA_INT.withName("format"), JAVA_INT.withName("width"), JAVA_INT.withName("height"));

	static final StructLayout RESOURCE_VK = MemoryLayout.structLayout(
			IMAGE_VIEW_INFO.withName("imageViewInfo"), JAVA_INT.withName("type"), ValueLayout.JAVA_BOOLEAN.withName("readWrite"),
			MemoryLayout.paddingLayout(3));

	static final StructLayout COMMON_INFO = MemoryLayout.structLayout(
			ADDRESS.withName("pathList"), JAVA_INT.withName("pathCount"), MemoryLayout.paddingLayout(4),
			ADDRESS.withName("internal"),
			ADDRESS.withName("logCallback"), JAVA_INT.withName("logLevel"),
			ValueLayout.JAVA_BOOLEAN.withName("disableOtherSinks"), MemoryLayout.paddingLayout(3));

	private static final Linker LINKER = Linker.nativeLinker();

	private final SymbolLookup symbols;

	private final long init;
	private final MethodHandle allocateParameters, capabilityParameters, createFeature, evaluate,
			releaseFeature, destroyParameters, shutdown;
	private final MemorySegment featureHandle;
	private MemorySegment parameters;
	private MethodHandle setVoid, setI, setUi, setF, getI;

	private static volatile Path cachedCore;
	private static volatile boolean coreSearched;

	private Ngx(Arena arena, SymbolLookup symbols) {
		this.symbols = symbols;
		this.featureHandle = arena.allocate(ADDRESS);
		init = symbols.findOrThrow("NVSDK_NGX_VULKAN_Init_ProjectID_Ext").address();
		allocateParameters = downcall("NVSDK_NGX_VULKAN_AllocateParameters", FunctionDescriptor.of(JAVA_INT, ADDRESS));
		capabilityParameters = downcall("NVSDK_NGX_VULKAN_GetCapabilityParameters", FunctionDescriptor.of(JAVA_INT, ADDRESS));
		createFeature = downcall("NVSDK_NGX_VULKAN_CreateFeature1",
				FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
		evaluate = downcall("NVSDK_NGX_VULKAN_EvaluateFeature",
				FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
		releaseFeature = downcall("NVSDK_NGX_VULKAN_ReleaseFeature", FunctionDescriptor.of(JAVA_INT, ADDRESS));
		destroyParameters = downcall("NVSDK_NGX_VULKAN_DestroyParameters", FunctionDescriptor.of(JAVA_INT, ADDRESS));
		shutdown = downcall("NVSDK_NGX_VULKAN_Shutdown1", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
	}

	static Optional<Path> corePath() {
		if (!coreSearched) {
			synchronized (Ngx.class) {
				if (!coreSearched) {
					cachedCore = locateCore();
					coreSearched = true;
				}
			}
		}
		return Optional.ofNullable(cachedCore);
	}

	private static Path locateCore() {
		if (!System.getProperty("os.name", "").startsWith("Windows") || !"amd64".equals(System.getProperty("os.arch")))
			return null;
		Path system = Path.of(System.getenv("SystemRoot"), "System32");
		try (Arena temp = Arena.ofConfined()) {
			var registry = SymbolLookup.libraryLookup(system.resolve("advapi32.dll"), temp);
			var read = downcall(registry.findOrThrow("RegGetValueW"), FunctionDescriptor.of(JAVA_INT,
					ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
			var key = temp.allocateFrom("SOFTWARE\\NVIDIA Corporation\\Global\\NGXCore", StandardCharsets.UTF_16LE);
			var value = temp.allocateFrom("FullPath", StandardCharsets.UTF_16LE);
			var size = temp.allocate(JAVA_INT);
			var output = temp.allocate(32768, 2);
			size.set(JAVA_INT, 0, (int) output.byteSize());
			final int stringIn64BitView = 0x00010002;
			int result = (int) read.invokeExact(MemorySegment.ofAddress(0xffffffff80000002L), key, value,
					stringIn64BitView, MemorySegment.NULL, output, size);
			if (result != 0) return null;
			Path repository = system.resolve("DriverStore").resolve("FileRepository").toRealPath();
			Path directory = Path.of(output.getString(0, StandardCharsets.UTF_16LE)).toRealPath();
			if (!directory.startsWith(repository)) return null;
			Path core = directory.resolve("_nvngx.dll");
			return Files.isRegularFile(core) ? core : null;
		} catch (Throwable failure) {
			return null;
		}
	}

	static List<Path> modelPaths(Path core) {
		Path builtins = core.resolveSibling("ngx-builtins");
		return Files.isRegularFile(builtins.resolve("nvngx_dlssd.dll")) ? List.of(builtins) : List.of();
	}

	static Ngx open(Arena arena, Path core) {
		return new Ngx(arena, SymbolLookup.libraryLookup(core, arena));
	}

	int init(MemorySegment projectId, MemorySegment engineVersion, MemorySegment dataPath,
			 long instance, long physicalDevice, long device, long getInstanceProcAddr, long getDeviceProcAddr,
			 MemorySegment commonInfo) throws Throwable {

		try (MemoryStack stack = MemoryStack.stackPush()) {
			var values = stack.longs(projectId.address(), ENGINE_TYPE_CUSTOM, engineVersion.address(), dataPath.address(),
					instance, physicalDevice, device, getInstanceProcAddr, getDeviceProcAddr, SDK_VERSION, commonInfo.address());
			var types = stack.mallocPointer(values.capacity());
			var arguments = stack.mallocPointer(values.capacity());
			long address = org.lwjgl.system.MemoryUtil.memAddress(values);
			for (int i = 0; i < values.capacity(); i++) {
				types.put(i, (i == 1 || i == 9 ? ffi_type_uint32 : ffi_type_pointer).address());
				arguments.put(i, address + (long) i * Long.BYTES);
			}
			var cif = FFICIF.calloc(stack);
			if (ffi_prep_cif(cif, FFI_DEFAULT_ABI, ffi_type_uint32, types) != FFI_OK)
				throw new IllegalStateException("Could not prepare NGX initialization");
			var result = stack.malloc(Long.BYTES);
			ffi_call(cif, init, result, arguments);
			return result.getInt(0);
		}
	}

	int capabilityParameters(MemorySegment out) throws Throwable {
		return (int) capabilityParameters.invokeExact(out);
	}

	int allocateParameters(MemorySegment out) throws Throwable {
		int result = (int) allocateParameters.invokeExact(out);
		if (result == 1) {
			parameters = out.get(ADDRESS, 0);
			bindParameters(parameters);
		}
		return result;
	}

	int createFeature(long device, long commandBuffer, MemorySegment parameters) throws Throwable {
		return (int) createFeature.invokeExact(MemorySegment.ofAddress(device), MemorySegment.ofAddress(commandBuffer),
				FEATURE_RAY_RECONSTRUCTION, parameters, featureHandle);
	}

	MemorySegment createdFeature() {
		return featureHandle.get(ADDRESS, 0);
	}

	int evaluate(long commandBuffer, MemorySegment handle, MemorySegment parameters) throws Throwable {
		return (int) evaluate.invokeExact(MemorySegment.ofAddress(commandBuffer), handle, parameters, MemorySegment.NULL);
	}

	int releaseFeature(MemorySegment handle) throws Throwable {
		return (int) releaseFeature.invokeExact(handle);
	}

	int destroyParameters() throws Throwable {
		return (int) destroyParameters.invokeExact(parameters);
	}

	int shutdown(long device) throws Throwable {
		try (Arena temp = Arena.ofConfined()) {

			return (int) shutdown.invokeExact(MemorySegment.ofAddress(device), temp.allocate(JAVA_INT));
		}
	}

	MemorySegment parameters() {
		return parameters;
	}

	void bindParameters(MemorySegment object) {
		if (object.equals(MemorySegment.NULL)) throw new IllegalStateException("NGX parameter object is null");
		MemorySegment table = object.reinterpret(ADDRESS.byteSize()).get(ADDRESS, 0).reinterpret(GET_I + ADDRESS.byteSize());
		if (table.equals(MemorySegment.NULL)) throw new IllegalStateException("NGX parameter object is invalid");
		if (setVoid == null) {
			setVoid = downcall(table.get(ADDRESS, SET_VOID_POINTER), FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS));
			setI = downcall(table.get(ADDRESS, SET_I), FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT));
			setUi = downcall(table.get(ADDRESS, SET_UI), FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT));
			setF = downcall(table.get(ADDRESS, SET_F), FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_FLOAT));
			getI = downcall(table.get(ADDRESS, GET_I), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
		}
	}

	void setVoid(MemorySegment parameters, MemorySegment name, MemorySegment value) {
		try {
			setVoid.invokeExact(parameters, name, value);
		} catch (Throwable failure) {
			throw new IllegalStateException("NGX SetVoidPointer failed", failure);
		}
	}

	void setI(MemorySegment parameters, MemorySegment name, int value) {
		try {
			setI.invokeExact(parameters, name, value);
		} catch (Throwable failure) {
			throw new IllegalStateException("NGX SetI failed", failure);
		}
	}

	void setUi(MemorySegment parameters, MemorySegment name, int value) {
		try {
			setUi.invokeExact(parameters, name, value);
		} catch (Throwable failure) {
			throw new IllegalStateException("NGX SetUI failed", failure);
		}
	}

	void setF(MemorySegment parameters, MemorySegment name, float value) {
		try {
			setF.invokeExact(parameters, name, value);
		} catch (Throwable failure) {
			throw new IllegalStateException("NGX SetF failed", failure);
		}
	}

	int getI(MemorySegment parameters, MemorySegment name, MemorySegment outValue) {
		try {
			return (int) getI.invokeExact(parameters, name, outValue);
		} catch (Throwable failure) {
			throw new IllegalStateException("NGX GetI failed", failure);
		}
	}

	private MethodHandle downcall(String symbol, FunctionDescriptor descriptor) {
		return LINKER.downcallHandle(symbols.findOrThrow(symbol), descriptor);
	}

	private static MethodHandle downcall(MemorySegment target, FunctionDescriptor descriptor) {
		return LINKER.downcallHandle(target, descriptor);
	}
}
