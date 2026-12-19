<p align="center">
  <img src="docs/images/arthurbot-banner.svg" alt="ArthurBot Banner" width="100%" />
</p>

<h1 align="center">ArthurBot（阿瑟）— 给你的 AI 和「大肥鱼」装上一副会跑、会看、有表情的实体身体</h1>

<p align="center">
  <b>简体中文</b> | <a href="README_EN.md">English</a>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-blue.svg" alt="License: GPL v3"></a>
  <a href="https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml"><img src="https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml/badge.svg" alt="Core CI"></a>
  <img src="https://img.shields.io/badge/Hardware-ESP32--S3%20%2B%20Android-brightgreen.svg" alt="Hardware">
  <img src="https://img.shields.io/badge/PCB-JLCPCB%20100x100mm%204--Layer-orange.svg" alt="JLCPCB 4-Layer">
</p>

---

## 为什么会折腾出这台小车？

最近大家都在电脑里养**「大肥鱼」**（DeepSeek Harness / 鲸鱼娘）、养**「小龙虾」**（OpenClaw），给它们写人设、装记忆、配插件。但不管聊得多热乎，它们始终被关在聊天框和屏幕桌宠里——你一合上笔记本，它就消失了。

**ArthurBot（阿瑟）** 就是为了打破这层玻璃屏而生的：**找一台吃灰的旧安卓手机（比如我桌上的小米 9），横着绑在单轴云台上当“脸”和“大脑”，背后用铜柱架起一块 10×10cm 的四层主背板、蓝皮 3S 锂电池和四个带编码器的橡胶小轮，顶上再顶一顶黑色的 360° 激光雷达“小礼帽”。**

当你把它放在书桌上（或者像调试时那样架在一个小瓶子上让四轮悬空），那对粉紫色的发光大眼睛亮起来、转过头看着你眨眨眼的时候，它就不再是一段冷冰冰的代码，而是一个真的住在你屋里的赛博小搭子。

<p align="center">
  <img src="docs/images/arthurbot-hero.webp" alt="ArthurBot 桌面实机概念照" width="88%" />
</p>

你可以直接拿它当**「大肥鱼」的实体具身身体**，也可以接 OpenClaw、DeepSeek、Qwen、Claude、Gemini 或任何 OpenAI 兼容的本地/云端大模型——让它听你说话、看你的房间、记住东西放哪儿、主动巡逻，甚至自己编新表情和三联小剧场逗你乐。

> **我们的铁律：大模型负责有趣，确定性代码 + 硬件保险丝负责保命。**  
> 永远不要指望写几句 Prompt 就能拦住大模型发疯把车开下桌子。ArthurBot 在硬件层上了 **4A 总保险 + 双路 2A 电机保险 + 250ms 固件看门狗**，在软件 `:core` 层把急停锁存、死人开关防误重启、Fail-Closed 许可全部写死，并用 **2,228 个 JVM 单元测试**持续看门。

---

## 整机长什么样？硬件与 BOM 清单

没有硬件也能先用 `./gradlew :core:test` 在纯仿真模式玩转全部安全与运动逻辑；如果你想亲手攒一台实车，下面是经过实测验证的完整硬件结构：

### 整机解剖（从上到下、从前到后）
1. **顶部的“小礼帽”（360° 激光雷达）**：`FM1828` 黑色圆柱激光雷达，用铜柱架在整车最高处，视野无遮挡，负责室内建图与避障。
2. **最前面的“脸和脖子”（旧手机 + 单轴云台）**：旧 Android 10+ 手机（参考小米 9）横屏固定在白色的 **Philips DLK35102** 锥形水平云台上，OLED 黑屏亮起 60fps 粉紫双眼，左右 ±90° 转头看人。
3. **中层“脊柱与神经”（AETHER-01 集中式背板）**：100×100mm 四层定制背板，插着 `ESP32-S3-DevKitC-1`、两块 `AT8236` 电机驱动、`MPU6050 (GY-521)` 陀螺仪、可选 `INA226` 电流计与 5V/3.3V 降压电源板。
4. **底层“心脏与四肢”（3S 电池 + 四轮编码器底盘）**：蓝皮 3S 锂电池藏在底盘中段，四个白色电机座托着 4 颗带正交霍尔编码器的减速电机和粗纹橡胶轮，六芯彩虹线整齐插回背板。

