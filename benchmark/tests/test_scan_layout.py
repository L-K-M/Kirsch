"""Where validate-scan looks for the acquisition that produced a scan."""

import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from benchmark.tools.kirsch_benchmark import validate_scan_package

CAPTURE_ID = "capture-20261218t101500123z-a1b2c3d4"


def _write_capture(directory: Path, capture_id: str) -> str:
    """Writes a one-frame capture package and returns the SHA-256 of its manifest."""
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

    manifest = directory / "capture.json"
    manifest.write_text(
        json.dumps(
            {
                "schema_version": "0.1.0",
                "capture_id": capture_id,
                "print_id": "print-test",
                "created_utc": "2026-12-18T10:15:00Z",
                "completed_utc": "2026-12-18T10:15:01Z",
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
                        "width": 8,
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
        )
    )
    return hashlib.sha256(manifest.read_bytes()).hexdigest()


def _write_scan(directory: Path, capture_id: str, acquisition_digest: str) -> Path:
    """Writes a review scan with one derivative and returns its manifest path."""
    directory.mkdir(parents=True)
    master = directory / "master.jpg"
    master.write_bytes(b"master")
    path = directory / "scan.json"
    path.write_text(
        json.dumps(
            {
                "schema_version": "1.0.0",
                "scan_id": capture_id,
                "created_utc": "2026-12-18T10:15:02Z",
                "state": "review",
                "acquisition_manifest": f"capture-package:{capture_id}",
                "acquisition_sha256": acquisition_digest,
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
                        "bytes": master.stat().st_size,
                        "sha256": hashlib.sha256(master.read_bytes()).hexdigest(),
                    }
                ],
            }
        )
    )
    return path


class ScanLayoutTest(unittest.TestCase):
    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)

    def issues(self, path: Path) -> list[str]:
        return [issue.format() for issue in validate_scan_package(path)]

    def test_the_app_storage_layout_finds_its_acquisition(self):
        # files/captures/<id>/capture.json beside files/scans/product/<id>/scan.json
        files = self.root / "files"
        digest = _write_capture(files / "captures" / CAPTURE_ID, CAPTURE_ID)
        scan = _write_scan(files / "scans" / "product" / CAPTURE_ID, CAPTURE_ID, digest)
        self.assertEqual([], self.issues(scan))

    def test_internal_product_fallback_finds_its_acquisition(self):
        digest = _write_capture(self.root / "captures" / CAPTURE_ID, CAPTURE_ID)
        scan = _write_scan(self.root / "product" / CAPTURE_ID, CAPTURE_ID, digest)
        self.assertEqual([], self.issues(scan))

    def test_paired_capture_cannot_traverse_a_symlink(self):
        digest = _write_capture(self.root / "elsewhere" / CAPTURE_ID, CAPTURE_ID)
        (self.root / "captures").symlink_to(self.root / "elsewhere", target_is_directory=True)
        scan = _write_scan(self.root / "scans" / CAPTURE_ID, CAPTURE_ID, digest)
        self.assertTrue(any(issue.startswith("SYMLINK_ASSET ") for issue in self.issues(scan)))

    def test_captures_beside_the_scans_are_accepted(self):
        # A data drop can pair scans/<id>/ with captures/<id>/ instead of acquisitions/<id>/.
        drop = self.root / "drop"
        digest = _write_capture(drop / "captures" / CAPTURE_ID, CAPTURE_ID)
        scan = _write_scan(drop / "scans" / CAPTURE_ID, CAPTURE_ID, digest)
        self.assertEqual([], self.issues(scan))

    def test_a_missing_acquisition_is_reported_with_the_expected_location(self):
        digest = "0" * 64
        scan = _write_scan(self.root / "files" / "scans" / "product" / CAPTURE_ID, CAPTURE_ID, digest)
        self.assertEqual(
            ["ACQUISITION_MISSING /acquisition_manifest: paired captures/<scan_id>/capture.json is required"],
            self.issues(scan),
        )

    def test_a_missing_export_acquisition_names_both_locations(self):
        scan = _write_scan(self.root / "drop" / "scans" / CAPTURE_ID, CAPTURE_ID, "0" * 64)
        self.assertEqual(
            [
                "ACQUISITION_MISSING /acquisition_manifest: paired "
                "acquisitions/<scan_id>/capture.json or captures/<scan_id>/capture.json is required",
            ],
            self.issues(scan),
        )

    def test_an_invalid_scan_id_is_not_joined_into_a_path(self):
        # A scan id with path separators would otherwise name a folder outside
        # the paired trees, whose capture.json the validator would then open.
        (self.root / "acquisitions").mkdir()
        outside = self.root / "outside-id"
        outside.mkdir()
        (outside / "capture.json").write_text("{}")
        digest = hashlib.sha256(b"{}").hexdigest()
        scan = _write_scan(self.root / "scans" / "loose", "../outside-id", digest)
        self.assertEqual(
            {"INVALID_ID /scan_id", "ACQUISITION_MISSING /acquisition_manifest"},
            {issue.split(":")[0] for issue in self.issues(scan)},
        )

    def test_a_scan_outside_both_layouts_is_reported_with_the_layouts(self):
        scan = _write_scan(self.root / "loose" / CAPTURE_ID, CAPTURE_ID, "0" * 64)
        self.assertEqual(
            [
                "ACQUISITION_MISSING /acquisition_manifest: place the scan under scans/<scan_id>/ "
                "(a zip export) or scans/product/<scan_id>/ or product/<scan_id>/ (app storage) so its paired "
                "capture.json can be found",
            ],
            self.issues(scan),
        )

    def test_the_app_storage_layout_still_checks_the_acquisition(self):
        files = self.root / "files"
        _write_capture(files / "captures" / CAPTURE_ID, CAPTURE_ID)
        scan = _write_scan(files / "scans" / "product" / CAPTURE_ID, CAPTURE_ID, "0" * 64)
        self.assertIn(
            "ACQUISITION_HASH_MISMATCH /acquisition_sha256: paired capture.json hash differs",
            self.issues(scan),
        )


if __name__ == "__main__":
    unittest.main()
