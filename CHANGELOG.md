# Changelog

All notable changes to **ArthurBot** are documented in this file.

## [Unreleased] - 2026-12-19

### Fixed — Default Profile, Gimbal MAC & Test IP Sanitization
- Replaced personal sample values in `ScaleProfiles.DEFAULT_JSON` with neutral placeholder profiles.
- Replaced the hardcoded Bluetooth MAC address and broadcast name in `PhilipsGimbalController.kt` and `SettingsCatalogTest.kt` with generic placeholders.
- Standardized test IP literals across `TailscaleConfigTest.kt`, `EspHotspotSubnetTest.kt`, `RemoteHostAddressTest.kt`, `HttpBearerPolicyTest.kt`, and `RemoteConfigRoutesTest.kt` to RFC 6598 (`100.64.0.10`) and generic subnet examples.

### Added — Frontier Passage Clearance Scorer
- **Passage-Width & Information-Gain Frontier Scorer** (`core/.../planning/FrontierPassageClearanceScorer.kt`, `FrontierPassageClearanceScorerTest.kt`):
  - Added `FrontierPassageClearanceScorer` measuring minimum opposing-axis corridor width across 4 axis pairs (`0°/45°/90°/135°`), penalizing tight gaps narrower than `0.36 m` (`tightPassagePenalty = 2.5`), using `GridCellState.OCCUPIED`, and guarding against `NaN`/non-finite scores plus occupied or out-of-bounds centers.
  - Added unit tests covering wide-doorway preference over narrow slits and `NaN`/occupied/out-of-bounds guards.
- **Documentation**:
  - Updated [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md), `README.md`, and `README_EN.md`.

### Added — Relocalization Confidence Gate & Narrow-Corridor Escape Advisor
- **Hysteresis Relocalization Lock & Kidnapped-Robot Detector** (`core/.../mapping/RelocalizationConfidenceGate.kt`, `RelocalizationConfidenceGateTest.kt`):
  - Added `RelocalizationConfidenceGate` requiring `minConsecutiveLockFrames = 3` spatially consistent hypotheses before entering `LOCKED`, resetting on symmetric-room jumps, wrapping yaw cleanly across `±π`, detecting drift/kidnapped jumps (`DRIFTED` / `LOST`), and failing closed on stale or non-finite inputs.
- **8-Sector Differential-Drive Escape Advisor** (`core/.../planning/LidarCorridorEscapeAdvisor.kt`, `LidarCorridorEscapeAdvisorTest.kt`):
  - Added read-only `LidarCorridorEscapeAdvisor` classifying 8 FM1828 sectors into `CLEAR_NO_ESCAPE`, `ROTATE_IN_PLACE_TO_OPEN`, `BACK_OUT_THEN_TURN` (`8–16 cm` conservative backoff), or `TRAPPED_HOLD_STOP`.
- **Documentation**:
  - Updated [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md), `README.md`, and `README_EN.md`.

### Added — Thermal & Power Safety Governor
- **Unified Phone + Chassis Thermal & Power Safety Governor** (`core/.../safety/ThermalPowerSafetyGovernor.kt`, `ThermalPowerSafetyGovernorTest.kt`):
  - Added `ThermalPowerSafetyGovernor` enforcing fail-closed motor locking on external ESTOP, non-finite temperature readings, critical thermal/battery faults, and active charging (`CHARGING_DESKTOP_ONLY`).
  - Added hysteresis latches for thermal throttle (`42°C`/`40°C`), critical halt (`46°C`/`44°C`), and low-power return-home conservation (`<= 20%` phone or `<= 10.8V` chassis with `+3%` / `+0.25V` hysteresis), plus transition-only remote alert flags (`shouldNotifyWechat`).
  - Added 8 unit tests in `ThermalPowerSafetyGovernorTest.kt` covering nominal operation, charging lock, ESTOP override, hysteresis, transition-only alerts, return-home-to-cutoff, `NaN` fail-closed, and `reset()`.
- **Documentation**:
  - Updated [`docs/POWER_AND_DOCKING.md`](docs/POWER_AND_DOCKING.md), `README.md`, and `README_EN.md`.

