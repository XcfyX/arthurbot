# 2D LiDAR SLAM, Mapping & Safety Architecture

本文档说明 ArthurBot（`:core` 模块 `dev.mibot.core.navigation.mapping` 与 `firmware/motor-bench`）中 FM1828 360° 激光雷达的硬件安全约束、外参标定、运动去畸变、双层占据栅格建图与全局重定位架构。

---

## 1. FM1828 硬件供电与 `LIDARSTOP` 退役策略

- **硬件现实**：FM1828 激光雷达由外部 5V 降压轨常供电，模块本身没有软件电源开关。向 UART1 发送 `stoplds$` 会触发雷达内部停机锁存，直到物理断电重启才能恢复。
- **固件安全规则（`FM1828Device.h` / `UsbRpc.h`）**：
  - `fm1828RequestStop()` 已正式退役，**永远不会向 `Serial1` 发送 `stoplds$`**，直接返回 `false` 与原因码 `LIDAR_STOP_RETIRED_5V_ALWAYS_ON`。
  - `UsbRpc` 中的 `LIDARSTOP` 指令已与 `LIDARSTART` 拆分并直接拒绝，不触碰 UART1。

---

## 2. 外参标定与扫帧内运动去畸变（`LidarMountAndDeskew.kt`）

### 2.1 安装外参（`LidarMountExtrinsics`）

| 字段 | 含义 | `IDENTITY`（默认/仿真） | `MIBOT9_MEASURED`（参考底盘） |
| :--- | :--- | :---: | :---: |
| `forwardM` | 雷达光心相对底盘里程计中心的前向偏移 | `0.0` | `-0.020` m（`-20 mm`） |
| `leftM` | 雷达光心相对底盘里程计中心的左向偏移 | `0.0` | `-0.010` m（`-10 mm`） |
| `yawOffsetRad` | 雷达零度相对车体 `+X` 的偏航角 | `0.0` | `0.0` rad |
| `directionSign` | 扫描方向符号（`+1` CCW / `-1` CW） | `+1` | `+1` |

### 2.2 恒速运动去畸变与飞点滤波（`LidarSweepProcessor.extractBeams`）

1. **恒速去畸变（`deskewEnabled = true`）**：利用 `LidarSweep` 携带的 `sectorDtMs`（或 `sweepStartAtMs`）、`pairedPoseLinearMps`（来自固件 `linearMmS`）与 `pairedPoseAngularDps`，将单圈 ~200ms 内的每个扇区采样还原至参考帧底盘位姿，消除原地旋转或快速平移导致的墙体拖影。
2. **孤立飞点剔除（`filterFlyingPixels`）**：当某束激光与左右相邻有效光束的距离跳变均超过 `0.35 m`，且两侧邻居本身连续（间隔 `< 0.25 m`）时，判定为边缘擦边混合回波并予以剔除，防止虚假占障像素污染地图。

---

## 3. 占据栅格建图与双层动态叠加（`OccupancyGrid.kt`）

### 3.1 单帧内 HIT 优先去重

`integrateBeams(...)` 通过递增 `sweepStamp` 配合 `cellStamp` / `cellHitStamp` 数组，保证同一帧内多束光落入同一栅格时：
- **HIT 优先于 MISS**：若同一栅格既被穿过又被击中，仅记为一次 HIT，避免高频扇区重复加权导致薄墙被同帧后续射线抹除。
- **单调变更版本号（`mutationVersion`）**：每次栅格发生实质写入时自增，供下游重定位器缓存失效判断使用。

### 3.2 双层动态叠加层（`enableDynamicOverlay`）

加载已保存的静态基准地图进行重定位导航时（`NavigationController.loadSavedMapForRelocalization`）：
- **静态基准层（`staticBase`）**：保持加载时的只读基准地图结构，不被临时行人、椅子或动态障碍物覆写。
- **动态叠加层（`dynamicOverlay`）**：新观测到的临时障碍物写入叠加层，并在后续扫描中以每帧 `DYNAMIC_DECAY_PER_SWEEP = 0.96f` 指数衰减，临时障碍移走后自动消散；可通过 `exportStaticBaseInt8()` 单独导出纯净静态底图。

---

## 4. 静止驻留上限、薄墙匹配与多帧重定位