### 核心物料清单（BOM）

| 类别 | 推荐型号 / 规格 | 数量 | 实测说明与避坑建议 |
| :--- | :--- | :---: | :--- |
| 脸屏与大脑 | 旧 Android 10+ 手机（参考小米 9 / Mi 9） | 1 | OLED 屏效果最好（纯黑背景无背光漏光）；带蓝牙 5.0 |
| 头部水平云台 | 单轴偏航云台（参考 **Philips DLK35102**） | 1 | 仅水平偏航 ±90°，手机横屏用扎带或夹具稳固固定 |
| 底盘主控 | **ESP32-S3-DevKitC-1**（44 针） | 1 | 跑 `firmware/motor-bench/`，负责 24kHz PWM、PCNT 编码器与看门狗 |
| 电机驱动 | **AT8236** 双路直流 H 桥驱动模块 | 2 | 每块驱动 2 个轮子；默认 **24kHz Drive-Brake**，安静且低速有力 |
| 四轮编码器电机 | 直流减速电机 + 霍尔正交编码器（JST ZH 6P） | 4 | 7 PPR × 4 边沿 × 100:1 = 理论 **2,800 CPR**（实测基准 `19.7104 counts/mm`，有效轮径 ~45.2mm） |
| 激光雷达 | **FM1828** 360° 激光雷达 | 1 | 3.3V UART 通信，用铜柱垫高至车顶无遮挡平面 |
| 姿态传感器 | **MPU6050（GY-521 模块）** | 1 | I2C 地址 `0x68`，直针向下插入背板，用于转向闭环（`YawControl`） |
| 功率监测（选装） | **INA226**（R002 `0.002Ω` 分流模块） | 0 或 1 | 串在电池总正极测整车电流；不装时用 20AWG 4A 旁路线短接 J29 |
| 电池与降压 | **3S 锂电池（带 BMS）** + 5V/3.3V 降压板（参考鹿小班） | 1 套 | 电池直供电机母线，降压板用 7 根 22AWG 独立线回供 5V/3.3V/GND |
| 三级过流保险 | **4A 总保险 ×1** + **2A 驱动支路保险 ×2**（≥32VDC） | 3 套 | 外置保险座，绝不让开发板或锂电池硬扛堵转电流 |
| 结构与辅料 | 底盘亚克力/铝板、M3 铜柱（10mm/15mm）、20AWG/22AWG 软线 | 1 套 | 背板孔组 `86×58mm`；动力线用 20AWG，绝不用细杜邦线跑大电流 |

> 完整背板接插件、排母、JST 座子与线材采购清单见 [`hardware/lceda-backplane-v1/BOM.md`](hardware/lceda-backplane-v1/BOM.md)（新增接插件与辅料预算约 100–180 元/套，不含复用模块与打板费）。

---

## 嘉立创（JLCPCB / 立创 EDA）背板开源与打板指南

为了告别满车飞线和杜邦线松动，我们把 **AETHER-01 集中式主背板 V1** 的立创 EDA 专业版工程、Gerber、BOM、原理图、1:1 实尺寸纸样和三页中文彩色装配图全部开源在 [`hardware/lceda-backplane-v1/`](hardware/lceda-backplane-v1/) 目录下！

<p align="center">
  <img src="hardware/lceda-backplane-v1/output/preview/PCB_top.png" alt="AETHER-01 PCB Top View" width="48%" />
  <img src="hardware/lceda-backplane-v1/output/preview/assembly_2.png" alt="AETHER-01 Color Harness Assembly" width="48%" />
</p>

