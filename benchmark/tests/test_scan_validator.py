import copy
import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from benchmark.tests import synthetic
from benchmark.tools.kirsch_benchmark import validate_scan_package


class ScanPackageValidatorTest(unittest.TestCase):
    def test_rejects_incomplete_camera_intrinsics(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "scan.json"
            camera = {"focal_x": 1500, "focal_y": 1500, "center_x": 2000, "center_y": 1500}
            base = {"schema_version": "1.0.0", "scan_id": "capture-test", "state": "failed",
                    "acquisition_manifest": "capture-package:capture-test", "error": "test failure"}
            for missing in camera:
                with self.subTest(missing=missing):
                    incomplete = {field: value for field, value in camera.items() if field != missing}
                    path.write_text(json.dumps(dict(base, working_intrinsics=incomplete)))
                    issues = validate_scan_package(path)
                    self.assertIn(("REQUIRED", f"/working_intrinsics/{missing}"),
                                  {(issue.code, issue.pointer) for issue in issues})
                    self.assertIn("CAMERA_INTRINSICS", {issue.code for issue in issues})

    def test_rejects_invalid_geometry_metadata(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "scan.json"
            base = {"schema_version": "1.0.0", "scan_id": "capture-test", "state": "failed",
                    "acquisition_manifest": "capture-package:capture-test", "error": "test failure"}
            for field, value, expected in [
                ("output_rotation_quarter_turns", True, "OUTPUT_ROTATION"),
                ("output_rotation_quarter_turns", 4, "OUTPUT_ROTATION"),
                ("auto_crop_detected", 1, "TYPE_BOOLEAN"),
                ("fusion_failure", "", "FUSION_FAILURE"),
                ("capture_advice", "blurred", "CAPTURE_ADVICE"),
                ("capture_advice", [None], "CAPTURE_ADVICE"),
                ("working_intrinsics", {"focal_x": 0, "focal_y": 1, "center_x": 0, "center_y": 0}, "CAMERA_INTRINSICS"),
            ]:
                with self.subTest(field=field, value=value):
                    path.write_text(json.dumps(dict(base, **{field: value})))
                    self.assertIn(expected, {issue.code for issue in validate_scan_package(path)})

    def _write_capture(self, directory: Path, capture_id: str) -> Path:
        frames = directory / "frames"
        frames.mkdir(parents=True)
        payload = frames / "frame-00.i420"
        payload.write_bytes(b"i420")
        metadata = frames / "frame-00.json"
        metadata.write_text(
            json.dumps(
                {
                    "capture_id": capture_id,
                    "frame_index": 0,
                    "sensor_timestamp_ns": 1000,
                    "image_timestamp_ns": 1000,
                }
            )
        )

        def record(file: Path, role: str, media_type: str) -> dict:
            return {
                "path": file.relative_to(directory).as_posix(),
                "role": role,
                "media_type": media_type,
                "bytes": file.stat().st_size,
                "sha256": hashlib.sha256(file.read_bytes()).hexdigest(),
            }

        manifest = {
            "schema_version": "0.1.0",
            "capture_id": capture_id,
            "print_id": "print-test",
            "created_utc": "2026-07-13T12:00:00Z",
            "completed_utc": "2026-07-13T12:00:01Z",
            "status": "accepted",
            "mode": "yuv-420-888",
            "requested_frame_count": 1,
            "received_frame_count": 1,
            "persisted_frame_count": 1,
            "camera": {"camera_id": "0"},
            "device": {"model": "fixture"},
            "frames": [
                {
                    "frame_index": 0,
                    "sensor_timestamp_ns": 1000,
                    "width": 4,
                    "height": 4,
                    "format": "I420",
                    "files": [
                        record(payload, "i420", "application/octet-stream"),
                        record(metadata, "capture-metadata", "application/json"),
                    ],
                }
            ],
            "errors": [],
        }
        path = directory / "capture.json"
        path.write_text(json.dumps(manifest))
        return path

    def test_valid_review_package_and_parent_hashes(self):
        with tempfile.TemporaryDirectory() as directory:
            export = Path(directory)
            root = export / "scans" / "capture-test-1"
            root.mkdir(parents=True)
            acquisition = export / "acquisitions" / "capture-test-1"
            acquisition.mkdir(parents=True)
            capture_manifest = self._write_capture(acquisition, "capture-test-1")
            derivatives = root / "derivatives"
            working = root / "working"
            derivatives.mkdir()
            working.mkdir()
            preview = derivatives / "acquisition-master.jpg"
            preview.write_bytes(b"preview")
            fused = working / "fused.png"
            fused.write_bytes(b"fused")
            report = root / "processing-report.json"
            report.write_text("{}")
            digest = hashlib.sha256(preview.read_bytes()).hexdigest()
            manifest = {
                "schema_version": "1.0.0",
                "scan_id": "capture-test-1",
                "created_utc": "2026-07-13T12:00:00Z",
                "state": "review",
                "acquisition_manifest": "capture-package:capture-test-1",
                "acquisition_sha256": hashlib.sha256(capture_manifest.read_bytes()).hexdigest(),
                "source_retained": True,
                "used_fusion": True,
                "auto_crop_detected": False,
                "fusion_failure": "insufficient registration",
                "capture_advice": ["finish_sweep"],
                "output_rotation_quarter_turns": 1,
                "working_intrinsics": {"focal_x": 1500, "focal_y": 1500, "center_x": 2000, "center_y": 1500},
                "preview_path": "derivatives/acquisition-master.jpg",
                "working_image_path": "working/fused.png",
                "processing_report": "processing-report.json",
                "selected_quad": {"normalized_points": [[0, 0], [1, 0], [1, 1], [0, 1]]},
                "derivatives": [
                    {
                        "path": "derivatives/acquisition-master.jpg",
                        "kind": "acquisition-master",
                        "output_rotation_quarter_turns": 1,
                        "bytes": preview.stat().st_size,
                        "sha256": digest,
                    }
                ],
                "extensions": {"gallery_uri": "content://media/external_primary/images/media/1"},
            }
            path = root / "scan.json"
            path.write_text(json.dumps(manifest))
            self.assertEqual([], validate_scan_package(path))
            path.write_text(json.dumps(dict(manifest, extensions="not-an-object")))
            self.assertIn(
                "TYPE_OBJECT",
                [issue.code for issue in validate_scan_package(path)],
            )

    def test_rejects_mutated_derivative(self):
        with tempfile.TemporaryDirectory() as directory:
            export = Path(directory)
            root = export / "scans" / "capture-test-2"
            root.mkdir(parents=True)
            acquisition = export / "acquisitions" / "capture-test-2"
            acquisition.mkdir(parents=True)
            capture_manifest = self._write_capture(acquisition, "capture-test-2")
            asset = root / "master.jpg"
            asset.write_bytes(b"changed")
            path = root / "scan.json"
            path.write_text(
                json.dumps(
                    {
                        "schema_version": "1.0.0",
                        "scan_id": "capture-test-2",
                        "created_utc": "2026-07-13T12:00:00Z",
                        "state": "review",
                        "acquisition_manifest": "capture-package:capture-test-2",
                        "acquisition_sha256": hashlib.sha256(capture_manifest.read_bytes()).hexdigest(),
                        "source_retained": True,
                        "used_fusion": False,
                        "preview_path": "master.jpg",
                        "working_image_path": "master.jpg",
                        "processing_report": "master.jpg",
                        "selected_quad": {"normalized_points": [[0, 0], [1, 0], [1, 1], [0, 1]]},
                        "derivatives": [
                            {
                                "path": "master.jpg",
                                "kind": "acquisition-master",
                                "bytes": 1,
                                "sha256": "0" * 64,
                            }
                        ],
                    }
                )
            )
            codes = {issue.code for issue in validate_scan_package(path)}
            self.assertIn("ASSET_SIZE_MISMATCH", codes)
            self.assertIn("ASSET_HASH_MISMATCH", codes)

    def test_rejects_invalid_paired_acquisition(self):
        with tempfile.TemporaryDirectory() as directory:
            export = Path(directory)
            root = export / "scans" / "capture-test-3"
            root.mkdir(parents=True)
            acquisition = export / "acquisitions" / "capture-test-3"
            acquisition.mkdir(parents=True)
            capture_manifest = acquisition / "capture.json"
            capture_manifest.write_text("{}")
            asset = root / "master.jpg"
            asset.write_bytes(b"master")
            path = root / "scan.json"
            path.write_text(
                json.dumps(
                    {
                        "schema_version": "1.0.0",
                        "scan_id": "capture-test-3",
                        "created_utc": "2026-07-13T12:00:00Z",
                        "state": "review",
                        "acquisition_manifest": "capture-package:capture-test-3",
                        "acquisition_sha256": hashlib.sha256(capture_manifest.read_bytes()).hexdigest(),
                        "source_retained": True,
                        "used_fusion": False,
                        "preview_path": "master.jpg",
                        "working_image_path": "master.jpg",
                        "processing_report": "master.jpg",
                        "selected_quad": {"normalized_points": [[0, 0], [1, 0], [1, 1], [0, 1]]},
                        "derivatives": [
                            {
                                "path": "master.jpg",
                                "kind": "acquisition-master",
                                "bytes": asset.stat().st_size,
                                "sha256": hashlib.sha256(asset.read_bytes()).hexdigest(),
                            }
                        ],
                    }
                )
            )
            codes = {issue.code for issue in validate_scan_package(path)}
            self.assertIn("ACQUISITION_REQUIRED", codes)


def _put(container, key, value):
    container[key] = value


class ScanPackageFieldTest(unittest.TestCase):
    """Changes one field of a valid synthetic scan and names the issue it must raise."""

    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.manifests = synthetic.export(Path(temporary.name))

    def codes(self, case: str, change) -> set[str]:
        path, manifest = self.manifests[case]
        broken = copy.deepcopy(manifest)
        change(broken)
        path.write_text(json.dumps(broken), encoding="utf-8")
        return {issue.code for issue in validate_scan_package(path)}

    def test_arrays_and_objects_in_place_of_names_are_reported(self) -> None:
        # A hand-edited manifest can hold any JSON value where a name belongs.
        for value in ([], {}):
            for field, change, code in (
                ("state", lambda scan: _put(scan, "state", value), "SCAN_STATE"),
                ("kind", lambda scan: _put(scan["derivatives"][0], "kind", value), "DERIVATIVE_KIND"),
                (
                    "authority", lambda scan: _put(scan["archival_scale"], "authority", value),
                    "SCALE_AUTHORITY",
                ),
            ):
                with self.subTest(value=value, field=field):
                    self.assertIn(code, self.codes("scan accepted", change))

    def test_present_but_empty_fields_do_not_pass(self) -> None:
        # The accepted scan holds the master, then the restoration.
        derivatives = self.manifests["scan accepted"][1]["derivatives"]
        self.assertEqual(["acquisition-master", "restored"], [entry["kind"] for entry in derivatives])

        def restored(scan: dict, key: str, value) -> None:
            scan["derivatives"][1][key] = value

        for case, field, change, code in (
            ("scan failed", "error", lambda scan: _put(scan, "error", " "), "FAILURE_REASON"),
            ("scan accepted", "archival_scale",
             lambda scan: _put(scan, "archival_scale", None), "TYPE_OBJECT"),
            ("scan accepted", "acquisition_sha256",
             lambda scan: _put(scan, "acquisition_sha256", None), "INVALID_SHA256"),
            ("scan accepted", "selected_quad.area_pixels",
             lambda scan: _put(scan["selected_quad"], "area_pixels", -1), "QUAD_AREA"),
            ("scan accepted", "restored recipe",
             lambda scan: restored(scan, "recipe", ""), "EMPTY_TEXT"),
            ("scan accepted", "restored media_type",
             lambda scan: restored(scan, "media_type", []), "TYPE_STRING"),
            ("scan accepted", "restored parent_path",
             lambda scan: restored(scan, "parent_path", None), "INVALID_PATH"),
            ("scan review", "archival_scale.target_id",
             lambda scan: _put(scan["archival_scale"], "target_id", 1), "TYPE_STRING"),
        ):
            with self.subTest(case=case, field=field):
                self.assertIn(code, self.codes(case, change))

    def test_parent_sha256_is_validated_even_without_a_parent_path(self) -> None:
        # A derivative may cite its parent by hash alone; the digest must
        # then still be a well-formed SHA-256 on its own.
        def orphan(scan: dict) -> None:
            scan["derivatives"][1].pop("parent_path")

        for value in ("not-a-hash", "A" * 64, 12345):
            with self.subTest(value=value):
                def change(scan: dict, value=value) -> None:
                    orphan(scan)
                    _put(scan["derivatives"][1], "parent_sha256", value)
                self.assertIn("INVALID_SHA256", self.codes("scan accepted", change))

        def valid_orphan(scan: dict) -> None:
            orphan(scan)
            _put(scan["derivatives"][1], "parent_sha256", scan["derivatives"][0]["sha256"])
        self.assertEqual(set(), self.codes("scan accepted", valid_orphan))

    def test_error_is_a_nonblank_string_in_every_scan_state(self) -> None:
        for case in ("scan accepted", "scan review", "scan failed"):
            for value in (5, "", "   ", None):
                with self.subTest(case=case, value=value):
                    self.assertIn(
                        "FAILURE_REASON",
                        self.codes(case, lambda scan: _put(scan, "error", value)),
                    )
        # A failed scan still owes an error at all.
        self.assertIn(
            "FAILURE_REASON",
            self.codes("scan failed", lambda scan: scan.pop("error")),
        )


if __name__ == "__main__":
    unittest.main()