## [Unreleased] - 2026-12-18

### Added — NavigationController SLAM v2 Runtime Wiring & E2E Test
- **NavigationConfig & Controller Runtime Wiring** (`core/.../facade/NavigationConfig.kt`, `NavigationController.kt`):
  - Added `ekfPoseFusionEnabled`, `poseGraphSlamEnabled`, `persistenceMapEnabled` (default `false`), and `persistenceMapConfig` to `NavigationConfig`.
  - Wired `EkfPoseTracker2D` into `SweepMapper`, synchronized `PersistenceOccupancyGrid` and `PoseGraphSlamBackend` on `loadSavedMapForRelocalization`, and gated temporary-clutter erasure sync on `relocalized == true` in `processSweep`.
  - Added `adoptExternalRelocalizedPose`, `extractDeskewedBeams`, `relocalizeMultiFrameBnb`, lock-free `optimizePoseGraphAndRebuildMap`, `commitVerifiedMapSnapshot`, and `rollbackMapSnapshot`.
- **End-to-End Test & Documentation** (`SlamV2ArchitectureTest.kt`, `docs/SLAM_AND_MAPPING.md`, `README.md`, `README_EN.md`):
  - Added `navigationControllerWiresPersistenceErasureLockGateAndRollbackEndToEnd` verifying `LOCKED` clutter erasure sync and snapshot rollback on `mapper.grid` (using sanitized `mapId = "indoor_test"`).

### Fixed — SLAM v2 Symmetry Peak Guard, Lock-Free Snapshot & Obstacle Writeback
- **Symmetry Peak Disambiguation & Lock-Free Pose-Graph Solve** (`core/.../mapping/SubmapAndPoseGraphSlam.kt`, `MultiFrameBranchAndBoundRelocalizer.kt`):
  - Added distinct `secondBestScore` tracking (`> 0.40 m` or `> 25°`) in `BranchAndBoundMatcher2D` and `AMBIGUOUS_SYMMETRY_PEAK` rejection (`minAmbiguityMargin = 0.04`) in `MultiFrameBranchAndBoundRelocalizer`.
  - Added custom `originXM`/`originYM` support and lock-free `GraphSnapshot`, `PoseGraphSlamBackend.solveSnapshot(...)`, and `applyOptimizationResult(...)` for off-mutex loop closure & LM optimization.
- **Direct Bumper Obstacle Writeback & Narrow-Passage Consistency** (`core/.../mapping/OccupancyGrid.kt`, `planning/ElasticContactRecovery.kt`, `GotoRoutePlanner.kt`, `RppAndElasticRecoveryTest.kt`):
  - Added `OccupancyGrid.markCellOccupied(cellX, cellY)` (writing to the dynamic overlay when enabled) and wired it into `ElasticContactRecovery`.
  - Aligned `GotoRoutePlanner.findNearestReachableGoal` and `isSegmentClear` with `flexibleNarrowPassage` (`NARROW_HARD_RADIUS_M = 0.10m`) and expanded `RppAndElasticRecoveryTest`.
- **Documentation**:
  - Updated [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md), `README.md`, and `README_EN.md`.

### Fixed — Wheel-Slip Ghost-Wall Protection & EKF Scan-Match Gating
- **Local Branch-and-Bound Slip Recovery** (`core/.../mapping/ScanMatcher.kt`, `GaussNewtonScanMatcher.kt`):
  - Added `scoredEndpoints`, `recoveredViaSlipSearch`, and `meanHitProbability` to `PoseRefinement`.
  - Added bounded local `BranchAndBoundPyramid2D` recovery (`±0.35m / ±35°`, `slipRecoveryTriggerMeanProb = 0.48`, `minSlipRecoveryMeanProb = 0.42`) with Gauss-Newton polish and `diagnosticsSummary()` telemetry.
