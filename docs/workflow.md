# Local verification

For live tests, install the separately built Agent Bridge JAR in the test profile’s `mods` directory. The regular client does not load it automatically.

Run from the project root using Python 3.10+. Build checks require the Gradle cache. Image commands also need NumPy and OpenCV. Use `python tools/test_workflow.py` for helper tests.

| Command | Scope |
|---|---|
| `python tools/workflow.py status` | Working trees, source fingerprint and latest local summaries |
| `python tools/workflow.py check builtin` | Offline Gradle build and built-in shader compilation |
| `python tools/workflow.py check volt` | Build VOLT ZIP and compile that archive |
| `python tools/workflow.py check all` | Both checks, stopping on failure |
| `python tools/workflow.py frames FOLDER PREFIX_A PREFIX_B --count 8` | Compare existing numbered PNGs starting at `PREFIX_A-0.png` |
| `python tools/workflow.py gi build/cave-profile` | Live ReSTIR GI off/on pair on a running, stationary test client |

Each shader check compares pass IDs and frame flags in `core/render/TraceLayout.java` and `shaders/pt/core/constants.glsl`. Keep pass IDs contiguous, starting at zero. Bits 6 through 11 are reserved for the profiling mask.

The same check compares descriptor binding numbers and Vulkan types in `core/render/TraceBinding.java` with the declarations in `shaders/pt/api.glsl` and `shaders/pt/core/bindings.glsl`. Update both sides when adding a resource. The renderer derives descriptor pool sizes from the Java declarations.

Frame uniforms use the scalar-layout `PtFrameUBO` declaration in `shaders/pt/api.glsl`. The Gradle task `generateFrameUniforms` generates Java setters under `build/generated/sources/frameUniforms/java` before compilation. Keep one field per line. Unsupported field types fail generation. Add the field value to `FrameUniformWriter`, `FrameHistory` or the buffer bindings in `TraceRenderer`. Both `packCheck` runs verify the generated offsets against the compiled SPIR-V member decorations. Keep shader debug names enabled for this check.

The compute entry point in `shaders/core/trace.comp` includes the internal modules under `shaders/pt/core/` in dependency order. The `pt/` prefix resolves from the mod classpath. Pack includes such as `shaders/atmosphere/fog.glsl` resolve from the root of the pack. The development source watcher follows the same include graph as the compiler.

Full build logs and last JSON reports stay in ignored `.local/checks/` across Gradle clean. The source fingerprint covers mod sources, build scripts and VOLT shader inputs. It cannot certify the running client, installed ZIP, driver or world. Check the loaded versions before reusing a result. A successful build does not install or publish artifacts. The local VOLT destination is `run/shaderpacks/pathtracer/`.

## Live comparison

Use an isolated developer client with Agent Bridge under `build/`. Load a copy of the world, set the camera, let chunks settle and hold lighting and resolution fixed. Use `-Ppathtracer.profilePasses=true` to include individual pass times. Enable diffuse GI and choose one denoiser. The helper does not launch Minecraft, move the camera or change the world. It temporarily changes the test profile's GI toggle, restores it in a finally block and saves eight screenshots per mode. A process kill can interrupt restoration. Run once per denoiser.

Each mode warms up for four seconds. The helper takes medians of 12 timing samples before capture. The report includes camera, render distance, settings, capture prefix and GPU timings. Screenshots remain in the profile's `agent-bridge/screenshots/`. Sigma is the mean per-pixel population standard deviation of grayscale intensity over time on a 0вЂ“255 scale. Dark uses pixels whose mean is strictly between 5 and 45. Frame_mean_sigma measures the population standard deviation of the frame averages, revealing changes in overall brightness. Animation contributes to all three values. These are game captures, not measurements of the final HDR window. Inspect representative images for ghosting, lighting bias and motion artifacts.

## RR frame rate

Run `python tools/workflow.py rr build/cave-profile` with Agent Bridge, a fixed camera, NVIDIA RR and diffuse GI active. The tool measures full and half-resolution diffuse sampling for 30 seconds each after a five-second warmup. It leaves simulation and ReSTIR GI unchanged and restores the original sampling setting. The report in `.local/checks/rr.json` includes the scene, average FPS from the frame counter, the 99th percentile of frame times and the worst frame. The timing interval includes the final bridge call.