> ⚠️ **硬核开源避坑声明（下单打板前必看！）**  
> 本目录开源的 **V1 背板（AETHER-01）属于已验证通断与几何净空的首件工程候选**，实车装配中已确认存在两处待修订项：**① `AT8236` 排母存在镜像方向问题尚未修订；② 实际采样电阻（R010）接地回路需按你手头模块复核。**  
> 因此**请勿把现成 Gerber 直接盲目下单重打**——建议先用 **立创 EDA 专业版** 打开 [`project/AETHER01_POWER_V1.epro2`](hardware/lceda-backplane-v1/project/AETHER01_POWER_V1.epro2)，按你手头 AT8236 实物核对并修正排母方向后，再重新导出 Gerber 到嘉立创下单！

### 嘉立创打板推荐参数（刚好卡 10×10cm 免费券档位）

| 打板项 | 推荐参数 | 说明 |
| :--- | :--- | :--- |
| **板子尺寸** | `100 × 100 mm` | 正好卡在嘉立创 10×10cm 免费打样上限内（是否免单以账户领券规则为准） |
| **层数与板材** | **4 层板** / FR-4 | 内层完整地铜 + 大电流动力层（`VM_LEFT ≥ 3mm`、`VBAT ≥ 2.7mm`） |
| **板厚与铜厚** | `1.6 mm` / 外层 `1 oz`、内层 `0.5 oz` | 适配 3.4mm 焊脚直立 JST ZH 座与整板 4A 连续设计负载 |
| **表面工艺** | 常规 **OSP** 或 喷锡（HASL） | 全插件手工焊接，无细间距贴片芯片，新手一把电烙铁就能焊完 |
| **工程与制造文件** | 立创 EDA 专业版工程：[`.epro2`](hardware/lceda-backplane-v1/project/AETHER01_POWER_V1.epro2)<br>Gerber 参考包：[`AETHER01_POWER_V1_Gerber.zip`](hardware/lceda-backplane-v1/output/gerber/AETHER01_POWER_V1_Gerber.zip)<br>原生原理图：[`Schematic_native.pdf`](hardware/lceda-backplane-v1/output/pdf/Schematic_native.pdf)<br>1:1 打印纸样：[`MiBot9_Backplane_V1_mounting_1to1.pdf`](hardware/lceda-backplane-v1/output/pdf/MiBot9_Backplane_V1_mounting_1to1.pdf)<br>三页中文装配图：[`AETHER01_Chinese_Assembly.pdf`](hardware/lceda-backplane-v1/output/pdf/AETHER01_Chinese_Assembly.pdf) | 下单前先 100% 原比例打印 1:1 纸样比对底盘孔距（`86×58mm`）与模块净空 |

---

## 电源树拓扑与 ESP32-S3 引脚定义

<p align="center">
  <img src="hardware/lceda-backplane-v1/output/preview/power-wiring.svg" alt="Power Wiring Diagram" width="92%" />
</p>

> **防反灌红线**：用 USB 线连电脑给 ESP32-S3 烧录/调试时，**务必先拔掉 3S 电池并拔下外部 5V 跳帽（JP1）**，严禁外部 5V 与电脑 USB 5V 并联反灌！

### ESP32-S3 GPIO 引脚映射（与 `firmware/motor-bench/motor_bench/Config.h` 100% 同步）