- **Misaligned-Write Gate & EKF Integration** (`core/.../mapping/SweepGate.kt`, `SweepMapper.kt`, `SlamSlipProtectionTest.kt`):
  - Added `SCAN_MISALIGNED` and `EKF_REJECTED` to `SweepDropReason`.
  - Wired optional `ekfPoseTracker: EkfPoseTracker2D?` and `rejectMisalignedWrites` (`minWriteMeanHitProb = 0.35`) into `SweepMapper`, resetting the EKF baseline on verified slip recovery via `adoptSlipRecovery`.
  - Added `SlamSlipProtectionTest` covering 22° rotational slip recovery and 55° unrecoverable slip rejection before mutating the grid.
- **Documentation**:
  - Updated [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md), `README.md`, and `README_EN.md`.

## [2026-12-17]

### Added — SLAM v2 Core (EKF, Persistence Grid, BnB Pose-Graph & Gimbal Compensation)
- **2D SE(2) EKF Pose Fusion** (`core/.../mapping/EkfPoseTracker2D.kt`):
  - Added `EkfPoseTracker2D` fusing odometry delta predictions with scan-match/visual/fiducial observations behind a 3-DOF chi-square Mahalanobis gate (`11.34`).
- **Dual-Time-Scale Persistence Map** (`core/.../mapping/PersistenceOccupancyGrid.kt`):
  - Added active temporary-clutter erasure while preserving high-persistence structural walls (`structuralHitThreshold = 8`) plus a rolling 3-snapshot rollback ring.
- **Branch-and-Bound Pose-Graph SLAM** (`core/.../mapping/SubmapAndPoseGraphSlam.kt`):
  - Added `BranchAndBoundPyramid2D`, `BranchAndBoundMatcher2D`, `PoseGraph2DOptimizer` (SE(2) LM with Huber robust kernel), and `PoseGraphSlamBackend`.
- **Multi-Frame BnB Relocalizer & Gimbal Yaw Compensation** (`core/.../mapping/MultiFrameBranchAndBoundRelocalizer.kt`, `VisualKeyframeIndex.kt`, `SlamV2ArchitectureTest.kt`):
  - Added multi-frame sweep fusion and optional gimbal-compensated visual prior (`cameraYawRad - gimbalYawRad`), plus `gimbalYawRad` JSON round-trip and query compensation in `VisualKeyframeIndex`.
- **Documentation**:
  - Updated [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md), `README.md`, and `README_EN.md`.

### Added — Wall-Start Escape, Narrow-Passage Planning, RPP & Elastic Recovery
- **Wall-Start Escape & Blacklist Clock Fix** (`core/.../planning/FrontierExplorer.kt`, `facade/NavigationController.kt`):
  - Added `findNearestPassableEscapeCell` BFS fallback when starting inside a non-lethal inflation halo next to a wall or dock.
  - Changed `NavigationController.blacklistFrontierTarget` default `atMs` to `null` so callers inherit `FrontierExplorer`'s internal clock.
- **Tiered Narrow-Passage Planning, RPP & Elastic Contact Recovery** (`core/.../planning/GotoRoutePlanner.kt`, `RegulatedPurePursuitController.kt`, `ElasticContactRecovery.kt`, `RppAndElasticRecoveryTest.kt`):
  - Added `flexibleNarrowPassage` mode to `GotoRoutePlanner` (`NARROW_HARD_RADIUS_M = 0.10m`, `NARROW_SOFT_RADIUS_M = 0.22m`, soft weight `3.2`).
  - Added `RegulatedPurePursuitController` (velocity-scaled lookahead, rotate-to-heading, curvature/clearance/approach regulation, and accel limiting).
  - Added `ElasticContactRecovery` for low-obstacle bumper patch injection, short backup, clearer-side detour turn, and consecutive-contact abort guard.
- **Documentation**:
  - Updated [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md), `README.md`, and `README_EN.md`.

