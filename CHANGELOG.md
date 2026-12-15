# Changelog

All notable changes to **ArthurBot** are documented in this file.

## [Unreleased] - 2026-12-15

### Added (Batch 2: Diagnostics Exporter & OTA Hardening)
- **Sanitized Diagnostics & Event-Log Exporter** (`app/.../diagnostics/RobotDiagnosticsExporter.kt`):
  - Added pure `RobotDiagnosticsExporter` (`exportLogs` / `exportDiagnostics`) with explicit immutable `DiagnosticsSnapshot` / `EspDiagnostics` inputs.
  - Enforces strict redaction via `diagnosticText()` (`Redaction.text`) and guarantees no preferences, tokens, session tickets, user utterances, or model replies are exported.
- **Documentation**:
  - Added [`docs/DIAGNOSTICS_AND_OTA.md`](docs/DIAGNOSTICS_AND_OTA.md) and synchronized `README.md` / `README_EN.md`.

### Fixed (Batch 2)
- **Remote OTA HTTP Status Mapping** (`app/.../update/RemoteOtaServer.kt`):
  - Added `504 -> "Gateway Timeout"` status reason so upstream timeouts report proper HTTP 504 instead of falling back to `500 Internal Server Error`.

### Added (Batch 1: SLAM, Mapping & Firmware Safety)
- **2D LiDAR Mounting Extrinsics & Motion Deskew** (`core/.../mapping/LidarMountAndDeskew.kt`, `LidarSweep.kt`, `LidarSweepParser.kt`):
  - Added `LidarMountExtrinsics` (`IDENTITY` default for synthetic tests, `MIBOT9_MEASURED` with `forwardM = -0.020, leftM = -0.010` for the reference chassis).
  - Added `LidarSweepProcessor.extractBeams` with constant-velocity intra-sweep motion deskew (using `pairedPoseLinearMps`, `pairedPoseAngularDps`, `sectorDtMs`) and isolated flying-pixel outlier filtering.
- **Dual-Layer Dynamic Map Overlay & Per-Sweep HIT Deduplication** (`core/.../mapping/OccupancyGrid.kt`):
  - Added per-sweep HIT-over-MISS cell deduplication (`integrateBeams`), monotonic `mutationVersion`, and dual-layer dynamic overlay (`enableDynamicOverlay`, `clearDynamicOverlay`, `exportStaticBaseInt8`) with `DYNAMIC_DECAY_PER_SWEEP = 0.96f`.
- **Thin-Wall Scan Matching, Anchor Dwell Cap & Multi-Frame Relocalization** (`GaussNewtonScanMatcher.kt`, `SweepMapper.kt`, `LidarRelocalizer.kt`, `NavigationConfig.kt`, `NavigationController.kt`):
  - Added max-preserving coarse pyramid pooling in `GaussNewtonScanMatcher` to preserve 1-cell thin walls.
  - Added `maxStationarySweepsAtAnchor` dwell cap in `SweepMapper`.
  - Added `CachedFields` likelihood field cache keyed by `grid.mutationVersion`, `rayPiercePenalty`, `extractTopCandidates`, and `relocalizeMultiFrame` in `LidarRelocalizer`.
- **Regression Tests & Documentation**:
  - Added `SlamUpgradeRegressionTest.kt` covering extrinsics, deskew, flying pixels, HIT deduplication, dual-layer overlay, stationary anchor cap, thin-wall matching, and multi-frame relocalization.
  - Added [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md) and synchronized `README.md` / `README_EN.md`.

### Changed (Hardware Safety)
- **Retired `LIDARSTOP` / `stoplds$`** (`firmware/motor-bench/motor_bench/FM1828Device.h`, `UsbRpc.h`):
  - Retired `fm1828RequestStop()` and split `LIDARSTOP` out of `LIDARSTART` in `UsbRpc.h`; stop requests now fail closed with `LIDAR_STOP_RETIRED_5V_ALWAYS_ON` without writing `stoplds$` to UART1 (preventing hardware power-cycle latch on always-on 5V FM1828 modules).
