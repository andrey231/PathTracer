import argparse
import json
import time
from pathlib import Path
from statistics import median

from workflow import bridge, fingerprint, stamp


def profile_rr(profile, cache=False, misses=False):
    call = bridge(profile)
    state = call("pt_status")
    keys = ("pack", "diffuse_gi", "diffuse_bounces", "specular_gi", "sample_gi_lights", "restir_gi",
            "half_res_rr_gi", "ray_reconstruction", "hdr_active", "world_gi_cache")

    def scene(status):
        player = call("get_player")
        return {**{k: status[k] for k in keys},
                **{k: player[k] for k in ("dimension", "x", "eye_y", "z", "yaw", "pitch")},
                "chunks": call("get_options")["effective_render_distance"],
                "resolution": status["timing"]["resolution"]}

    def check(status, mask):
        if not status["active"] or status.get("pack_error") or status["rr_profile_mask"] != mask:
            raise RuntimeError("Profiling mode changed or pack unavailable")

    check(state, 0)
    if cache:
        if not state["ray_reconstruction"] or not state["world_gi_cache"] or state["half_res_rr_gi"]:
            raise RuntimeError("Enable native RR with the world GI cache")
        settings = scene(state)
        source = fingerprint()
        names = ("rr_train", "rr_merge", "rr_input", "rr_misses", "diffuse_or_rr_inputs")
        rows = []
        for _ in range(100):
            status = call("pt_status")
            check(status, 0)
            timing = status["timing"]
            passes = timing.get("gpu_pass_ms", {})
            fraction = timing.get("rr_queue_fraction", -1)
            if not 0 <= fraction <= 1 or any(passes.get(name, 0) <= 0 for name in names):
                raise RuntimeError("Missing or invalid cache data. Enable profilePasses and warm up the scene.")
            rows.append({**{name: passes[name] for name in names}, "queue_percent": 100 * fraction})
            time.sleep(0.15)
        if settings != scene(call("pt_status")) or source != fingerprint():
            raise RuntimeError("Scene or source changed during comparison")
        results = {name: round(median(row[name] for row in rows), 4) for name in rows[0]}
        target = Path("build") / ("rr-cache-" + stamp() + ".json")
        target.write_text(json.dumps(dict(scene=settings, source=source, medians=results, samples=rows), indent=2))
        print(target, results)
        return
    if not (state["ray_reconstruction"] and state["diffuse_gi"] and state["specular_gi"]
            and state["diffuse_bounces"] == 2):
        raise RuntimeError("Enable RR, two diffuse bounces and specular GI")
    settings = scene(state)
    source = fingerprint()
    rows = []
    tests = {0: "full", 1: "no_grid", 2: "no_block_shadows", 4: "no_sun_moon",
             8: "one_bounce", 16: "no_specular", 32: "no_diffuse", 48: "neither", 9: "one_no_grid"}
    order = [0, 1, 2, 4, 0, 8, 9, 16, 32, 48, 0]
    metric = "diffuse_or_rr_inputs"
    if misses:
        if not state["world_gi_cache"] or state["half_res_rr_gi"]:
            raise RuntimeError("Enable native RR with the world GI cache")
        metric = "rr_misses"
        tests = {0: "full", 65: "no_grid", 66: "no_block_shadows", 72: "one_bounce"}
        order = [0, 65, 66, 72, 0]
    try:
        for mask in order + order[-2::-1]:
            call("pt_profile_rr", mask=mask)
            time.sleep(2 if misses else 1.5)
            samples = []
            for _ in range(25 if misses else 9):
                status = call("pt_status")
                check(status, mask)
                timing = status["timing"]
                samples.append(timing["gpu_pass_ms"][metric])
                time.sleep(0.13)
            if settings != scene(status) or min(samples) <= 0:
                raise RuntimeError("Scene changed or invalid GPU timings")
            rows.append(dict(mask=mask, metric=metric, samples=samples))
            print(tests[mask], round(median(samples), 3), flush=True)
    finally:
        call("pt_profile_rr", mask=0)
    if source != fingerprint():
        raise RuntimeError("Source changed during comparison")
    results = {label: round(median(median(r["samples"]) for r in rows if r["mask"] == mask), 3)
               for mask, label in tests.items()}
    target = Path("build") / ("rr-profile-" + stamp() + ".json")
    target.write_text(json.dumps(dict(scene=settings, source=source, ms=results, runs=rows), indent=2))
    print(target, results)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("profile", type=Path)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--cache", action="store_true")
    modes.add_argument("--misses", action="store_true")
    args = parser.parse_args()
    profile_rr(args.profile, args.cache, args.misses)