### Changed — Dual-Battery Calibration & Continuous Local Tracking Rescue
- **Dual-Battery CV Taper & SoC Drift Guard** (`core/.../safety/DualBatteryPowerGovernor.kt`, `DualBatteryPowerGovernorTest.kt`):
  - Calibrated `chassisFullTaperCurrentA` to `0.28` A to accommodate real-hardware on-dock quiescent draw (~0.17–0.20 A) during 180s CV-taper full-charge detection.
  - Added off-shunt INA226 Coulomb-counter SoC drift guard (`busV == null || busV <= threshold + 0.3`) so drifted low SoC readings cannot falsely trigger low-battery auto-dock when bus voltage is healthy.
- **Continuous Local Tracking Rescue & Pose-Only Refinement** (`core/.../mapping/LidarRelocalizer.kt`, `SweepMapper.kt`, `NavigationController.kt`, `NavigationStabilityHardeningTest.kt`):
  - Added `LidarRelocalizer.relocalizeLocal` (top-3 local peak search on cached likelihood fields with `UNKNOWN` standing-footprint fallback and GN refinement).
  - Added `SweepMapper.refinePoseOnly` with an `acceptPose` innovation guard that updates `map <- odom` without mutating occupancy cells.
  - Extended `NavigationController.ingestSweepIfConsistent(..., allowMapWrite)` with `LOCAL_TRACK_RECOVERED` (`±0.35m / ±20°`), `POSE_REFINED_ONLY`, and `LOCAL_TRACK_REFINED` (`±0.25m / ±15°`) paths.
- **Documentation**:
  - Updated [`docs/POWER_AND_DOCKING.md`](docs/POWER_AND_DOCKING.md), [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md), `README.md`, and `README_EN.md`.

## [2026-12-16]

### Added — Dual-Battery Power Governor & Universal Roam-to-Relocalize Policy
- **Dual-Battery Power Governance** (`core/.../safety/DualBatteryPowerGovernor.kt`, `DualBatteryPowerGovernorTest.kt`):
  - Added `DualBatteryPowerGovernor` and `PhoneChargeSysfsCommand` (`CUT_USB`, `CHARGE_PHONE`, `BYPASS_FULL`) to coordinate Android phone + 3S Li-ion chassis power off-dock (60%/85% top-up hysteresis, 10s low-voltage sag debounce) and on-dock (phone bypass at `>= 99%`, 3S CV taper full-charge detection at `>= 12.55V && |I| <= 0.15A` held `180s` before requesting auto-undock).
- **Universal Roam-to-Relocalize Policy** (`core/.../navigation/planning/RelocalizationRoamPolicy.kt`, `RelocalizationRoamPolicyTest.kt`):
  - Added pure decision policy that runs stationary relocalization attempts first, then alternates LiDAR-clearance-gated forward steps (`0.35m`) and scan/avoidance rotations (`45°`/`70°`) while aborting immediately on safety stop, lift/tilt, or chassis voltage floor (`<= 10.5V`).
- **Documentation**:
  - Added [`docs/POWER_AND_DOCKING.md`](docs/POWER_AND_DOCKING.md), cross-referenced [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md), and synchronized `README.md` / `README_EN.md`.

### Changed — Autonomous Mind Think-Act-Speak, Privacy & Safety Hardening
- **Strict Think → Act → Speak Loop** (`core/.../personality/AutonomousMindLoop.kt`):
  - Disabled premature streaming TTS during LLM inference (`onSpeechSentence = null`) and ordered `executeFilteredActions` + working-memory recording strictly before `actuator.speak(...)` so Arthur never announces actions that are blocked by safety gates.
  - Routed `SetDormSentry`, `SetFollowMode`, `RunDormPatrol`, `PerformShow`, `ActiveReshoot`, and `PerformGesture` through `safetyBlockReason(...)` before wheel or gimbal actuation.
- **Voiceprint-Gated Privacy & Chassis Low-Battery Gate** (`core/.../personality/AgenticBrainProtocol.kt`, `AutonomousMindLoop.kt`):
  - Added `ownerVoiceEnrolled` to `AgentTurnRequest` (`ownerVoiceEnrolledProvider` on `AutonomousMindLoop`); when owner voiceprint is enrolled, `"unknown"` speakers are treated as privacy-restricted (`lastWeighInSummary` and `activeReminders` redacted).
  - Separated `phoneBatteryPercent`/`phoneCharging` from `chassisBatterySocPercent`/`chassisLowBattery` in `buildUserContextJson`, gating `allowAutonomousWheelMotion` when chassis SOC <= 20% or voltage <= 11.2V, and capping idle `SELF_WAKE` `freeSamplePoints` to 6.
