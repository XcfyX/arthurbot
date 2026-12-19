# Dual-Battery Power Governance & Roam-to-Relocalize Policy

本文档说明 ArthurBot（`:core` 模块）中的**双电池电源治理状态机**（`DualBatteryPowerGovernor`）与**通用失位探索重定位策略**（`RelocalizationRoamPolicy`），用于在无外部物理连线干扰的前提下管理手机与底盘 3S 锂电池协同供电，并在建图定位丢失时安全恢复全局位姿。

---

## 1. 双电池电源治理状态机（`DualBatteryPowerGovernor.kt`）

### 1.1 硬件供电拓扑与 sysfs 控制意图

在双电池供电拓扑下（充电桩 20V 直流输入与底盘 3S 锂电池经肖特基二极管 OR-ing 汇入降压供电轨，供 Android 手机与外设使用），`PhoneChargeSysfsCommand` 通过 `/sys/class/power_supply/battery/` 下的两个内核节点表达控制意图：

| 预设指令 | `input_suspend` | `charging_enabled` | 适用场景 |
| :--- | :---: | :---: | :--- |
| `CUT_USB` | `1` | `1` | 离桩正常运行、主动回充/离桩过程（切断 USB 取电，保护 3S 续航并避免回充前基准电压采样被手机负载拉低） |
| `CHARGE_PHONE` | `0` | `1` | 离桩应急补电（3S 充裕时为手机补电）或在桩双充阶段 |
| `BYPASS_FULL` | `0` | `0` | 在桩手机已满（`>= 99%`）或双满待命离桩阶段（旁路稳供手机、停止对手机电池涓流，避免夜间反复充放震荡） |

### 1.2 核心策略与迟滞/去抖门槛

`DualBatteryPowerConfig` 定义了全部可配置阈值：

1. **离桩正常与 3S→手机补电迟滞**：
   - 手机电量处于 `60%..100%` 时下发 `CUT_USB`（`OFF_DOCK_NORMAL`），最大化保留 3S 底盘动力续航。
   - 仅当手机电量低于 `60%`（`phoneTopUpStartPct`）且 3S 处于健康余量（SoC `> 30%` 且母线电压 `> 11.4V`）时，切换 `CHARGE_PHONE`（`OFF_DOCK_TOPPING_PHONE`），直到手机充至 `85%`（`phoneTopUpStopPct`）再切回 `CUT_USB`。
2. **持续低电自动触发回充（防瞬态压降误报）**：
   - **底盘单独低电（`NEED_DOCK_LOW_CHASSIS`）**：3S SoC `<= 20%`（且仅在母线电压缺省或 `<= 11.4V` 时采信，防止 INA226 库仑计离线漂移在 `> 12.2V` 健康电压下误触低电回充），或母线电压 `<= 11.1V` 并持续满 `10s`（`lowVoltageSustainMs`，过滤电机加速瞬态压降）。
   - **双低触发（`NEED_DOCK_DUAL_LOW`）**：手机 `< 50%` 且 3S 无法继续分电（`<= 30%`、`<= 11.4V` 或遥测不可用）。
3. **在桩 CV 尾流判满与自动离桩（`ON_DOCK_*`）**：
   - 在桩优先开启 `CHARGE_PHONE`，手机达 `99%` 后切入 `BYPASS_FULL`（`ON_DOCK_PHONE_FULL_CHARGING_3S`，回落至 `96%` 以下再复充）。
   - **3S 满电判据**：要求母线电压 `>= 12.55V` 且（存在电流遥测时）INA226 尾流 `|I| <= 0.28A`（针对实车在桩静态功耗约 `0.17–0.20A` 标定）持续稳定 `180s`（`chassisFullSteadyMs`），防止开路电压估算或浮充阶段误判满电；双满后保持 `BYPASS_FULL` 并发出 `shouldTriggerAutoUndock = true`（`ON_DOCK_BOTH_FULL_READY_UNDOCK`），直到真正进入 `UNDOCKING` 阶段才切换 `CUT_USB`。

---

## 2. 通用失位探索重定位策略（`RelocalizationRoamPolicy.kt`）