| 功能分组 | 信号 | ESP32-S3 GPIO | 固件约定与说明 |
| :--- | :--- | :--- | :--- |
| **左前轮 (LF)** | 电机 `IN1 / IN2` | `GPIO10` / `GPIO11` | `inverted = false` |
| | 编码器 `A / B` | `GPIO39` / `GPIO40` | 正转计数必须为正 |
| **左后轮 (LR)** | 电机 `IN1 / IN2` | `GPIO41` / `GPIO42` | `inverted = false` |
| | 编码器 `A / B` | `GPIO1` / `GPIO2` | 正转计数必须为正 |
| **右前轮 (RF)** | 电机 `IN1 / IN2` | `GPIO17` / `GPIO18` | `inverted = true`（对称安装反向） |
| | 编码器 `A / B` | `GPIO15` / `GPIO16` | 与同轮电机保持相同反向位 |
| **右后轮 (RR)** | 电机 `IN1 / IN2` | `GPIO6` / `GPIO7` | `inverted = true`（对称安装反向） |
| | 编码器 `A / B` | `GPIO4` / `GPIO5` | 与同轮电机保持相同反向位 |
| **I2C 传感器** | `SDA / SCL` | `GPIO8` / `GPIO9` | 挂载 MPU6050 (`0x68`) + INA226 (选装) |
| | `MPU_INT / INA_ALERT` | `GPIO38` / `GPIO47` | 中断与告警脚 |
| **UART 扩展** | `TX / RX` | `GPIO12` / `GPIO13` | 3.3V TTL（接 FM1828 雷达等） |
| **预留舵机口** | `SERVO1 / SERVO2` | `GPIO14` / `GPIO21` | 5V 供电、3.3V 信号（硬件预留） |

*完整 44 针限制与六芯电机色序（红 M2 / 黑 3.3V / 黄 B / 绿 A / 蓝 GND / 白 M1）详见 [`hardware/lceda-backplane-v1/pin-table.md`](hardware/lceda-backplane-v1/pin-table.md) 与 [`assembly.md`](hardware/lceda-backplane-v1/assembly.md)。*

---

## FM1828 360° 激光雷达与雷达板接线指南（¥20 级拆机雷达）

顶上那顶黑色“小礼帽”用的是**科沃斯 DEEBOT 扫地机拆机雷达 FM1828**（二手市场 ¥20 左右就能淘到，性价比极高），直接接在 AETHER-01 背板的 `J15` 独立串口上：

| 参数 / 接线项 | 实测规格与说明 |
| :--- | :--- |
| **雷达板焊盘** | 常见 4 焊盘 `GND / TX / RX / VCC`（**焊前务必用万用表核对针序**，勿仅凭照片盲焊） |
| **供电红线（关键！）** | 铭牌 **5V / 0.35A**，必须从 5V 降压轨单独取电（预留 ≥1A 启动余量），**严禁接背板 `J15.1` 的 3.3V**！ESP32 与雷达必须共地 |
| **串口与帧协议** | **3.3V TTL UART，`460800 8N1`**；每帧 62 字节（`FA` 帧头 + 索引 `A0..F9` + 转速 + 16 点距离 mm + 校验和），每圈 **1,440 点（0.25° 分辨率）**，约 4.5–5 Hz |
| **V1 背板 J15 反接说明** | AETHER-01 V1 丝印标 `J15.3=GPIO12(TX)`、`J15.4=GPIO13(RX)`，但实测 V1 板焊反；固件已默认软件互换为 `RX=GPIO12 / TX=GPIO13`（实测 100% 满帧扫图）。若你重焊或改 V2 板，编译加 `-DMIBOT_FM1828_RX_PIN=13 -DMIBOT_FM1828_TX_PIN=12` 即可 |
| **启用与安全停机策略** | 编译加 `-DMIBOT_FM1828_ENABLED=1` 开启驱动；默认开机不自启，由 App 发送 `$` → 2s 后发 `startlds$` 启动。因 5V 常供电雷达收到 `stoplds$` 会锁死至物理断电，固件已正式退役 `LIDARSTOP` / `stoplds$`（统一拒绝并返回 `LIDAR_STOP_RETIRED_5V_ALWAYS_ON`） |
| **免 USB 几何标定** | 支持通过 `POST /api/lidar/map/config` 写入安装偏移（`forwardMm` / `leftMm` / `yawMilliDeg` / `direction: +1|-1`）并持久化至 NVS，直接驱动局部占据栅格（`FM1828LocalGrid`）、前向障碍物保护（`FM1828ObstacleGuard`）与位姿-扫描同拍融合 |

---

## 手把手组装与点亮 5 步走

