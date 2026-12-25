import argparse
import hashlib
import http.client
import json
import re
import statistics
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / ".local" / "checks"
VOLT = ROOT / "VOLT"


def fingerprint():
    digest = hashlib.sha256()
    for folder in ("src", "VOLT/shaders"):
        for path in sorted((ROOT / folder).rglob("*")):
            if path.is_file():
                digest.update(path.relative_to(ROOT).as_posix().encode() + b"\0")
                digest.update(hashlib.sha256(path.read_bytes()).digest())
    for name in ("build.gradle", "gradle/frame-uniforms.gradle", "settings.gradle", "gradle.properties",
                 "VOLT/pack.json", "VOLT/options.glsl", "VOLT/build.py"):
        path = ROOT / name
        if path.is_file():
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()[:16]


def stamp():
    return datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")


def status():
    revision = fingerprint()
    print("Source", revision)
    for folder in (ROOT, VOLT):
        if not (folder / ".git").exists():
            continue
        lines = subprocess.check_output(["git", "status", "--short"], cwd=folder, encoding="utf-8").splitlines()
        print(folder.name, len(lines), "changes", " ".join(line[3:].split("/")[-1] for line in lines[:7])[:160])
    for kind in ("builtin", "volt", "gi", "rr", "motion"):
        path = OUT / (kind + ".json")
        if path.exists():
            result = json.loads(path.read_text(encoding="utf-8"))
            match = "same source" if result["source"] == revision else "STALE"
            print(kind, match, result["summary"][:180])


def save(kind, source, summary, **details):
    OUT.mkdir(parents=True, exist_ok=True)
    data = dict(source=source, summary=summary, utc=stamp(), **details)
    (OUT / (kind + ".json")).write_text(json.dumps(data, indent=2), encoding="utf-8")
    print(kind, summary)


def check_trace_bindings():
    java = ROOT / "src/main/java/dev/pathtracer/core/render/TraceBinding.java"
    shaders = ROOT / "src/main/resources/assets/pathtracer/shaders/pt"
    kinds = {
        "accelerationStructureEXT": "ACCELERATION_STRUCTURE_KHR",
        "image2D": "STORAGE_IMAGE",
        "sampler2D": "COMBINED_IMAGE_SAMPLER",
        "sampler3D": "COMBINED_IMAGE_SAMPLER",
        "PtFrameUBO": "UNIFORM_BUFFER",
    }
    declarations = re.findall(r"\b[A-Z_]+\((\d+),\s*VK_DESCRIPTOR_TYPE_(\w+)", java.read_text(encoding="utf-8"))
    expected = sorted((int(slot), kind) for slot, kind in declarations)
    actual = []
    for path in (shaders / "api.glsl", shaders / "core/bindings.glsl"):
        source = path.read_text(encoding="utf-8")
        for layout, kind in re.findall(r"layout\(([^)]*)\)\s+uniform\s+(?:(?:readonly|writeonly)\s+)?(\w+)", source):
            binding = re.search(r"\bbinding\s*=\s*(\d+)", layout)
            if not binding or not re.search(r"\bset\s*=\s*0\b", layout):
                raise ValueError(f"Expected a binding in descriptor set zero for {kind}")
            actual.append((int(binding[1]), kinds[kind]))
    if not expected or len({slot for slot, _ in expected}) != len(expected) or expected != sorted(actual):
        raise ValueError(f"Trace descriptor mismatch, Java {expected}, GLSL {sorted(actual)}")


