"""The capture audit on synthetic packages.

`analyze_capture.py audit` reads per-frame metadata with the standard
library only. These packages are written here; no capture is involved.
"""

import contextlib
import io
import itertools
import json
import tempfile
import unittest
from pathlib import Path

from benchmark.tools.analyze_capture import audit

STEADY = {
    "sensor_exposure_time_ns": 10_000_000,
    "sensor_sensitivity_iso": 100,
    "color_correction_gains": [2.0, 1.0, 1.0, 1.5],
    "lens_focus_distance_diopters": 5.0,
    "flash_state": 0,
    "sensor_timestamp_ns": 1_000_000_000,
    "awb_mode": 1,
}


def steady_frames(count: int = 3) -> list[dict]:
    """Metadata of a burst in which nothing changes but the timestamp."""
    return [
        dict(STEADY, sensor_timestamp_ns=STEADY["sensor_timestamp_ns"] + 40_000_000 * index)
        for index in range(count)
    ]


class CaptureAuditTest(unittest.TestCase):
    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.packages = itertools.count()

    def audit(self, metas: list[dict]) -> tuple[int, dict]:
        """Writes one capture package with [metas] and returns the audit's exit status and report."""
        directory = self.root / f"capture-{next(self.packages)}"
        directory.mkdir()
        frames = []
        for index, meta in enumerate(metas):
            (directory / f"frame-{index:02d}.json").write_text(json.dumps(meta))
            frames.append({"files": [{"path": f"frame-{index:02d}.json", "role": "capture-metadata"}]})
        (directory / "capture.json").write_text(
            json.dumps({"capture_id": "capture-one", "mode": "yuv-420-888", "frames": frames})
        )
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            status = audit(directory)
        return status, json.loads(out.getvalue())

    def test_a_steady_burst_has_no_findings(self) -> None:
        status, report = self.audit(steady_frames())
        self.assertEqual(0, status)
        self.assertEqual([], report["findings"])
        self.assertEqual([], report["notes"])
        self.assertEqual([40.0, 40.0], report["inter_frame_ms"])

    def finding(self, metas: list[dict], text: str) -> None:
        """The audit of [metas] must report a finding containing [text]."""
        findings = self.audit(metas)[1]["findings"]
        self.assertTrue(any(text in finding for finding in findings), findings)

    def test_reports_the_findings_the_phase_zero_audits_rely_on(self) -> None:
        swapping = steady_frames()
        swapping[1] = dict(swapping[1], sensor_exposure_time_ns=8_000_000, sensor_sensitivity_iso=125)
        status, report = self.audit(swapping)
        self.assertEqual(1, status)
        self.assertEqual(1, len(report["findings"]))
        self.assertIn("exposure/ISO changed mid-burst across 2 settings", report["findings"][0])

        darker = steady_frames()
        darker[1] = dict(darker[1], sensor_sensitivity_iso=90)
        self.finding(darker, "exposure*gain product varies by 10.00% (>1%)")

        recolored = steady_frames()
        recolored[1] = dict(recolored[1], color_correction_gains=[2.0, 1.0, 1.0, 1.6])
        self.finding(recolored, "color-correction gains changed mid-burst")

        flashed = steady_frames()
        flashed[1] = dict(flashed[1], flash_state=3)
        self.finding(flashed, "flash fired in 1/3 frames")

        refocused = steady_frames()
        refocused[2] = dict(refocused[2], lens_focus_distance_diopters=4.5)
        status, report = self.audit(refocused)
        self.assertEqual(1, status)
        self.assertEqual(["focus distance changed mid-burst: [4.5, 5.0]"], report["findings"])

        unstamped = steady_frames()
        unstamped[1] = dict(unstamped[1], sensor_timestamp_ns=None)
        self.finding(unstamped, "sensor_timestamp_ns missing on 1/3 frames")

    def test_implausible_gains_matter_only_when_applied(self) -> None:
        junk = [2.0, 2.05, 1.0, 1.0]
        automatic = [dict(frame, color_correction_gains=junk) for frame in steady_frames()]
        status, report = self.audit(automatic)
        self.assertEqual(0, status)
        self.assertEqual([], report["findings"])
        self.assertIn("implausible informational WB gains", report["notes"][0])

        manual = [dict(frame, color_correction_gains=junk, awb_mode=0) for frame in steady_frames()]
        status, report = self.audit(manual)
        self.assertEqual(1, status)
        self.assertIn("applied with AWB off", report["findings"][0])

    def test_missing_metadata_on_some_frames_is_a_finding(self) -> None:
        # A HAL may report a field on some frames only. That is worth a
        # finding; it must not stop the audit.
        absent = steady_frames()
        absent[1].pop("lens_focus_distance_diopters")
        explicit = steady_frames()
        explicit[1] = dict(explicit[1], lens_focus_distance_diopters=None)
        for metas, expected in (
            (absent, "focus distance is missing on 1/3 frames"),
            (explicit, "focus distance is missing on 1/3 frames"),
        ):
            with self.subTest(expected=expected, frames=metas):
                status, report = self.audit(metas)
                self.assertEqual(1, status)
                self.assertEqual([expected], report["findings"])

        unexposed = steady_frames()
        unexposed[1].pop("sensor_exposure_time_ns")
        with self.subTest(field="sensor_exposure_time_ns"):
            status, report = self.audit(unexposed)
            self.assertEqual(1, status)
            self.assertEqual(["exposure/ISO metadata missing on 1/3 frames"], report["findings"])

        # A field no frame reports is a property of the camera, not of the burst.
        for field in ("lens_focus_distance_diopters", "color_correction_gains"):
            uniform = [dict(frame, **{field: None}) for frame in steady_frames()]
            with self.subTest(field=field, on="every frame"):
                self.assertEqual(0, self.audit(uniform)[0])

    def test_partially_missing_gains_are_a_finding_not_a_change(self) -> None:
        # A HAL may report gains on some frames only. Identical reported
        # values are not a mid-burst change; the gaps are the finding.
        absent = steady_frames()
        absent[1].pop("color_correction_gains")
        explicit = steady_frames()
        explicit[1] = dict(explicit[1], color_correction_gains=None)
        for metas in (absent, explicit):
            with self.subTest(missing="on frame 1"):
                status, report = self.audit(metas)
                self.assertEqual(1, status)
                self.assertEqual(
                    ["color-correction gains missing on 1/3 frames"], report["findings"]
                )

    def test_implausible_gains_are_checked_on_every_frame(self) -> None:
        # The first frame may omit gains; junk gains on later frames are
        # still applied and must still be audited.
        junk = [2.0, 2.05, 1.0, 1.0]
        late = steady_frames()
        late[0].pop("color_correction_gains")
        late[1] = dict(late[1], color_correction_gains=junk)
        late[2] = dict(late[2], color_correction_gains=junk)
        status, report = self.audit(late)
        self.assertEqual(
            ["color-correction gains missing on 1/3 frames"], report["findings"]
        )
        self.assertIn("implausible informational WB gains", report["notes"][0])

        manual = [dict(frame, awb_mode=0) for frame in late]
        self.finding(manual, "applied with AWB off")

    def test_a_capture_without_frames_is_reported(self) -> None:
        status, report = self.audit([])
        self.assertEqual(1, status)
        self.assertEqual(["capture has no frames to audit"], report["findings"])
        self.assertEqual(0, report["frames"])


if __name__ == "__main__":
    unittest.main()