| 组件 | 核心机制 | 解决的问题 |
| :--- | :--- | :--- |
| **`SweepMapper`** | `maxStationarySweepsAtAnchor` 驻留上限（默认 `6` 帧） | 机器人在原地静止时停止向同一局部锚点无限叠加权重，防止局部墙体过度锐化锁死 |
| **`GaussNewtonScanMatcher`** | 粗尺度金字塔采用**最大值保留池化 + 4 邻域墙体光晕（`0.35f`）**，收紧验收基线为 `minAcceptGain = 0.25` / `minAcceptRatio = 0.01` | 在保留 5cm 薄墙的同时将梯度吸引域从 ~10cm 拓宽至 ~20cm，显著提升里程计漂移后的收敛成功率 |
| **`LidarRelocalizer`** | 基于 `grid.mutationVersion` 的 `CachedFields` 似然场缓存 | 避免每次重定位重复全图计算距离场，显著降低 CPU 开销 |
| **`LidarRelocalizer`** | `rayPiercePenalty = 0.75`（`hasOccupied4Neighbor` 实墙滤波，`rayStepM >= 0.04m`）+ `relocalizeMultiFrame` 前 4 候选帧 GN 精修 | 忽略孤立单格噪点对穿墙惩罚的误触发，并对多帧联合重定位的 Top-4 候选执行高斯-牛顿精修以锁定亚厘米级墙心 |

---

## 5. 视觉关键帧索引与防投毒门控（`VisualKeyframeIndex.kt`）

为解决纯 2D 激光雷达在对称走廊或地面杂物变化场景下的跨区误匹配，`:core` 新增纯 Kotlin 视觉粗召回与防投毒门控组件：

- **`VisualDescriptor`（192 维上视野光照归一化描述子）**：仅提取相机画面**上方 65%** 区域（`8×4` 网格 × 6 维特征：4 方向边缘梯度直方图 + 归一化局部亮度对比度 + 垂直梯度能量），主动忽略下方 35% 地面鞋子、椅腿等动态杂物，并自动拒绝全黑/遮挡帧。
- **`VisualKeyframeIndex`**：每张地图默认最多保存 `60` 个空间分布关键帧（间距 `0.40 m` / `28°`，满容时优先保留 `HOME` 锚点），支持水平列偏移（`±2` 列 ≈ `±19°`）的偏航补偿余弦检索与 JSON 序列化。
- **`VisualRelocalizeGate`（防投毒门控）**：严格区分「位姿采纳」与「关键帧入库」两级门槛——中度匹配（如视觉 `≥ 0.74`、雷达 `≥ 0.44`、位移偏移 `≤ 0.70 m`）允许用于当前定位，但仅高置信紧锚定匹配（视觉 `≥ 0.85`、雷达 `≥ 0.58`、命中率 `≥ 0.52`、偏移 `≤ 0.55 m` / `22°`）才允许写入关键帧库，防止对称墙面把漂移位姿污染进历史库。

---

## 6. 连续局部追踪救援与只改位姿精修（`LidarRelocalizer.relocalizeLocal` / `SweepMapper.refinePoseOnly` / `NavigationController`）

在已保存地图上行驶时，为避免单帧里程计打滑误报 `poseSuspect` 并将漂移涂抹进原图，`:core` 提供了三级连续局部追踪闭环：

1. **`LidarRelocalizer.relocalizeLocal`**：复用缓存似然场 `fieldsFor(grid)`，在先验位姿周围局部窗口（默认 `±0.90m / ±45°`）内执行「2 格 / 4° 粗搜 Top-3 峰值 → 1 格 / 2° 精搜 → 高斯-牛顿精修」，并支持当机器人脚下尚未建图（`UNKNOWN`）时安全回退采信该区域落脚点。
2. **`SweepMapper.refinePoseOnly`**：在只读底图模式下执行高斯-牛顿匹配并仅更新 `map <- odom` 与融合运动学状态，**绝不改写占据栅格**，同时支持 `acceptPose` 创新门控拦截分数退化匹配。
3. **`NavigationController.ingestSweepIfConsistent(..., allowMapWrite)`**：
   - 当得分低于一致性门槛时，先尝试 `±0.35m / ±20°` 局部相关追踪救援（`LOCAL_TRACK_RECOVERED`），救援失败再置位 `poseSuspect = true`。
   - 当 `allowMapWrite = false`（只读导航模式）时，依次执行 `refinePoseOnly`（`POSE_REFINED_ONLY`）与紧窗口 `±0.25m / ±15°` 局部追踪纠偏（`LOCAL_TRACK_REFINED`），持续抑制里程计漂移。