def check_trace_layout():
    check_trace_bindings()
    java = ROOT / "src/main/java/dev/pathtracer/core/render/TraceLayout.java"
    glsl = ROOT / "src/main/resources/assets/pathtracer/shaders/pt/core/constants.glsl"
    expected = {}
    for name, value in re.findall(r"\b([A-Z][A-Z_0-9]*)\s*=\s*(\d+)\b", java.read_text(encoding="utf-8")):
        expected[name if name.startswith("FRAME_") else "PASS_" + name] = int(value)
    actual = {name: int(value) for name, value in re.findall(
        r"const\s+u?int\s+(\w+)\s*=\s*(\d+)u?;", glsl.read_text(encoding="utf-8"))}
    if expected != actual:
        mismatch = sorted(expected.items() ^ actual.items())
        raise ValueError(f"TraceLayout.java and constants.glsl disagree: {mismatch}")
    passes = sorted(v for k, v in expected.items() if k.startswith("PASS_"))
    if passes != list(range(len(passes))) or expected.get("PASS_RR_CACHE_MISSES") != len(passes) - 1:
        raise ValueError("Trace passes must be contiguous and end with RR_CACHE_MISSES")
    used = 63 << 6
    for name, value in expected.items():
        if name.startswith("FRAME_"):
            if not value or value & (value - 1) or value & used:
                raise ValueError(f"Invalid or overlapping frame flag {name}")
            used |= value


def check(kind):
    check_trace_layout()
    source = fingerprint()
    OUT.mkdir(parents=True, exist_ok=True)
    log = OUT / (stamp() + "-" + kind + ".log")
    gradle = [str(ROOT / ("gradlew.bat" if sys.platform == "win32" else "gradlew")), "--offline", "--console=plain"]
    jobs = [gradle + ["build", "packCheck"]]
    if kind == "volt":
        version = json.loads((VOLT / "pack.json").read_text(encoding="utf-8"))["version"]
        package = VOLT / "dist" / f"VOLT-{version}.zip"
        jobs = [[sys.executable, "VOLT/build.py"], gradle + ["packCheck", f'--args="{package.as_posix()}"']]
    with log.open("wb") as stream:
        for command in jobs:
            code = subprocess.run(command, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT).returncode
            if code:
                break
    lines = log.read_text(encoding="utf-8", errors="replace").splitlines()
    result = next((line for line in lines if "OK: pack" in line), "")
    passed = not code and result and source == fingerprint()
    save(kind, source, result if passed else "FAILED", log=log.name)
    if not passed:
        errors = [line for line in lines if re.search(r"error:|failed|exception|what went wrong|could not", line, re.I)]
        for line in (errors or lines[-5:])[:5]:
            print(line[:200])
        raise SystemExit(f"See {log.relative_to(ROOT)}")


def metrics(paths):
    import cv2
    import numpy as np
    if len(paths) < 2:
        raise ValueError("At least two frames required")
    mean = variance = None
    frame_means = []
    for i, path in enumerate(paths, 1):
        if not path.is_file():
            raise ValueError(f"Missing frame {path.name}")
        image = cv2.imread(str(path), cv2.IMREAD_GRAYSCALE)
        if image is None:
            raise ValueError(f"Unreadable frame {path.name}")
        if mean is None:
            mean = np.zeros_like(image, dtype=np.float64)
            variance = np.zeros_like(mean)
        if image.shape != mean.shape:
            raise ValueError("Resolution changed")
        frame_means.append(image.mean())
        delta = image - mean
        mean += delta / i
        variance += delta * (image - mean)
    sigma = np.sqrt(np.maximum(variance / len(paths), 0))
    shadow = (mean > 5) & (mean < 45)
    return dict(frames=len(paths), size=list(mean.shape[::-1]), mean=round(float(mean.mean()), 3),
                frame_mean_sigma=round(float(np.std(frame_means)), 5),
                sigma=round(float(sigma.mean()), 3), dark=round(float(sigma[shadow].mean()), 3) if shadow.any() else None)


def frames(folder, prefix, count):
    if count < 2 or count > 128:
        raise ValueError("Use 2 to 128 consecutive frames")
    return metrics([folder / f"{prefix}-{i}.png" for i in range(count)])


def bridge(profile):
    endpoint = json.loads((profile / "agent-bridge/endpoint.json").read_text(encoding="utf-8"))

    def call(tool, **params):
        timeout = 125 if tool == "camera_path" else 30
        conn = http.client.HTTPConnection("127.0.0.1", int(endpoint["port"]), timeout=timeout)
        try:
            conn.request("POST", "/api/" + tool, json.dumps(params),
                         {"Authorization": "Bearer " + endpoint["token"], "Content-Type": "application/json"})
            response = conn.getresponse()
            if response.status != 200:
                raise RuntimeError(f"{tool} HTTP {response.status}")
            value = json.load(response)
            if not value["ok"]:
                raise RuntimeError(f"{tool} failed")
            return value["result"]
        finally:
            conn.close()
    return call