- **Offline Negation/Deferral Guard** (`core/.../personality/OfflineIntentRouter.kt`):
  - Added `NEGATION_OR_DEFER_PREFIXES` (`isNegatedOrDeferred`) to prevent negated or deferred phrases from falsely triggering local fast-path home, patrol, or gimbal actions.
- **Tests & Documentation**:
  - Added unit tests in `PersonalityAgentTest.kt` for voiceprint privacy redaction, chassis low-battery wheel gating, and offline negation filtering.
  - Added [`docs/PERSONALITY_AND_MIND.md`](docs/PERSONALITY_AND_MIND.md) and synchronized `README.md` / `README_EN.md`.

### Added — Visual Keyframe Index & Core SLAM Hardening
- **Visual Keyframe Index & Anti-Poisoning Gate** (`core/.../mapping/VisualKeyframeIndex.kt`, `VisualRelocalizationTest.kt`):
  - Added 192-dim upper-65% illumination-normalized `VisualDescriptor` (ignoring lower-35% floor clutter), yaw-shifted `VisualKeyframeIndex` with JSON persistence, and `VisualRelocalizeGate` separating Tier-2 pose acceptance from high-confidence keyframe enrollment.
- **Documentation**:
  - Updated [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md) and synchronized `README.md` / `README_EN.md`.

### Changed — Core SLAM Basin & Multi-Frame Refinement
- **Coarse Wall Halo & Relaxed GN Acceptance** (`core/.../mapping/GaussNewtonScanMatcher.kt`):
  - Added 4-neighbor wall halo (`0.35f`) on the coarse pyramid level to widen the gradient attraction basin from ~10 cm to ~20 cm, and tuned `minAcceptGain = 0.25`, `minAcceptRatio = 0.01`.
- **Solid-Wall Ray-Pierce Filtering & Multi-Frame GN Refinement** (`core/.../mapping/LidarRelocalizer.kt`):
  - Added `hasOccupied4Neighbor()` filtering so isolated 1-cell noise specks do not trigger false ray-pierce penalties, set `rayPiercePenalty = 0.75` with `rayStepM = res.coerceAtLeast(0.04)`, and added Gauss-Newton refinement for the top-4 candidates in `relocalizeMultiFrame()`.

## [Unreleased] - 2026-12-15

### Added — Diagnostics Exporter & OTA Hardening
- **Sanitized Diagnostics & Event-Log Exporter** (`app/.../diagnostics/RobotDiagnosticsExporter.kt`):
  - Added pure `RobotDiagnosticsExporter` (`exportLogs` / `exportDiagnostics`) with explicit immutable `DiagnosticsSnapshot` / `EspDiagnostics` inputs.
  - Enforces strict redaction via `diagnosticText()` (`Redaction.text`) and guarantees no preferences, tokens, session tickets, user utterances, or model replies are exported.
- **Documentation**:
  - Added [`docs/DIAGNOSTICS_AND_OTA.md`](docs/DIAGNOSTICS_AND_OTA.md) and synchronized `README.md` / `README_EN.md`.

### Fixed — Remote OTA Status Mapping
- **Remote OTA HTTP Status Mapping** (`app/.../update/RemoteOtaServer.kt`):
  - Added `504 -> "Gateway Timeout"` status reason so upstream timeouts report proper HTTP 504 instead of falling back to `500 Internal Server Error`.

### Added — SLAM, Mapping & Firmware Safety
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
  - Retired `fm1828RequestStop()` and split `LIDARSTOP` out of `UsbRpc.h`; stop requests now fail closed with `LIDAR_STOP_RETIRED_5V_ALWAYS_ON` without writing `stoplds$` to UART1 (preventing hardware power-cycle latch on always-on 5V FM1828 modules).