---

- **`RelocalizationRoamPolicy`（通用失位探索重定位）**：当原地重定位连续失败时，按「先原地尝试 → 激光雷达净空交替前行（`0.35m`）/ 旋转扫描（`45°`/`70°`）→ 急停/抱起/低电即时中止」安全探索恢复位姿（详见 [`docs/POWER_AND_DOCKING.md`](POWER_AND_DOCKING.md)）。

---

## 7. 窄通道规划、连续路径追踪与碰障弹性恢复

为提升室内窄间隙（如 24–35 cm 桌椅腿间距）的通行率与行驶平滑度，`:core` 新增并强化了以下规划与控制组件：

- **贴墙/在桩起跑脱困与黑名单时钟对齐（`FrontierExplorer.kt` / `NavigationController.kt`）**：当机器人从墙边或充电桩旁（处于膨胀光环内但非致命占障）启动探索时，`findNearestPassableEscapeCell` 会通过有限步 BFS 搜索最近可通行自由格作为距离场种子；`blacklistFrontierTarget(cell, atMs: Long? = null)` 缺省时自动沿用 `FrontierExplorer` 内部时钟，消除跨时钟源导致冷却误判。
- **窄通道分级膨胀（`GotoRoutePlanner.kt`）**：启用 `flexibleNarrowPassage = true` 时，采用 `NARROW_HARD_RADIUS_M = 0.10m` 硬核防撞 + `NARROW_SOFT_RADIUS_M = 0.22m` 软代价偏好（权重 `3.2`），既优先走宽敞通道，也能顺利穿过 30 cm 级窄门洞。
- **连续路径追踪器（`RegulatedPurePursuitController.kt`）**：实现前瞻点插值、大角度原地转向（`ROTATE_TO_PATH`）、曲率限速、近障代价缩放减速、终点进近减速及加减速限幅，输出平滑连续 `(vx, wz)` 速度指令。
- **弹性碰障绕行恢复（`ElasticContactRecovery.kt`）**：检测到低于雷达平面的低矮障碍物碰撞时，在前保险杠位置注入临时障碍栅格补丁，自动规划后退 `8–12 cm` 并朝净空更大一侧偏转 `35°` 绕行（超过 `maxConsecutiveContacts` 后安全中止）。

---

## 8. SLAM v2 核心组件（Batch 8）

为支持无贴纸长周期建图与全局闭环消漂，`:core` 新增以下纯 JVM SLAM v2 组件：

- **2D SE(2) EKF 位姿融合（`EkfPoseTracker2D.kt`）**：融合里程计相对增量预测与扫描匹配/视觉/标签观测，通过 3 自由度卡方 99% 马氏距离门限（`mahalanobisGateSq = 11.34`）拦截单帧跳变异常值。
- **双时间尺度持久占据栅格（`PersistenceOccupancyGrid.kt`）**：区分高频命中的结构墙体（`structuralHitThreshold = 8`）与临时杂物；在定位 `LOCKED` 且被干净射线穿透时加速擦除临时杂物（`transientEraseMultiplier = 2.5`），同时维护滚动 3 版本快照环（`maxRollingSnapshots = 3`）支持一键回滚。
- **多分辨率分支定界与位姿图回环（`SubmapAndPoseGraphSlam.kt`）**：实现 `BranchAndBoundPyramid2D` / `BranchAndBoundMatcher2D` 全局粗到精相关扫描匹配，以及带 Huber 鲁棒核的 `PoseGraph2DOptimizer`（SE(2) Levenberg-Marquardt）；`PoseGraphSlamBackend` 按空间间隔收集关键帧、检测回环并重建无重影地图。
- **多帧分支定界重定位与云台偏航补偿（`MultiFrameBranchAndBoundRelocalizer.kt`、`VisualKeyframeIndex.kt`）**：将最近 2–5 帧去畸变扫帧融合至最新车体系，结合结构墙层与可选的云台偏航补偿视觉先验（`cameraYawRad - gimbalYawRad`）完成重定位。

### 8.1 车轮打滑防重影保护（Batch 9）

为防止室内光滑地面打滑导致航向跳变并将旋转重影墙体写入底图，`:core` 在扫描匹配与入图闸门中增加了三层防护：

