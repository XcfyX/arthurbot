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
| **`GaussNewtonScanMatcher`** | 粗尺度金字塔采用**最大值保留池化（max-preserving pooling）** | 防止 5cm 栅格下的单像素薄墙在粗尺度下采样时被平均稀释而丢失梯度 |
| **`LidarRelocalizer`** | 基于 `grid.mutationVersion` 的 `CachedFields` 似然场缓存 | 避免每次重定位重复全图计算距离场，显著降低 CPU 开销 |
| **`LidarRelocalizer`** | `rayPiercePenalty = 0.85` 射线穿墙惩罚 + `relocalizeMultiFrame` | 惩罚“光束穿透已知实墙”的伪匹配，并在对称走廊/房间中通过多帧位姿运动联合消歧 |

---

## 5. 单元测试覆盖

核心算法逻辑由 `core/src/test/kotlin/dev/mibot/core/navigation/mapping/SlamUpgradeRegressionTest.kt` 覆盖验证，包含：
- 外参 180° 坐标系对齐与传感器原点偏移；
- 旋转运动去畸变还原墙体几何；
- 孤立边缘飞点过滤；
- 单帧 HIT 优先去重；
- 双层动态叠加层对静态底图的保护与自动衰减；
- 静止驻留写入上限；
- 薄墙粗尺度高斯-牛顿匹配与多帧重定位消歧。

可通过以下命令在纯 JVM 环境下运行全部核心测试（无需连接实体硬件）：

```bash
./gradlew :core:test
```