## Native RR camera motion

Keep test clients silent. Before launching the isolated client, check that `build/cave-profile/options.txt` contains `soundCategory_master:0.0`. Leave the normal game profile and system volume unchanged.

Run `python tools/workflow.py motion build/cave-profile` with the current Agent Bridge, a flying player, teleport permissions and full-resolution diffuse GI with NVIDIA RR. The test starts from the current position. It moves 1.4 blocks along X and turns 18 degrees in yaw and 4 degrees in pitch over 1,200 rendered frames. Three runs each warm up for four seconds. The helper restores the starting camera between runs and on errors. It leaves the simulation state unchanged.

The bridge option `capture=false` skips all PNG captures. The helper rejects runs with unexpected captures, too few frames or changed render settings. Compare `.local/checks/motion.json` reports with the same starting coordinates, scene settings and simulation state. FPS includes bridge overhead. The report also includes p99 and the slowest frames. The camera moves per frame, so elapsed time varies with GPU load.

## Native RR cache profiling

Run `python tools/profile_rr.py build/cave-profile --cache` after warming up a stationary scene with profilePasses, native RR and the world GI cache enabled. This mode leaves lighting unchanged. The JSON report in build/rr-cache-*.json holds 100 samples and their medians. rr_train, rr_merge, rr_input and rr_misses are smoothed GPU timestamp intervals in milliseconds for passes 13, 4, 14 and 15. Treat very short intervals as timing estimates. The parent diffuse_or_rr_inputs includes those passes. Do not sum it with them.

queue_percent is the deferred ray count divided by the full image pixel count times 100. It is not a cache miss probability per lookup. The profiler reads the counter on frame slot reuse and exposes the fraction as timing.rr_queue_fraction. Leaving the RR cache path invalidates all pending queue samples. After reactivation, wait for a frame slot to be reused before expecting the fraction and four RR timings. With pass profiling disabled, both timing.gpu_pass_ms and timing.rr_queue_fraction are absent. Profiling adds timestamps and a four-byte transfer. Measure release FPS separately.

## RR input cost

Run `python tools/profile_rr.py build/cave-profile --misses` to measure pass 15 with the native RR cache active. Use the same fixed scene and profiling client as below. Mask bit 64 limits the diagnostic overrides to deferred shading. Masks 65, 66 and 72 bypass the light grid, local shadows and second bounce respectively. Each variant changes the image. Compare each against mask zero independently because their costs overlap. The script resets the mask on exit.

Start the isolated client with Agent Bridge and `-Ppathtracer.profilePasses=true`. Select NVIDIA RR, diffuse GI, two bounces and specular GI. Keep the camera and lighting fixed. Run `python tools/profile_rr.py build/cave-profile`. The report under `build/rr-profile-*.json` records the scene, source fingerprint and GPU samples in milliseconds.

The script temporarily disables work inside the RR input dispatch. It tests each configuration in both orders with interleaved full passes. Compare the full time with each variant independently. Savings overlap because the second bounce also evaluates local lights. The grid test skips static lighting and its emitter suppression. The shadow test bypasses block-light visibility, including dynamic lights that use the same evaluator. These diagnostic frames change lighting and are unsuitable for quality comparisons. The tool restores mask zero on normal exit or a Python exception. After a forced stop, restart the client or call `pt_profile_rr` with `mask=0`.

## Cave reference

Historical intermediate build only, RTX 5090. The comparison used separate runs. Each series has eight frames.

| Series | FPS | Sigma |
|---|---:|---:|
| cave-rrOff | 80 | 1.080 |
| cave-rrMix | 71 | 1.212 |
| cave-builtOff | 78 | 0.682 |
| cave-builtMix | 52.5 | 0.461 |

If the test profile still exists, reproduce the image metrics with `python tools/workflow.py frames build/cave-profile/agent-bridge/screenshots cave-rrOff cave-rrMix cave-builtOff cave-builtMix`. The later RR radius experiment lacks a complete capture series.