### Step 1：打印纸样、焊背板与机械装配
1. 关闭缩放 100% 打印 [`1:1 纸样`](hardware/lceda-backplane-v1/output/pdf/MiBot9_Backplane_V1_mounting_1to1.pdf)，核对 `100×100mm` 板框与 `86×58mm` 安装孔。
2. 焊接背板时先焊 `RN1`（8×10k 共端排阻），再把排母套在 ESP32-S3 和 AT8236 上对齐点焊后拔下模块焊满；四个 `JST ZH 6P` 电机座**焊前先插上原装六芯线比对色序**。
3. 固定四轮电机（车体坐标系 **`+X` 朝前、`+Y` 朝左、`+Z` 朝上**），用 M3 铜柱架起背板与雷达；**ESP32-S3 天线区上下保持净空**，别压金属板或粗线束；最后把水平云台（DLK35102）和旧手机装在车头正中。

### Step 2：空载查短路与低压试电（别跳过！）
1. **不插任何模块！** 用万用表蜂鸣档确认 `VBAT`、`5V`、`3.3V` 对地和两两之间均无短路。
2. 接 3S 电池（经 4A 总保险）测降压板确为稳定 `5.0V` 与 `3.3V`，随后**断电**再插上 ESP32-S3、AT8236（带两路 2A 保险）和 MPU6050。

### Step 3：刷写 ESP32-S3 固件
1. 复制并配置 `firmware/motor-bench/motor_bench/CommSecrets.example.h` 与 `WifiSecrets.example.h`（切勿提交真实密码）。
2. 用 Arduino CLI 或 PlatformIO 烧录 `firmware/motor-bench/motor_bench/motor_bench.ino`（烧录前先跑 `firmware/motor-bench/tests/` 里的 C++ 宿主机安全单测）。

### Step 4：把小车架在杯子/盒子上做「四轮离地首测」
1. **务必让四个轮子完全悬空离地**，手放总开关上随时可断电。
2. 逐轮低速点动 `LF / LR / RF / RR`，确认：① 正指令向前滚；② 编码器计数正增长；③ 按 `STOP` 或松手后 250ms 内立即刹停。

### Step 5：给旧手机装 App，让「大肥鱼」或你的 AI 上身
1. **零硬件先跑核心测试（只需 JDK 17+）**：
   ```bash
   git clone https://github.com/XcfyX/arthurbot.git
   cd arthurbot
   ./gradlew :core:test   # Windows 用 .\gradlew.bat :core:test
   ```