当机器人在已保存地图上发生冷启动、跨区搬动或定位丢失时，`RelocalizationRoamPolicy` 为定点导航、多地标巡检与自动回充提供统一的纯决策闭环：

1. **先原地、后探索**：首先连续发起 `stationaryAttemptsBeforeRoam` 次（默认 `2` 次）原地重定位尝试（`TryStationary`），避免无谓移动。
2. **安全门禁优先**：每次 `nextAction(...)` 均优先校验急停锁存（`SAFETY_STOP_ACTIVE`）、抱起/倾倒（`LIFTED_OR_TILTED`）、底盘电压下限（`<= 10.5V` 触发 `CHASSIS_VOLTAGE_FLOOR`）以及 `90s` 总超时（`ROAM_RELOC_TIMEOUT`）与 `8` 步上限（`ROAM_RELOC_MAX_STEPS`），任一越界立即中止。
3. **激光雷达净空交替探索**：利用前/左/右扇区最小净空，在前方净空 `>= 340mm`（`minForwardClearanceMm`）时交替执行 `0.35m` 安全前行（`MoveForward`）与 `45°` 扫描转向（`RotateInPlace`）；前方受阻时自动向净空更宽的一侧旋转 `70°` 脱困，一旦上游反馈 `relocalized = true` 立即收敛返回 `Localized`。

---

## 3. 温控与电源协同安全状态机（`ThermalPowerSafetyGovernor.kt`）

为防止高温运行、充电拖拽或低电失控造成硬件风险，`ThermalPowerSafetyGovernor` 统一仲裁手机与底盘 3S 电池的温控、电量、充电状态及外部急停信号，输出确定性安全模式（`PowerThermalMode`）：

| 运行模式 | 触发条件（含迟滞防抖） | 电机使能 / 限速 | 视觉采集 |
| :--- | :--- | :---: | :---: |
| `CRITICAL_HALT` | 外部急停、`NaN/Inf` 异常温度、手机 `>= 46.0°C`（回落 `<= 44.0°C` 解除）、手机 `<= 10%` 或底盘 `<= 10.2V` | 锁定（`0.0`） | 暂停（倍率 `4`） |
| `CHARGING_DESKTOP_ONLY` | 接入充电中（未触发严重故障时） | 锁定（`0.0`，防拉扯线缆） | 保持（限频时倍率 `2`） |
| `RETURN_HOME_CONSERVE` | 手机 `<= 20%` 或底盘 `<= 10.8V`（恢复需 `+3%` / `+0.25V` 迟滞） | 允许（`0.60`，置位 `mustReturnHome`） | 暂停（倍率 `3`） |
| `THERMAL_THROTTLE` | 手机 `>= 42.0°C`（回落 `<= 40.0°C` 解除） | 允许（`0.65`） | 保持（倍率 `2`） |
| `NOMINAL` | 全部指标正常 | 允许（`1.0`） | 正常（倍率 `1`） |

远端告警标记（`shouldNotifyWechat`）仅在关键状态迁移时置位一次，避免重复状态刷屏；`reset()` 可重置全部锁存迟滞标志。

---

## 4. 单元测试覆盖

上述策略均位于纯 JVM `:core` 模块，可在无实体硬件环境下运行单元测试验证：

- `core/src/test/kotlin/dev/mibot/core/safety/DualBatteryPowerGovernorTest.kt`：覆盖离桩断 USB、60%/85% 补电迟滞、10s 瞬态压降过滤、双低触发回充、回充过程保电、在桩旁路及 `12.55V / <=0.28A / 180s` 实车静态尾流判满离桩，以及健康母线电压下屏蔽库仑计 SoC 漂移误报。
- `core/src/test/kotlin/dev/mibot/core/navigation/planning/RelocalizationRoamPolicyTest.kt`：覆盖原地重定位优先、前行/转向交替探索、受阻避让转向以及急停/抱起/低电即时中止。
- `core/src/test/kotlin/dev/mibot/core/safety/ThermalPowerSafetyGovernorTest.kt`：覆盖正常态、充电锁电机、急停最高优先级、高温迟滞防抖、极端高温/低电停机与仅迁移告警、`NaN` 温度 fail-closed 及 `reset()` 重置。

```bash
./gradlew :core:test
```