- **本地分支定界打滑恢复（`GaussNewtonScanMatcher.kt`、`ScanMatcher.kt`）**：`PoseRefinement` 新增 `scoredEndpoints`、`recoveredViaSlipSearch` 与 `meanHitProbability`。当局部高斯-牛顿收敛后的平均击中概率低于 `slipRecoveryTriggerMeanProb = 0.48`（超出 `±8°` 收敛盆地）且启用 `enableLocalSlipRecovery` 时，自动在 `±0.35m / ±35°` 窗口内触发缓存的 `BranchAndBoundPyramid2D` 粗到精搜索并接高斯-牛顿精修。
- **EKF 马氏门控与错配禁写闸门（`SweepMapper.kt`、`SweepGate.kt`）**：`SweepMapper` 接入可选 `ekfPoseTracker: EkfPoseTracker2D?` 与 `rejectMisalignedWrites`；普通匹配通过 EKF 卡方门限校验（异常置 `SweepDropReason.EKF_REJECTED`），已恢复打滑位姿则通过 `adoptSlipRecovery` 重置 EKF 基准避免误拒；未通过局部恢复且平均击中概率低于 `minWriteMeanHitProb = 0.35` 的扫帧在写入栅格前直接丢弃（`SweepDropReason.SCAN_MISALIGNED`）。

### 8.2 P0/P1 审计加固：对称峰值消歧、无锁回环快照与障碍写回（Batch 10）

- **对称走廊歧义拒识（`SubmapAndPoseGraphSlam.kt`、`MultiFrameBranchAndBoundRelocalizer.kt`）**：`BranchAndBoundMatcher2D` 跟踪与主峰相距 `> 0.40 m` 或 `> 25°` 的次优独立峰值（`secondBestScore`）；`MultiFrameBranchAndBoundRelocalizer` 通过 `minAmbiguityMargin = 0.04` 拒绝 180° 对称走廊误锁定（返回 `AMBIGUOUS_SYMMETRY_PEAK`）。
- **无锁位姿图优化与自定义原点（`SubmapAndPoseGraphSlam.kt`）**：`PoseGraphSlamBackend` 支持传入自定义 `originXM` / `originYM`，并提供 `snapshotGraph()`、`PoseGraphSlamBackend.solveSnapshot(...)` 与 `applyOptimizationResult(...)`，允许在互斥锁外执行回环检测与 LM 求解，避免阻塞实时遥测。
- **碰障栅格直接写回与窄通道一致性（`OccupancyGrid.kt`、`ElasticContactRecovery.kt`、`GotoRoutePlanner.kt`）**：新增 `OccupancyGrid.markCellOccupied(...)`（动态叠加层启用时优先写入叠加层以保护静态底图）；`ElasticContactRecovery` 直接将车头低矮障碍写入占据栅格；`GotoRoutePlanner.findNearestReachableGoal` 与 `isSegmentClear` 同步遵循 `flexibleNarrowPassage` 的 `0.10m` 硬核半径。

### 8.3 `NavigationController` SLAM v2 运行时接线（Batch 11）

- **配置开关（`NavigationConfig.kt`）**：新增 `ekfPoseFusionEnabled`、`poseGraphSlamEnabled`、`persistenceMapEnabled`（默认均 `false` 保持向后兼容）与 `persistenceMapConfig`。
- **端到端闭环接线（`NavigationController.kt`）**：
  - 将 `EkfPoseTracker2D` 接入 `SweepMapper`，并在 `loadSavedMapForRelocalization` 时按已加载地图尺寸/原点同步重建 `PersistenceOccupancyGrid` 与 `PoseGraphSlamBackend`。
  - 在 `processSweep` 中按 `relocalized` 状态驱动双时间尺度杂物擦除并同步回 `mapper.grid`，同时收集位姿图关键帧。
  - 新增 `adoptExternalRelocalizedPose(...)`、`extractDeskewedBeams(...)`、`relocalizeMultiFrameBnb(...)`、`optimizePoseGraphAndRebuildMap()`（锁外执行 `PoseGraphSlamBackend.solveSnapshot(...)`）、`commitVerifiedMapSnapshot(...)` 与 `rollbackMapSnapshot(...)`。
  - `SlamV2ArchitectureTest.navigationControllerWiresPersistenceErasureLockGateAndRollbackEndToEnd` 覆盖 `LOCKED` 态杂物擦除与快照回滚全链路。

### 8.4 重定位置信门控与差速窄走廊脱困顾问（Batch 13）

