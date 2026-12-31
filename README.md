# Kirsch

[![Kirsch checks](https://github.com/L-K-M/Kirsch/actions/workflows/phase0.yml/badge.svg)](https://github.com/L-K-M/Kirsch/actions/workflows/phase0.yml)

Kirsch produces glare-reduced digital copies of printed photographs on Android. The repository contains the Phase 0 evidence tooling and the evidence-supported Phase 1–3 product paths from [`PLAN.md`](PLAN.md):

> [!IMPORTANT]
> LLM disclosure: This codebase was written with substantial help from large language models: AI coding agents working from the [`AGENTS.md`](AGENTS.md) brief in this repo.

- a versioned physical-print benchmark protocol and standard-library validator
- a guided five-shot glare scan, capability-driven Camera2 RAW acquisition, a fixed nine-frame YUV burst, and single-frame capture
- on-device ORB/MAGSAC++ registration, exposure normalization, conservative temporal fusion, and confidence/failure maps
- automatic print geometry with manual corner correction, batch processing, JPEG and TIFF-container export, and derivative provenance
- explicit restored derivatives for descreening, dust/scratch removal, fade correction, and classical upscaling
- hard capability gates for features whose approved weights, identity evidence, credentials, or backend do not exist

## Quick Start

Validate the benchmark tooling:

```bash
python3 -m unittest discover -s benchmark/tests
python3 benchmark/tools/kirsch_benchmark.py validate benchmark/tests/fixtures/development/manifest.json
python3 benchmark/tools/kirsch_benchmark.py validate-scan /path/to/scan.json
```

Build the Android app after installing JDK 17 and Android SDK 35:

```bash
./gradlew testDebugUnitTest assembleDebug
```

See [`app/README.md`](app/README.md) for capture, processing, review, and export behavior. [`PHASES1-3.md`](PHASES1-3.md) maps the implementation to the roadmap and records evidence-driven boundaries. [`ANALYSIS.md`](ANALYSIS.md) is the living backlog: what a full review of the scanner found, what has since landed, and what is open.

[`PHASE0.md`](PHASE0.md) remains the immutable evidence record. A successful build is not represented as new physical, legal, usability, or image-quality evidence.

## License

Kirsch's own code is released under the [Unlicense](LICENSE). The Android app bundles OpenCV with the libraries it links statically (libjpeg-turbo, libpng, LibTIFF, libwebp, OpenJPEG, OpenEXR, Protocol Buffers, oneTBB and others), LLVM libc++ and the Kotlin standard library, which keep their own licenses. The x86 and x86_64 builds of OpenCV also contain Intel IPP ICV, which Intel licenses under the Intel Simplified Software License. Their notices ship inside the APK and appear under Settings > Open-source licenses.

The Unlicense covers Kirsch's own code only. The Gradle wrapper files (`gradlew`, `gradlew.bat` and `gradle/wrapper/gradle-wrapper.jar`) are Gradle's and keep the Apache License 2.0.

## Release builds

Pull requests and manual runs build and test the release variant. Push a
`vX.Y.Z` tag on main matching the APK version to stage an unsigned APK and
SHA-256 checksums in a new draft release. To retry, select that tag when
running **Release packages**. Existing releases are never overwritten.

The APK needs signing before installation. Sign with the existing app key,
verify with `apksigner verify --verbose`, and replace the unsigned file and
checksums with the verified package and its checksum before publishing.
