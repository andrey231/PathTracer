import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import workflow
import profile_rr


class WorkflowTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def test_trace_layout(self):
        workflow.check_trace_layout()

    def test_descriptor_type_mismatch(self):
        original = Path.read_text

        def read(path, *args, **kwargs):
            text = original(path, *args, **kwargs)
            if path.name == "bindings.glsl":
                return text.replace("image2D pt_output", "sampler2D pt_output")
            return text

        with patch.object(Path, "read_text", read), self.assertRaisesRegex(ValueError, "descriptor mismatch"):
            workflow.check_trace_bindings()

    def test_metrics_and_missing_frame(self):
        import cv2
        import numpy as np
        for i, level in enumerate((10, 14)):
            self.assertTrue(cv2.imwrite(str(self.root / f"x-{i}.png"), np.full((2, 4), level, np.uint8)))
        result = workflow.frames(self.root, "x", 2)
        self.assertEqual((result["mean"], result["sigma"], result["dark"]), (12, 2, 2))
        self.assertEqual(result["frame_mean_sigma"], 2)
        with self.assertRaises(ValueError):
            workflow.frames(self.root, "x", 3)

    def test_stale(self):
        with patch.object(workflow, "ROOT", self.root), patch.object(workflow, "VOLT", self.root), \
                patch.object(workflow, "OUT", self.root), contextlib.redirect_stdout(io.StringIO()) as output:
            workflow.save("volt", workflow.fingerprint(), "test")
            (self.root / "build.gradle").write_text("changed")
            workflow.status()
            self.assertIn("STALE", output.getvalue())

    def run_pair(self, fail):
        self.enabled = True
        def call(tool, **params):
            if tool == "pt_set_restir_gi":
                self.enabled = params["enabled"]
            if tool == "pt_status":
                return dict.fromkeys(("pack", "denoiser", "diffuse_rays", "diffuse_bounces", "half_res_rr_gi", "ray_reconstruction",
                                      "hdr_active", "world_gi_cache", "sample_gi_lights", "specular_gi", "underwater",
                                      "diffuse_gi", "gi_denoise", "active"), True) | {
                    "restir_gi": self.enabled,
                    "timing": dict(fps=60, gpu_trace_ms=12, frame_ms_avg=16, resolution="4x2")}
            if tool == "get_options":
                return {"effective_render_distance": 32}
            if tool == "get_player":
                return dict.fromkeys(("dimension", "x", "eye_y", "z", "yaw", "pitch"), 1)
            if tool == "screenshot" and fail:
                raise RuntimeError("capture failed")

        with patch.object(workflow, "bridge", return_value=call), patch.object(workflow.time, "sleep"), \
                patch.object(workflow, "OUT", self.root), contextlib.redirect_stdout(io.StringIO()), \
                patch.object(workflow, "frames", return_value=dict(size=[4, 2], sigma=2, dark=3, frame_mean_sigma=1)):
            workflow.benchmark(self.root)

    def test_restore_on_failure(self):
        with self.assertRaisesRegex(RuntimeError, "capture failed"):
            self.run_pair(True)
        self.assertTrue(self.enabled)
        self.assertFalse((self.root / "gi.json").exists())

    def test_rr_restores_after_interrupted_measurement(self):
        masks = []

        def call(name, **args):
            if name == "pt_profile_rr":
                masks.append(args["mask"])
                if args["mask"]:
                    raise RuntimeError("interrupted")
            elif name == "pt_status":
                return dict(pack="VOLT", active=True, ray_reconstruction=True, rr_profile_mask=0,
                            diffuse_gi=True, diffuse_bounces=2, specular_gi=True, sample_gi_lights=True,
                            restir_gi=True, world_gi_cache=True, half_res_rr_gi=False, hdr_active=True, timing=dict(resolution="4x2",
                            gpu_pass_ms=dict(diffuse_or_rr_inputs=3, rr_misses=1)))
            elif name == "get_options":
                return dict(effective_render_distance=32)
            elif name == "get_player":
                return dict(dimension="overworld", x=1, eye_y=2, z=3, yaw=4, pitch=5)

        with patch.object(profile_rr, "bridge", return_value=call), patch.object(profile_rr.time, "sleep"):
            with self.assertRaisesRegex(RuntimeError, "interrupted"):
                profile_rr.profile_rr(self.root)
        self.assertEqual(masks, [0, 1, 0])
        masks.clear()
        with patch.object(profile_rr, "bridge", return_value=call), patch.object(profile_rr.time, "sleep"):
            with self.assertRaisesRegex(RuntimeError, "interrupted"):
                profile_rr.profile_rr(self.root, misses=True)
        self.assertEqual(masks, [0, 65, 0])

    def test_cache_rejects_invalid_queue_fraction(self):
        state = dict(pack="VOLT", active=True, ray_reconstruction=True, rr_profile_mask=0,
                     diffuse_gi=True, diffuse_bounces=2, specular_gi=True, sample_gi_lights=True,
                     restir_gi=False, world_gi_cache=True, half_res_rr_gi=False, hdr_active=True,
                     timing=dict(resolution="4x2", rr_queue_fraction=1.1, gpu_pass_ms=dict(
                         rr_train=0.1, rr_merge=0.1, rr_input=1, rr_misses=1, diffuse_or_rr_inputs=2.2)))
        responses = dict(pt_status=state, get_options=dict(effective_render_distance=32),
                         get_player=dict(dimension="overworld", x=1, eye_y=2, z=3, yaw=4, pitch=5))
        with patch.object(profile_rr, "bridge", return_value=responses.__getitem__):
            with self.assertRaisesRegex(RuntimeError, "invalid cache data"):
                profile_rr.profile_rr(self.root, cache=True)

    def test_motion_restores_camera_on_failure(self):
        events = []
        origin = dict(x=1, y=2, z=3, yaw=4, pitch=5)

        def call(name, **args):
            events.append((name, args))
            if name == "get_player":
                return dict(origin, flying=True)
            if name == "pt_status":
                return dict(pack="VOLT", diffuse_bounces=2, restir_gi=False, sample_gi_lights=True,
                            world_gi_cache=True, specular_gi=True, hdr_active=True, ray_reconstruction=True,
                            diffuse_gi=True, rr_profile_mask=0, half_res_rr_gi=False, timing=dict(resolution="2560x1440"))
            if name == "get_options":
                return dict(effective_render_distance=32)
            if name == "camera_path":
                self.assertFalse(args["capture"])
                raise RuntimeError("interrupted")

        with patch.object(workflow, "bridge", return_value=call), patch.object(workflow.time, "sleep"):
            with self.assertRaisesRegex(RuntimeError, "interrupted"):
                workflow.motion(self.root)
        self.assertEqual(events[-2:], [("pt_frame_benchmark", dict(action="finish")),
                                       ("set_camera", dict(origin, fly=True))])

    def test_pair(self):
        self.run_pair(False)
        self.assertTrue(self.enabled)
        results = json.loads((self.root / "gi.json").read_text())["results"]
        self.assertEqual(set(results), {"off", "on"})


if __name__ == "__main__":
    unittest.main()
