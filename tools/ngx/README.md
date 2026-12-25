# NVIDIA DLSS Ray Reconstruction on Vulkan

The mod calls NGX from Java through Project Panama (`java.lang.foreign`): see
`src/main/java/dev/pathtracer/core/render/Ngx.java` and `NgxRayReconstruction.java`.
NGXCore (`_nvngx.dll`) and the ray reconstruction model (`ngx-builtins/nvngx_dlssd.dll`)
are taken from the installed NVIDIA driver, so the mod bundles no NVIDIA binary and the
player downloads nothing beyond the mod. Install the mod JAR as usual with Fabric and its
declared dependencies. Select **NVIDIA** under **Denoiser** in Video Settings when the
driver provides NGX. If NGX fails to initialise, the renderer uses the built-in denoiser
and records the cause in the log.

## DLSS Super Resolution

The unified DLSS-D feature performs reconstruction and upscaling in one evaluation.
The `dlss` configuration values are `DLAA` (default), `QUALITY`, `BALANCED` and
`PERFORMANCE`. The renderer traces 100%, 66.7%, 58% or 50% of each output dimension,
respectively. Scaled modes use Halton jitter and pixel-space motion vectors without jitter.
A primary ray samples the input pixel center plus the Halton offset. This moves the
projected scene by the opposite amount, so the NGX jitter parameters receive the
negative of that offset on both axes. Both offsets use input pixels. The motion
vector is the previous unjittered projection minus the current sample position.
Light changes invalidate lighting history independently of camera motion.
Specular hit distances are paired with the camera-relative world-to-view and
view-to-clip transforms. JOML column-major storage for column vectors matches
the row-major transpose needed for row vectors.

Tone mapping and presentation run at output resolution. The built-in denoiser and
direct-only rendering always use native resolution.

## Optional diagnostics in this folder

The native bridge and probe are no longer required by the mod. They stay useful when
comparing the Java call sequence against the SDK shim.

```powershell
cmake -S tools/ngx -B build/ngx-native -A x64 -DNGX_SDK_ROOT=C:/path/to/DLSS
cmake --build build/ngx-native --config Release
```

`rr_abi_probe.cpp` documents the two facts the public headers do not state. Build it with
`/FAcs` and read the listing:

- `NVSDK_NGX_Parameter` is an object whose first member is a table of function pointers;
  the accessors are slots of that table (`SetVoidPointer` 0x00, `SetI` 0x18, `SetUI` 0x20,
  `SetF` 0x30, `GetI` 0x58), not exported symbols.
- The Java binding uses the driver export `NVSDK_NGX_VULKAN_Init_ProjectID_Ext`.
  Its last arguments are SDK version and feature info, in that order.

The console probe creates and submits an NGX feature on its own Vulkan device without
opening a game window.

```powershell
.\build\ngx-native\Release\rr_probe.exe build/ngx-runtime $env:PATHTRACER_NGX_MODEL_DIR
```

Use the NVIDIA SDK under its [license](https://github.com/NVIDIA/DLSS/blob/main/LICENSE.txt).