def benchmark(profile):
    import cv2
    import numpy
    source = fingerprint()
    call = bridge(profile)
    tag = stamp()
    settings = ("pack", "denoiser", "diffuse_rays", "diffuse_bounces", "half_res_rr_gi", "ray_reconstruction", "hdr_active",
                "world_gi_cache", "sample_gi_lights", "specular_gi", "underwater")

    def snapshot():
        state = call("pt_status")
        if not (state.get("active") and state["diffuse_gi"] and state["gi_denoise"]) or state.get("pack_error"):
            raise RuntimeError("Requires active tracer, diffuse GI and denoising")
        player = call("get_player")
        scene = {key: player[key] for key in ("dimension", "x", "eye_y", "z", "yaw", "pitch")}
        scene.update({key: state[key] for key in settings})
        scene["resolution"] = state["timing"]["resolution"]
        scene["chunks"] = call("get_options")["effective_render_distance"]
        return state["restir_gi"], scene

    original, scene = snapshot()
    results = {}
    try:
        for enabled in (False, True):
            mode = "on" if enabled else "off"
            prefix = f"gi-{tag}-{mode}"
            call("pt_set_restir_gi", enabled=enabled)
            time.sleep(4)
            rows = []
            for _ in range(12):
                state = call("pt_status")
                timing = state["timing"]
                if state["restir_gi"] != enabled or timing["fps"] <= 0:
                    raise RuntimeError("Mode or FPS invalid")
                rows.append({**timing.get("gpu_pass_ms", {}), **{k: timing[k] for k in ("fps", "frame_ms_avg", "gpu_trace_ms")}})
                time.sleep(.25)
            for i in range(8):
                call("screenshot", name=f"{prefix}-{i}", max_width=0, hud=False)
                time.sleep(.12)
            result = frames(profile / "agent-bridge/screenshots", prefix, 8)
            if snapshot() != (enabled, scene) or "x".join(map(str, result["size"])) != scene["resolution"]:
                raise RuntimeError("Scene, resolution or settings changed during comparison")
            result.update({k: round(statistics.median(row[k] for row in rows), 3) for k in rows[0]})
            results[mode] = result
    finally:
        call("pt_set_restir_gi", enabled=original)
    if source != fingerprint():
        raise RuntimeError("Source changed during comparison")
    summary = " / ".join(f"{key} {r['fps']} fps {r['gpu_trace_ms']} ms sigma={r['sigma']} dark={r['dark']} "
                         f"frame_mean_sigma={r['frame_mean_sigma']}"
                         for key, r in results.items())
    save("gi", source, summary, scene=scene, results=results, capture=tag)


def compare_rr(profile):
    call = bridge(profile)
    source = fingerprint()
    initial = call("pt_status")
    if not (initial["ray_reconstruction"] and initial["diffuse_gi"]) or initial["rr_profile_mask"]:
        raise RuntimeError("Enable NVIDIA RR and diffuse GI, clear the diagnostic mask")

    def scene():
        state = call("pt_status")
        player = call("get_player")
        return {**{k: player[k] for k in ("dimension", "x", "eye_y", "z", "yaw", "pitch")},
                **{k: state[k] for k in ("pack", "diffuse_bounces", "restir_gi", "sample_gi_lights",
                                         "specular_gi", "hdr_active", "ray_reconstruction", "diffuse_gi", "rr_profile_mask")},
                "chunks": call("get_options")["effective_render_distance"],
                "resolution": state["timing"]["resolution"]}

    settings = scene()
    results = {}
    try:
        for half in (False, True):
            call("pt_set_half_res_rr_gi", enabled=half)
            time.sleep(5)
            if scene() != settings or call("pt_status")["half_res_rr_gi"] != half:
                raise RuntimeError("Unexpected scene or RR mode")
            call("pt_frame_benchmark", action="start")
            start = time.monotonic()
            try:
                time.sleep(30)
            finally:
                result = call("pt_frame_benchmark", action="finish")
            elapsed = time.monotonic() - start
            if not result.get("frames") or scene() != settings or call("pt_status")["half_res_rr_gi"] != half:
                raise RuntimeError("Invalid benchmark or scene changed")
            results["half" if half else "full"] = dict(result, fps=round(result["frames"] / elapsed, 2), seconds=elapsed)
    finally:
        call("pt_set_half_res_rr_gi", enabled=initial["half_res_rr_gi"])
    if source != fingerprint():
        raise RuntimeError("Source changed during comparison")
    summary = " / ".join(f"{mode} {r['fps']} fps p99 {r['p99_ms']} ms" for mode, r in results.items())
    save("rr", source, summary, scene=settings, results=results)