- **重定位置信门控（`RelocalizationConfidenceGate.kt`）**：采用迟滞状态机（`UNINITIALIZED` → `ACQUIRING` → `LOCKED` → `DRIFTED` → `LOST`），要求连续 `minConsecutiveLockFrames = 3` 帧空间一致的高置信假设才进入 `LOCKED` 态，拦截对称房间误锁与「绑架机器人」位姿跳变；匹配超时（默认 `3000ms`）或非有限读数自动 fail-closed（`requiresNavigationPause = true`）。
- **8 扇区差速窄走廊脱困顾问（`LidarCorridorEscapeAdvisor.kt`）**：面向 20×15cm 差速底盘只读分析 FM1828 8 扇区最小净空，按「通畅免脱困（`CLEAR_NO_ESCAPE`）→ 净空充足原地转向最宽扇区（`ROTATE_IN_PLACE_TO_OPEN`）→ 贴障窄角先短距保守倒车 `8–16cm` 再转向（`BACK_OUT_THEN_TURN`）→ 全向围死保持停机（`TRAPPED_HOLD_STOP`）」输出确定性建议。

### 8.5 边界通道净空综合评分器（Batch 14）

- **通道宽度与信息增益复合评分（`FrontierPassageClearanceScorer.kt`）**：面向 20×15cm 差速底盘，在候选边界点沿 4 对正交/对角轴（`0°/180°`、`45°/225°`、`90°/270°`、`135°/315°`）探测最小通行宽度，优先选择宽敞门洞与走廊，并对窄于 `minComfortableCorridorM = 0.36m` 的缝隙施加惩罚（`tightPassagePenalty = 2.5`）；同时防御 `NaN/Inf` 分数、越界及占障中心格。

## 9. 单元测试覆盖

核心算法逻辑由 `core/src/test/kotlin/dev/mibot/core/navigation/mapping/SlamUpgradeRegressionTest.kt` 覆盖验证，包含：
- 外参 180° 坐标系对齐与传感器原点偏移；
- 旋转运动去畸变还原墙体几何；
- 孤立边缘飞点过滤；
- 单帧 HIT 优先去重；
- 双层动态叠加层对静态底图的保护与自动衰减；
- 静止驻留写入上限；
- 薄墙粗尺度高斯-牛顿匹配与多帧重定位消歧。

视觉关键帧与防投毒门控由 `core/src/test/kotlin/dev/mibot/core/navigation/mapping/VisualRelocalizationTest.kt` 覆盖验证（全黑拒识、地面 35% 杂物抗干扰、偏航偏移检索、JSON 往返与对称走廊漂移拦截）；失位探索重定位策略由 `core/src/test/kotlin/dev/mibot/core/navigation/planning/RelocalizationRoamPolicyTest.kt` 覆盖验证；连续局部追踪与只改位姿创新门控由 `core/src/test/kotlin/dev/mibot/core/navigation/NavigationStabilityHardeningTest.kt` 覆盖验证；连续路径追踪、弹性碰障恢复与窄通道分级膨胀由 `core/src/test/kotlin/dev/mibot/core/navigation/planning/RppAndElasticRecoveryTest.kt` 覆盖验证；SLAM v2 持久地图、分支定界回环、EKF 马氏门控及云台视觉偏航补偿由 `core/src/test/kotlin/dev/mibot/core/navigation/mapping/SlamV2ArchitectureTest.kt` 覆盖验证；车轮打滑局部 BnB 恢复与极端打滑禁写保护由 `core/src/test/kotlin/dev/mibot/core/navigation/mapping/SlamSlipProtectionTest.kt` 覆盖验证。 重定位置信门控（对称房间跳变重置、±π 角度环绕、绑架降级与超时）由 `core/src/test/kotlin/dev/mibot/core/navigation/mapping/RelocalizationConfidenceGateTest.kt` 覆盖验证；差速窄走廊 8 扇区脱困决策由 `core/src/test/kotlin/dev/mibot/core/navigation/planning/LidarCorridorEscapeAdvisorTest.kt` 覆盖验证。 边界通道净空综合评分（宽门洞优先于窄缝、过滤 `NaN` 与越界/占障中心）由 `core/src/test/kotlin/dev/mibot/core/navigation/planning/FrontierPassageClearanceScorerTest.kt` 覆盖验证。

可通过以下命令在纯 JVM 环境下运行全部核心测试（无需连接实体硬件）：

```bash
./gradlew :core:test
```
