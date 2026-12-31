"""Synthetic packages shaped like the app's manifests.

Nothing here comes from a capture, a print or a device. The builders write
small files and manifests that carry every field the schemas declare, so a
validator can be exercised on a complete and valid package and then on
copies with one rule broken.
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
from typing import Any

ACCEPTED_ID = "capture-20261218t101500123z-a1b2c3d4"
REVIEW_ID = "capture-20261218t101600456z-e5f6a7b8"
FAILED_ID = "capture-20261218t101700789z-c9d0e1f2"

MASK_LAYERS = (
    "surface-glare-hotspot",
    "surface-glare-sheen",
    "glare-ambiguous",
    "saturation-any-channel",
    "saturation-all-channels",
    "legitimate-highlight",
)

# Width and height declared for every synthetic frame, mask and reference.
WIDTH = 8
HEIGHT = 4


class Files:
    """Writes files below one directory and returns their size and hash records.

    A record that carries an asset_id is also kept in [records], in writing
    order, for a manifest that lists every asset it references.
    """

    def __init__(self, directory: Path) -> None:
        self.directory = directory
        self.records: dict[str, dict[str, Any]] = {}

    def record(self, relative: str, data: bytes, **fields: Any) -> dict[str, Any]:
        target = self.directory / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        record = {
            "path": relative,
            "bytes": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
            **fields,
        }
        if "asset_id" in fields:
            self.records[fields["asset_id"]] = record
        return record


def guided_capture(files: Files, capture_id: str) -> dict[str, Any]:
    """A five-view capture shaped like what the app records for a guided scan."""
    frames = []
    for index in range(5):
        stamp = 1_000_000_000 + index * 400_000_000
        metadata = files.record(
            f"frames/frame-{index:02d}.json",
            json.dumps(
                {
                    "capture_id": capture_id,
                    "frame_index": index,
                    "sensor_timestamp_ns": stamp,
                    "image_timestamp_ns": stamp,
                    "sensor_exposure_time_ns": 8_333_333,
                    "sensor_sensitivity_iso": 200,
                    "lens_focus_distance_diopters": 6.75,
                }
            ).encode(),
        )
        payload = files.record(f"frames/frame-{index:02d}.i420", bytes([index]) * 40)
        frames.append(
            {
                "frame_index": index,
                "sensor_timestamp_ns": stamp,
                "width": WIDTH,
                "height": HEIGHT,
                "format": "I420",
                "files": [
                    dict(payload, role="i420", media_type="application/octet-stream"),
                    dict(metadata, role="capture-metadata", media_type="application/json"),
                ],
                "extensions": {
                    "image_timestamp_ns": stamp,
                    "capture_result_frame_number": 7 + index,
                    "sweep_position": {
                        "x": 12.5 * index,
                        "y": -3.25 * index,
                        "analysis_width": 320,
                        "sharpness": 900.5 + index,
                    },
                },
            }
        )
    characteristics = files.record("camera-characteristics.json", b"{}")
    return {
        "schema_version": "0.1.0",
        "capture_id": capture_id,
        "print_id": "print-one",
        "created_utc": "2026-12-18T10:15:00Z",
        "completed_utc": "2026-12-18T10:15:09Z",
        "status": "accepted",
        "mode": "yuv-420-888",
        "requested_frame_count": 5,
        "received_frame_count": 5,
        "persisted_frame_count": 5,
        "camera": {
            "camera_id": "0",
            "sensor_orientation_degrees": 90,
            "capture_output_rotation_quarter_turns": 1,
            "characteristics_file": dict(
                characteristics, role="camera-characteristics", media_type="application/json"
            ),
        },
        "device": {"manufacturer": "synthetic", "model": "fixture", "sdk_int": 35},
        "frames": frames,
        "errors": [],
        "extensions": {
            "warnings": [],
            "sweep_outcome": {"ended_early": False, "guided_stops": True, "motion_frames": 120},
            "capture_profile": "product-sweep",
            "requested_frame_interval_ns": 0,
            "capture_elapsed_ms": 9123,
            "java_heap_used_bytes": 1,
            "thermal_status_start": 1,
            "thermal_status_end": 1,
        },
    }


def edited_scan(files: Files, capture_id: str, acquisition_digest: str) -> dict[str, Any]:
    """An accepted scan after corners, a rotation, a restoration and Save to Photos."""
    master = files.record("derivatives/acquisition-master.jpg", b"master")
    files.record("derivatives/acquisition-master.tif", b"tiff")
    files.record("derivatives/confidence.png", b"confidence")
    files.record("derivatives/failure.png", b"failure")
    files.record("working/fused.png", b"fused")
    files.record("processing-report.json", b"{}")
    restored = files.record("derivatives/restored-descreen-1a2b3c4d.jpg", b"restored")

    def derivative(record: dict[str, Any], kind: str, media_type: str, **fields: Any) -> dict[str, Any]:
        return dict(record, kind=kind, media_type=media_type, **fields)

    return {
        "schema_version": "1.0.0",
        "scan_id": capture_id,
        "created_utc": "2026-12-18T10:15:10Z",
        "accepted_utc": "2026-12-18T10:16:00Z",
        "state": "accepted",
        "processing_attempt": 1,
        "acquisition_manifest": f"capture-package:{capture_id}",
        "acquisition_sha256": acquisition_digest,
        "source_retained": True,
        "used_fusion": False,
        "fusion_failure": "Fewer than three frames passed registration",
        "capture_advice": ["blurred", "finish_sweep"],
        "auto_crop_detected": True,
        "working_intrinsics": {
            "focal_x": 1500.0,
            "focal_y": 1500.0,
            "center_x": 2000.0,
            "center_y": 1500.0,
        },
        "output_rotation_quarter_turns": 1,
        "preview_path": "derivatives/acquisition-master.jpg",
        "working_image_path": "working/fused.png",
        "processing_report": "processing-report.json",
        "selected_quad": {
            "area_pixels": 1234.5,
            "normalized_points": [[0.1, 0.1], [0.9, 0.1], [0.9, 0.9], [0.1, 0.9]],
        },
        "manual_quad": {"normalized_points": [[0.12, 0.12], [0.88, 0.12], [0.88, 0.88], [0.12, 0.88]]},
        "archival_scale": {
            "recorded_utc": "2026-12-18T10:15:40Z",
            "rescaled_utc": "2026-12-18T10:15:50Z",
            "authority": "confirmed-dimensions",
            "physical_width_mm": 102.0,
            "physical_height_mm": 152.0,
            "pixel_width": 3000,
            "pixel_height": 2000,
            "sampling_frequency_ppi_x": 501.0,
            "sampling_frequency_ppi_y": 501.0,
            "claim": "sampling-frequency-from-confirmed-physical-scale",
            "delivered_resolution_claimed": False,
        },
        "derivatives": [
            derivative(master, "acquisition-master", "image/jpeg", output_rotation_quarter_turns=1),
            derivative(
                restored,
                "restored",
                "image/jpeg",
                recipe="descreen",
                created_utc="2026-12-18T10:15:30Z",
                parent_path="derivatives/acquisition-master.jpg",
                parent_sha256=master["sha256"],
                output_rotation_quarter_turns=1,
            ),
        ],
        "extensions": {
            "gallery_uri": "content://media/external_primary/images/media/1",
            "gallery_saved_utc": "2026-12-18T10:16:00Z",
            "gallery_source_path": "derivatives/acquisition-master.jpg",
        },
    }


def target_review_scan(files: Files, capture_id: str, acquisition_digest: str) -> dict[str, Any]:
    """A scan in review that carries a coplanar-target measurement."""
    preview = files.record("derivatives/acquisition-master.jpg", b"master")
    files.record("working/fused.png", b"fused")
    files.record("processing-report.json", b"{}")
    return {
        "schema_version": "1.0.0",
        "scan_id": capture_id,
        "created_utc": "2026-12-18T10:16:10Z",
        "state": "review",
        "processing_attempt": 2,
        "acquisition_manifest": f"capture-package:{capture_id}",
        "acquisition_sha256": acquisition_digest,
        "source_retained": True,
        "used_fusion": True,
        "auto_crop_detected": False,
        "preview_path": "derivatives/acquisition-master.jpg",
        "working_image_path": "working/fused.png",
        "processing_report": "processing-report.json",
        "selected_quad": {
            "area_pixels": 8.0,
            "normalized_points": [[0, 0], [1, 0], [1, 1], [0, 1]],
        },
        "archival_scale": {
            "recorded_utc": "2026-12-18T10:16:20Z",
            "authority": "coplanar-target",
            "target_id": "target-verification-one",
            "physical_width_mm": 152.0,
            "physical_height_mm": 102.0,
            "pixel_width": 3000,
            "pixel_height": 2000,
            "sampling_frequency_ppi_x": 501.0,
            "sampling_frequency_ppi_y": 501.0,
            "claim": "sampling-frequency-from-confirmed-physical-scale",
            "delivered_resolution_claimed": False,
        },
        "derivatives": [
            dict(
                preview, kind="acquisition-master", media_type="image/jpeg", output_rotation_quarter_turns=0
            )
        ],
    }


def failed_scan(capture_id: str) -> dict[str, Any]:
    return {
        "schema_version": "1.0.0",
        "scan_id": capture_id,
        "created_utc": "2026-12-18T10:17:00Z",
        "state": "failed",
        "processing_attempt": 1,
        "acquisition_manifest": f"capture-package:{capture_id}",
        "error": "Unable to decode frame-00.i420; the acquisition is retained",
    }


def confirmatory_benchmark(files: Files) -> dict[str, Any]:
    """Every property the benchmark schema declares, on a frozen confirmatory study."""

    def asset(
        asset_id: str, relative: str, role: str, media_type: str, data: bytes, **fields: Any
    ) -> str:
        files.record(relative, data, asset_id=asset_id, role=role, media_type=media_type, **fields)
        return asset_id

    sized = {"width": WIDTH, "height": HEIGHT}

    def image(asset_id: str, relative: str, role: str, media_type: str = "image/png") -> str:
        return asset(asset_id, relative, role, media_type, b"image", **sized)

    for kind in MASK_LAYERS:
        image(f"asset-mask-{kind}", f"annotations/mask-{kind}.png", "annotation-mask")
    image("asset-annotation-source", "annotations/source.png", "annotation-source")
    asset(
        "asset-geometry", "annotations/geometry.json", "geometry-annotation", "application/json", b"{}"
    )
    for document in ("capture", "annotation"):
        asset(
            f"asset-{document}-protocol", f"protocols/{document}.md", f"{document}-protocol",
            "text/markdown", b"protocol",
        )
    asset("asset-metric-spec", "protocols/metrics.md", "metric-spec", "text/markdown", b"metrics")
    asset(
        "asset-preregistration", "protocols/preregistration.json", "preregistration",
        "application/json", b"{}",
    )
    asset(
        "asset-flatbed", "references/flatbed.tif", "flatbed-master", "image/tiff", b"flatbed",
        bit_depth=16, channels=3, color_space="sRGB", extensions={"scanner": "synthetic"}, **sized,
    )
    for index in range(2):
        asset(
            f"asset-view-{index}", f"bursts/view-{index}.i420", "phone-yuv-frame",
            "application/octet-stream", b"view", **sized,
        )
        asset(
            f"asset-view-{index}-metadata", f"bursts/view-{index}.json", "capture-result",
            "application/json", b"{}",
        )
    asset("asset-photoscan", "comparators/photoscan.jpg", "photoscan-export", "image/jpeg", b"photoscan")
    asset(
        "asset-target-observation", "targets/observation.jpg", "target-observation", "image/jpeg", b"target"
    )
    asset("asset-target-reference", "targets/reference.tif", "target-reference", "image/tiff", b"reference")

    def capture(
        acquisition_id: str, modality: str, asset_ids: list[str], start: str, end: str
    ) -> dict[str, Any]:
        return {
            "acquisition_id": acquisition_id,
            "physical_print_id": "print-one",
            "comparison_block_id": "block-one",
            "repeat_id": "repeat-one",
            "attempt_index": 0,
            "modality": modality,
            "status": "accepted",
            "accepted": True,
            "started_utc": start,
            "ended_utc": end,
            "operator_id": "operator-one",
            "device_snapshot_id": "device-one",
            "software_build_id": "build-one",
            "asset_ids": asset_ids,
            "protocol_deviations": [],
            "extensions": {"fixture": True},
        }

    burst = capture(
        "acquisition-yuv-one",
        "phone-yuv-burst",
        ["asset-view-0", "asset-view-0-metadata", "asset-view-1", "asset-view-1-metadata"],
        "2026-12-18T12:03:00Z",
        "2026-12-18T12:03:05Z",
    )
    burst["frames"] = [
        {
            "frame_id": f"frame-one-{index}",
            "frame_index": index,
            "sensor_timestamp_ns": 1000 + index,
            "asset_ids": [f"asset-view-{index}", f"asset-view-{index}-metadata"],
            "extensions": {"fixture": True},
        }
        for index in range(2)
    ]
    layers = [
        {"kind": kind, "asset_id": f"asset-mask-{kind}", "extensions": {"fixture": True}}
        for kind in MASK_LAYERS
    ]
    layers.append({"kind": "geometry", "asset_id": "asset-geometry"})
    return {
        "schema_version": "0.1.0",
        "dataset_id": "kirsch-fixture-confirmatory",
        "study_phase": "confirmatory",
        "created_utc": "2026-12-18T10:00:00Z",
        "protocol": {
            "protocol_id": "kirsch-protocol",
            "version": "0.1.0",
            "status": "frozen",
            "validator_version": "0.1.0",
            "capture_protocol_asset_id": "asset-capture-protocol",
            "annotation_protocol_asset_id": "asset-annotation-protocol",
            "metric_spec_asset_id": "asset-metric-spec",
            "git_commit": "abcdef0012345678",
            "git_dirty": False,
            "extensions": {"fixture": True},
        },
        "access_policy": "Synthetic fixture; nothing to protect",
        "assets": list(files.records.values()),
        "source_groups": [
            {
                "source_group_id": "source-group-one",
                "split": "confirmatory-test",
                "membership_basis": ["singleton synthetic print"],
                "prints": [
                    {
                        "physical_print_id": "print-one",
                        "rights_basis": "synthetic test fixture",
                        "surface_finish": "glossy",
                        "print_process": "unknown",
                        "mounting": "loose",
                        "geometry_conditions": ["flat"],
                        "width_mm": 152.0,
                        "height_mm": 102.0,
                        "measurement_method": "caliper",
                        "content_tags": ["test-pattern"],
                        "extensions": {"fixture": True},
                    }
                ],
                "extensions": {"fixture": True},
            }
        ],
        "captures": [
            capture(
                "acquisition-flatbed-one", "flatbed-reference", ["asset-flatbed"],
                "2026-12-18T12:01:00Z", "2026-12-18T12:02:00Z",
            ),
            burst,
            capture(
                "acquisition-photoscan-one", "photoscan-export", ["asset-photoscan"],
                "2026-12-18T12:04:00Z", "2026-12-18T12:05:00Z",
            ),
            capture(
                "acquisition-target-one", "physical-target", ["asset-target-observation"],
                "2026-12-18T12:06:00Z", "2026-12-18T12:07:00Z",
            ),
        ],
        "target_instances": [
            {
                "target_instance_id": "target-profile-one",
                "role": "profile-creation",
                "reference_asset_id": "asset-target-reference",
                "condition_checked_utc": "2026-12-18T11:00:00Z",
                "extensions": {"fixture": True},
            },
            {
                "target_instance_id": "target-verification-one",
                "role": "verification",
                "reference_asset_id": "asset-target-reference",
                "condition_checked_utc": "2026-12-18T11:00:00Z",
            },
        ],
        "annotations": [
            {
                "annotation_set_id": "annotation-one",
                "physical_print_id": "print-one",
                "target_asset_id": "asset-annotation-source",
                "protocol_asset_id": "asset-annotation-protocol",
                "status": "accepted",
                "blinded": True,
                "reviewed": True,
                "annotator_ids": ["annotator-one", "annotator-two"],
                "coordinate_space": {
                    "width": WIDTH,
                    "height": HEIGHT,
                    "origin": "top-left",
                    "x_axis": "right",
                    "y_axis": "down",
                    "unit": "pixel",
                    "orientation": "encoded-before-exif",
                },
                "layers": layers,
                "extensions": {"fixture": True},
            }
        ],
        "preregistration": {
            "registered_utc": "2026-12-18T11:00:00Z",
            "uri": "https://example.invalid/registration",
            "snapshot_asset_id": "asset-preregistration",
        },
        "confirmatory_analysis": {
            "analysis_unit": "physical-print",
            "dependence_cluster": "source-group",
            "primary_endpoint": "residual surface-glare fraction",
            "practical_margin": 0.05,
            "confidence_interval": "95% source-group bootstrap",
            "decision_rule": "lower bound clears the margin",
            "repeat_aggregation": "mean per print",
            "exclusion_rule": "registered before unblinding",
            "failure_rule": "worst score",
            "no_regression_endpoints": ["ghosting rate"],
            "multiplicity_rule": "none",
            "sample_size_justification": "pilot variance",
            "extensions": {"fixture": True},
        },
        "extensions": {"fixture": True},
    }


def export(root: Path) -> dict[str, tuple[Path, dict[str, Any]]]:
    """Writes a synthetic export below [root]: paired acquisitions and scans
    in the zip export's layout, plus a benchmark drop.

    Returns each manifest's path and content, keyed by case name, in the
    layout the validator expects for it.
    """
    cases: dict[str, tuple[Path, dict[str, Any]]] = {}

    def acquisition(capture_id: str) -> tuple[Path, str]:
        files = Files(root / "acquisitions" / capture_id)
        path = files.directory / "capture.json"
        path.write_text(json.dumps(guided_capture(files, capture_id)), encoding="utf-8")
        return path, hashlib.sha256(path.read_bytes()).hexdigest()

    accepted_path, digest = acquisition(ACCEPTED_ID)
    files = Files(root / "scans" / ACCEPTED_ID)
    cases["scan accepted"] = (files.directory / "scan.json", edited_scan(files, ACCEPTED_ID, digest))

    _, digest = acquisition(REVIEW_ID)
    files = Files(root / "scans" / REVIEW_ID)
    cases["scan review"] = (files.directory / "scan.json", target_review_scan(files, REVIEW_ID, digest))

    files = Files(root / "scans" / FAILED_ID)
    files.directory.mkdir(parents=True)
    cases["scan failed"] = (files.directory / "scan.json", failed_scan(FAILED_ID))

    cases["capture"] = (accepted_path, json.loads(accepted_path.read_text(encoding="utf-8")))

    files = Files(root / "benchmark")
    cases["benchmark"] = (
        files.directory / "manifest.json",
        confirmatory_benchmark(files),
    )
    for path, manifest in cases.values():
        path.write_text(json.dumps(manifest), encoding="utf-8")
    return cases

