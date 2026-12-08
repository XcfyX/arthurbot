> **历史设计候选，禁止直接重打样或作为接线依据。** AT8236 镜像问题尚未修订；实际 R010 接线与本设计不同，接地回路及连接待核实。旧 ZIP 内 SHA256SUMS 有缺失和过期条目。当前状态见 [首件装配记录](../../docs/hardware/backplane-v1/ASSEMBLY_STATUS_20261027.md)。以下为历史内容。

# AETHER-01 集中式主背板 V1 — 实测孔距与左侧INA局部修订

**已具备首件PCB打样条件；未下单。** 100×100mm、四层、FR4/1.6mm、外层1oz/内层0.5oz、常规OSP。免费券资格以账户实际验券为准。

基于be976079局部修订：U6安装孔中心距改为实测**53.5×20.5mm、Ø3.5**；INA226整体旋转180°，采样端子朝左，J7逻辑针序同步旋转；J29移至H1下方。仅U6/J7/J29三个器件位置或封装改变，另29个器件位置、55网络、全部GPIO及RN1不变。100×100四层保持；519条原生线记录（517条API有效段）、49过孔、四层地铜。

U6孔中心：(43,10.65)/(96.5,10.65)/(43,31.15)/(96.5,31.15)mm；模块DC仍朝右、15mm铜柱。INA元件面朝下、≥11mm排母，J7针1=(37.5,11.08)，从上到下VCC/GND/SDA/SCL/ALERT。J29针1=(5.5,13)、针2=(5.5,16.96)；J30/J9/外置保险方案均不改。采样线走左侧，输入线沿背面左缘绕到前沿再升起，七线回供沿电源板和右侧整理，详见中文图。维修INA前先拔J30、挪开末端软线，再拔模块拧端子。

## 供电与本次修改

```text
3S电池 + → 4A主保险 → J28中心正极 → BAT_RAW
                                   ↓ J29.1
                            INA IN+ → R002 → IN-
                                               ↓ J29.2
                                             VBAT
                      ┌────────────────────────┼─────────────────────┐
                 J16两针2A保险环          J17两针2A保险环        J30 VBAT/GND
                      ↓                        ↓                     ↓
                    AT U3                    AT U4              鹿小班原输入
                                                                      ↓
主板5V/3V3/GND ← J9七根独立线（5V×2 / GND×3 / 3V3×2）← 降压输出排针
电池负极 → J28外壳 → 主板公共GND → 全部模块及负载
```

鹿小班元件面朝上，以四根M3×15mm铜柱固定，输入短线接原3.81mm端子；不从VIN排针反供主板。J9由三针改为七针锁扣，各根独立取电，不从一根线分叉。J16/J17保留作本地2A保险短环，不再接独立电池正负。舵机固定接原5V，删除JP3和J27；ESP USB前拔JP1、JP2单帽二选一3.3V源的隔离保留。

**J29两个针均为正极：装INA时经模块R002串联，不装INA时以满足4A连续额定的JST VH两针短接线束连接1/2；两种线束互斥。J7五针只作逻辑。J16/J17两个针也是保险前后正极，不能接GND。** 板上、原理图及装配图均有标记。

BAT_RAW≥2mm，VBAT≥2.7mm；外层驱动/电机和5V主干≥1.5mm。内层LF_OUT1≥1.5mm（单轮触点≤1A），VM_LEFT≥3mm（2A保险支路）；动力换层孔径0.8128/1.2192mm。外部3.3V经0.5mm内层支线，传感器/扩展合计按≤0.5A使用。主电流GND焊盘直连四层地铜。整板按电池总4A连续设计，DC座额定5A；首件实际温升待验证。

## 检查与交付

原生ERC0；冷启动、刷新全部元件网络和重铺铜后连接错误0。独立检查保留209个实际铜焊盘、原厂槽孔、所有实际过孔外径及九处禁布区：短路/间距0、铜皮断连0；故意短路和断线探针均能检出。Headless原生DRC不能可靠检查物理短路，因此不单独作为放行依据。[原生检查](reports/pcb-drc.json)、[独立几何检查](reports/physical-clearance.json)、[机械与线束包络](reports/mechanical-clearance.json)。实物首件装配、温升和振动未验证。

- [首件打样候选ZIP](output/delivery/AETHER01_POWER_V1_CANDIDATE.zip)（含SHA-256清单）
- [原生工程目录](project/MiBot9_Backplane_V1/)：打开`.eprj3`；[原生工程包](project/AETHER01_POWER_V1.epro2)
- [嘉立创Gerber ZIP](output/gerber/AETHER01_POWER_V1_Gerber.zip)（含钻孔）；[独立钻孔](output/drill/)
- [原生BOM](output/bom/BOM_native.csv)（UTF-16、制表分隔）；[采购清单](BOM.md)
- [原理图PDF](output/pdf/Schematic_native.pdf)、[四层铜与丝印预览](output/pdf/PCB_layer_review.pdf)、[1:1安装纸样](output/pdf/MiBot9_Backplane_V1_mounting_1to1.pdf)
- [三页完整中文装配图](output/pdf/AETHER01_Chinese_Assembly.pdf)：32个编号、彩色实际线束路径、44针用途。
- [装配与完整接线](assembly.md)、[44针GPIO表](pin-table.md)、[供电图](output/preview/power-wiring.svg)、[检查结果](reports/)

配件预算100–180元/套，不含复用模块、PCB及运费，非商家即时报价。**由用户自行决定下单，文件检查不代表实物已验证。** 装配时先打印纸样核位，焊插件和排母，按装配说明选择INA采样或J29旁路，再接保险/七线回供，断电检查短路和针序后限流上电；最后插模块，四轮离地验证。无设备烧录、订单或自动付费。