2. **准备本地配置与端侧语音依赖**：
   ```bash
   cp local.properties.example local.properties
   ```
   填写 `sdk.dir`，并从 [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0）获取 `sherpa-onnx-2.0.3.aar` 放到 `app/libs/`（已加入 `.gitignore`）。
3. **编译安装 Debug APK**：
   ```bash
   ./gradlew :app:assembleDebug
   ```
4. 打开手机上的 ArthurBot → 蓝牙/Wi-Fi 连上底盘与云台 → 在设置/远程配置页填入你的**「大肥鱼」/ OpenClaw / DeepSeek / 任意 OpenAI 兼容 API** → 放回桌面，喊它一声，它就活过来了！

---

## 软件核心功能详解（它到底有多聪明、多好玩？）

<p align="center">
  <img src="docs/images/arthurbot-expressions.webp" alt="ArthurBot 60fps 表情与大肥鱼矢量道具展示" width="88%" />
</p>

### 1. 给「大肥鱼」/ OpenClaw / 任意大模型 Agent 当实体身体
- **OpenAI 兼容接入 + 严格「先想 → 再做 → 再说」闭环**：填上你的 DeepSeek / OpenClaw / 本地 Ollama / 任意 OpenAI 兼容接口即可“上身”；`AutonomousMindLoop` 严格按 `Think → Act → Speak` 串行校验执行，杜绝动作未过门禁前抢跑播报。
- **结构化具身技能协议（Canonical Skill）**：模型不直接碰电机 PWM，而是输出受控动作（前进/转向/云台转头/拍画面看世界/多地标巡检/说话/换表情），由运行时统一鉴权、排队、打断与回执。
- **断网 / 离线兜底**：支持端侧意图路由（`OfflineIntentRouter`）与无模型安全降级——断网也能听懂基本指令，云端超时绝不胡乱猜词乱跑。

### 2. 60fps 有生命感的交互脸 + 24kHz 程序化微音效
- **动态表情与互动矢量道具**：内置 **18 种待机表情** + **19 种 60fps 实时互动矢量道具**（`FaceVectorPropsRenderer`），支持 `GAZE_TRACK` 眼神追随、眨眼与呼吸微动。
- **AI 自己造表情、自己排“小剧场”**：大模型可以现场发明新参数化表情与矢量涂鸦（`CustomExpressionRegistry`），还能把「台词 + 表情 + 云台/底盘编舞 + 旋律（`playMelody`）」打包成沉浸式**三联小剧场**（`CustomEmbodiedShow`）。
- **24kHz 程序化机器人微音效（`ArthurSoundSynthesizer`）**：无需外部音频素材包，实时合成思考嘀咕、开心啾啾、好奇、警示等 10 种细腻机器人拟声。

### 3. 长期记忆、连续驱力与空间感知
- **记忆与连续性格**：内置工作记忆、中文 2-gram 召回与模糊去重、连续能量/情绪驱力、夜间睡眠记忆整合与用户规则记忆（`UserRule`）。
- **语义物体地图 & 物品移动侦探**：VLM 看到水杯、快递、耳机等物体会自动标注到 `SemanticObjectMap`，下次发现东西被挪走还能触发 `ObjectMoveEvent` 当一把小侦探。
- **2D 激光雷达 SLAM 与视觉防投毒重定位**：支持 FM1828 外参标定（`LidarMountExtrinsics`）、扫帧内恒速去畸变与飞点过滤、单帧 HIT 优先去重、双层动态障碍物叠加（保护静态底图并自动衰减）、静止驻留上限、4 邻域墙体光晕高斯-牛顿匹配、实墙射线穿透惩罚、多帧联合重定位精修与连续局部追踪救援（`relocalizeLocal` / `refinePoseOnly`），以及上视野 192 维视觉关键帧索引与 `VisualRelocalizeGate` 防投毒门控（详见 [`docs/SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md)），并配套通用失位探索重定位策略 `RelocalizationRoamPolicy`（[`docs/POWER_AND_DOCKING.md`](docs/POWER_AND_DOCKING.md)）、贴墙起跑脱困（`FrontierExplorer`）、窄通道分级膨胀规划（`GotoRoutePlanner`）、连续路径追踪（`RegulatedPurePursuitController`）与弹性碰障恢复（`ElasticContactRecovery`），以及 SLAM v2 核心组件（`EkfPoseTracker2D`、`PersistenceOccupancyGrid`、`BranchAndBoundMatcher2D` / `PoseGraphSlamBackend`、`MultiFrameBranchAndBoundRelocalizer`、`VisualKeyframeIndex` 云台偏航补偿、车轮打滑防重影保护、对称峰值消歧/无锁回环快照加固、`NavigationController` 运行时接线与端到端回滚验证，`RelocalizationConfidenceGate` 置信门控、`LidarCorridorEscapeAdvisor` 差速窄走廊脱困顾问，以及 `FrontierPassageClearanceScorer` 边界通道净空评分器）；配合手机环境光/节拍监听（`AmbientEnvSensorMonitor`）、端侧 MiDaS 深度估计与 EfficientDet-Lite0 目标检测。
- **多成员识别、隐私隔离与「先想 → 再做 → 再说」心智闭环**：内置端侧轻量声纹（`SpeakerVerifier`）与本地人脸参考照预筛框架，在已注册主人声纹时对 `unknown` 及非主人说话人自动屏蔽私人提醒与称重摘要；`AutonomousMindLoop` 强制按 `Think → Act → Speak` 串行校验并全量接入 `safetyBlockReason` 安全门禁，配合底盘低电门控与离线否定语境过滤（详见 [`docs/PERSONALITY_AND_MIND.md`](docs/PERSONALITY_AND_MIND.md)）。

### 4. 2,228 个 JVM 单测守护的确定性安全核心（`:core`）
- **`STOP` 绝对优先**：随时急停立刻打断在途任务、同时刹停底盘与云台，并锁存 `motionStopLatch` 直到显式本地恢复。
- **死人开关防误重启（`MotionHandoff`）**：按住控制时遇到 STOP、故障或固件重启，即使故障解除，不松手重新按绝不突然前冲。
- **250ms 固件租约看门狗（`CountGoalDriver` / `CountGoalTask`）**：每条有限距离运动帧都绑定固件时钟绝对过期时间，断连或丢包自动刹停并如实上报 `LOST / FEEDBACK_STALE`。
- **自主闭环与异常回滚（`AutonomousLoop`）**：严格按 `Sense → Plan → Act → Observe` 推进，每一步都过 `SafetyGate`，停滞或执行异常自动下发回滚 `STOP`。
- **双电池与温控协同电源治理（`DualBatteryPowerGovernor` / `ThermalPowerSafetyGovernor`）**：统筹手机与 3S 锂电池充放电与旁路稳供（离桩 60%/85% 补电迟滞、10s 低压去抖、在桩 CV 尾流 `12.55V / ≤0.28A / 180s` 判满自动离桩与库仑计 SoC 漂移防护），并统一仲裁手机温度、电量、充电锁轮（`CHARGING_DESKTOP_ONLY`）与急停 fail-closed 保护（详见 [`docs/POWER_AND_DOCKING.md`](docs/POWER_AND_DOCKING.md)）。

| 目录 / 模块 | 说明 |
| :--- | :--- |
| `hardware/lceda-backplane-v1/` | AETHER-01 四层集中式背板立创 EDA 工程、Gerber、BOM、原理图、1:1 纸样与三页中文装配图 |
| `firmware/` | ESP32-S3 固件（`motor-bench`）、`Config.h` 引脚配置、BLE/Wi-Fi W1 协议与 C++ 宿主机单元测试 |
| `core/` | 纯 JVM/Kotlin 核心安全门禁、双链路接管、运动控制、传感器融合与 2,228 个仿真单元测试 |
| `app/` | Android 客户端（去个性化后的 Arthur 交互框架、60fps 表情与音效、视觉感知、蓝牙/Wi-Fi 与云台控制） |
| `host/` | 纯 JVM 远程宿主机服务与配置路由模块（零第三方传输依赖） |
| `docs/` & `CHANGELOG.md` | 架构与技术文档（[`SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md)、[`DIAGNOSTICS_AND_OTA.md`](docs/DIAGNOSTICS_AND_OTA.md)、[`PERSONALITY_AND_MIND.md`](docs/PERSONALITY_AND_MIND.md)、[`POWER_AND_DOCKING.md`](docs/POWER_AND_DOCKING.md)）及 [`CHANGELOG.md`](CHANGELOG.md) 变更记录 |

---

## 安全与免责声明

本项目涉及真实 3S 锂电池供电、直流电机驱动、激光雷达及机械云台控制，存在电气与机械物理风险。**严禁跳过保险丝、空载测短路和四轮离地测试环节直接落地运行。** 本项目依据 GNU GPL-3.0 协议按“现状（AS IS）”提供，不附带任何明示或暗示的担保；一切打板、焊接、组装与运行风险均由使用者自行承担。安全漏洞请按 [`SECURITY.md`](SECURITY.md) 私密上报。

## 开源协议与贡献

- **协议**：**[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**。欢迎复刻、魔改背板或给你的 AI 装上实体身体；基于本项目的修改或衍生分发须同样以 GPL-3.0 开源。
- **贡献**：欢迎提 Issue 与 PR（特别是改进 V2 背板、适配新底盘或新表情道具！），提交前请阅读 [`CONTRIBUTING.md`](CONTRIBUTING.md) 并确保 `./gradlew :core:test` 全绿。