def motion(profile):
    call = bridge(profile)
    source = fingerprint()
    player = call("get_player")
    if not player["flying"]:
        raise RuntimeError("Start in flight with teleport commands enabled")
    origin = {k: player[k] for k in ("x", "y", "z", "yaw", "pitch")}
    route = dict(dx=1.4, yaw=18, pitch=4, frames=1200, capture=False)

    def settings():
        state = call("pt_status")
        return {**{k: state[k] for k in ("pack", "diffuse_bounces", "restir_gi", "sample_gi_lights",
                                         "world_gi_cache", "specular_gi", "hdr_active", "ray_reconstruction",
                                         "diffuse_gi", "rr_profile_mask", "half_res_rr_gi")},
                "chunks": call("get_options")["effective_render_distance"],
                "resolution": state["timing"]["resolution"]}

    initial = settings()
    if not initial["ray_reconstruction"] or not initial["diffuse_gi"] or initial["half_res_rr_gi"] or initial["rr_profile_mask"]:
        raise RuntimeError("Enable native RR with diffuse GI and clear the diagnostic mask")
    results = []
    for _ in range(3):
        time.sleep(4)
        call("pt_frame_benchmark", action="start")
        try:
            start = time.monotonic()
            path = call("camera_path", **route)
        finally:
            try:
                result = call("pt_frame_benchmark", action="finish")
                elapsed = time.monotonic() - start
            finally:
                call("set_camera", **origin, fly=True)
        if path["captures"] or result["frames"] < route["frames"] or settings() != initial:
            raise RuntimeError(f"Motion benchmark counted {result['frames']} frames, {len(path['captures'])} captures, "
                               f"settings changed={settings() != initial}")
        results.append(dict(result, fps=round(result["frames"] / elapsed, 2), seconds=elapsed))
    if source != fingerprint():
        raise RuntimeError("Source changed during motion benchmark")
    summary = " / ".join(f"{r['fps']} fps p99 {r['p99_ms']} ms" for r in results)
    save("motion", source, summary, origin=origin, route=route, scene=initial, results=results)


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("status")
    commands.add_parser("check").add_argument("target", choices=["builtin", "volt", "all"])
    compare = commands.add_parser("frames")
    compare.add_argument("folder", type=Path)
    compare.add_argument("prefix", nargs="+")
    compare.add_argument("--count", type=int, default=8)
    commands.add_parser("gi").add_argument("profile", type=Path)
    commands.add_parser("rr").add_argument("profile", type=Path)
    commands.add_parser("motion").add_argument("profile", type=Path)
    args = parser.parse_args()
    if args.action == "status":
        status()
    elif args.action == "frames":
        for prefix in args.prefix:
            print(prefix, json.dumps(frames(args.folder, prefix, args.count)))
    elif args.action in ("gi", "rr", "motion"):
        profile = args.profile.resolve()
        if not profile.is_relative_to((ROOT / "build").resolve()):
            raise ValueError("Use a test profile below build/")
        if args.action == "motion":
            motion(profile)
        elif args.action == "rr":
            compare_rr(profile)
        else:
            benchmark(profile)
    else:
        for kind in (["builtin", "volt"] if args.target == "all" else [args.target]):
            check(kind)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, KeyError, ImportError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error)[:250])
