# Path Tracer

Client-side Fabric mod for Minecraft Java Edition 26.3. The renderer uses Vulkan ray queries for primary visibility, shadows, diffuse global illumination and reflections.

## Requirements

| Component | Tested configuration |
| --- | --- |
| Platform | Windows x64 |
| Minecraft | Java Edition 26.3, Vulkan backend |
| Java | JDK 25 |
| Fabric | Loader 0.20.1, Fabric API 0.168.0+26.3 |
| GPU | NVIDIA GeForce RTX 5090 |

The renderer requires an NVIDIA GPU with Vulkan acceleration structure and ray query support. Installing Iris disables tracing. HDR output requires an scRGB-capable display configuration.

## Installation

1. Install Fabric Loader and Fabric API for Minecraft 26.3.
2. Place the Path Tracer JAR in the client profile's `mods/` directory.
3. Select Vulkan as the graphics backend or pass `--graphicsBackend vulkan` as a game argument.
4. Start the client. Initial resource loading includes shader compilation and GPU resource allocation.

The mod includes a default shader pack. To install [VOLT](https://github.com/andrey231/VOLT) or another Pack API v1 implementation, place its ZIP or directory in `shaderpacks/pathtracer/`. Select the pack under **Options → Shader Packs** and confirm with **Done**.

| Control | Function |
| --- | --- |
| F7 | Toggle tracing while retaining scene data |
| F8 | Recompile the active shader pack |
| Video Settings | Configure HDR, denoising, reflections, diffuse ray count and bounce count |
| Shader Settings | Edit the active pack's material, lighting and output parameters |

Settings are stored in `config/pathtracer.json`. The `pack` field accepts `builtin` or a pack filename. The `shaderPackOptions` map stores overrides by pack ID.

## Build and verification

Run the following commands from the repository root with JDK 25. Minecraft supplies LWJGL 3.4.3, including Vulkan, VMA and shaderc.

```powershell
.\gradlew.bat build
.\gradlew.bat vkProbe
.\gradlew.bat packCheck
.\gradlew.bat runClient
```

The client JAR is written to `build/libs/`. The VOLT submodule is optional for a mod-only build. To build both artifacts and generate SHA-256 checksums in `build/public/`, install Python 3 and run the following commands.

```powershell
git submodule update --init --recursive
python tools/release.py
```

## Renderer

- **Geometry.** Worker threads tessellate 16 × 16 × 16 block sections. Each section has a compacted bottom-level acceleration structure (BLAS). Dynamic geometry includes entities, block entities, items, text and particles. The renderer rebuilds the top-level acceleration structure each frame.
- **Lighting.** A spatial grid indexes block emitters. The shader evaluates up to 64 candidates per pixel. Diffuse and specular paths use separate buffers. Water, glass and weather have dedicated shading paths.
- **Materials.** LabPBR 1.3 normal and specular maps use the `_n` and `_s` suffixes. Resource reloads rebuild the corresponding atlases. Missing maps use neutral defaults.
- **Denoising.** Available modes are Off, Built-in and NVIDIA. On Windows x64, [Ray Reconstruction](tools/ngx/README.md) loads NGX components from the installed driver through the Java Foreign Function and Memory API. Initialization failure selects the built-in denoiser.
- **Output.** The default pack uses ACES 2.0 transforms for SDR and HDR. [The LUT generator](tools/bake_aces_lut.py) uses OpenColorIO 2.5.1 and NumPy. HDR uses a 1,000-nit transform and scRGB presentation. The renderer falls back to SDR if scRGB is unavailable.

## Pack API v1

The compiler resolves GLSL includes in Java and inserts five modules from `pack.json` into the compute shader. See the [default manifest](src/main/resources/assets/pathtracer/shaderpacks/default/pack.json), [frame and material types](src/main/resources/assets/pathtracer/shaders/pt/api.glsl) and [LabPBR decoder](src/main/resources/assets/pathtracer/shaders/pt/labpbr.glsl).

| Module | Functions |
| --- | --- |
| `material` | `PtSurface pt_material(PtMaterialInput m)` |
| `brdf` | `vec3 pt_brdf(PtSurface s, vec3 ng, vec3 wi, vec3 wo)` returns the BRDF multiplied by the incident cosine |
| `sky` | `vec3 pt_sky(vec3 dir)`, `vec3 pt_cloud(vec3 n, vec3 color)`, `vec3 pt_sun_irradiance()`, `vec3 pt_moon_irradiance()` |
| `lights` | `vec3 pt_block_light(vec3 color, float level, float dist)` |
| `tonemap` | `vec3 pt_tonemap(vec3 hdr)` |

Set `"options_file": "options.glsl"` in the manifest to expose [shader options](src/main/resources/assets/pathtracer/shaderpacks/default/options.glsl).

```glsl
// @group Image
#define PT_TONE_MAPPING true // [false true] Tone mapping | Uses the pack's tone mapping.
#define EXPOSURE 1.0 // [0.05..8.0] Exposure | Adjusts brightness before tone mapping.
#define QUALITY 2 // [1 2 4] Quality
```

Boolean pairs create toggles, numeric ranges create sliders and lists create cycling selectors. A vertical bar separates the label from the tooltip. The compiler injects selected values as global macros and converts booleans to 0 or 1. The legacy manifest field `options` is also supported.

- `PT_SKY_LIGHT_PERCENT` scales diffuse sky lighting. The default is 200.
- `PT_TONE_MAPPING` enables the pack's output transform by default. The helper `pt_aces2_srgb` converts linear Rec.709 to encoded sRGB.
- Define `PT_BLOCK_LIGHT_BOUNDED_RANGE` only if `pt_block_light` returns zero for distances greater than or equal to `level + 1`. This allows early distance culling.

## Development

The development client loads [Agent Bridge](agent-bridge/README.md) and reloads modified shaders automatically. The release JAR excludes the bridge and its probes.

| Gradle argument for `runClient` | Function |
| --- | --- |
| `"-Ppathtracer.world=New World"` | Open a local save |
| `-Ppathtracer.validation=true` | Enable Vulkan validation layers from the Vulkan SDK |
| `-Ppathtracer.gpuav=true` | Enable GPU-assisted validation |
| `-Ppathtracer.profilePasses=true` | Report GPU timings through `pt_status.timing.gpu_pass_ms` |
| `-Ppathtracer.debug=nocompact` | Disable BLAS compaction for memory comparisons |
| `-Ppathtracer.debug=checktlas` | Check TLAS consistency |
| `-Ppathtracer.zgc=true` | Use ZGC |

Use `gradlew.bat genSources` for IDE sources. To compare the in-game screenshot with the presented Windows client area, install Pillow 11.2.1 or later and windows-capture 2.0.1 or later for background Vulkan capture.

```powershell
python tools/capture_minecraft_window.py run/agent-bridge/endpoint.json build/minecraft-window.png
```
