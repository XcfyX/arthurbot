# Frozen Brain Assets v1.2（feat/brain-v2-protocol 分支清单）

> v1/v1.1 冻结资产与 `ProductBrainContract` 的既有 SHA-256 校验**不变**；本清单登记 v1.2
> 新增资产的指纹，供部署侧（llama-server --grammar / 训练侧对齐 / 未来 v1.2 Contract）引用。
> `MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md` 以 `---` 分隔：元数据头不进入推理请求，
> **分隔线之后的正文才是系统提示词**，且与数据侧 `scripts/mibot_common.py::SYSTEM_PROMPT` 逐字节一致（已校验 True）。

| 资产 | SHA-256 | 字节数 | 用途 |
|---|---|---|---|
| MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md | `668f8a1b07bfb8d944350d85fc6b3d60717d9d9853ff8108de0cfd7e1ef0d8c9` | 2603 | 训练/部署系统提示词（v2 人设 + trigger 约定） |
| SKILL_SET_FROZEN_V12.json | `bb1e45176d4ac0deca3d11f17f1a03fdfe398d5fbab857c2375fd5ab416c9397` | 3922 | 词表：冻结 11 技能 + 8 扩展技能 |
| mibot_canonical_v12.gbnf | `814db6c2dda65719c09ced192f593e3b2eb9010a5a699a653c208c8577fd6f2f` | 8527 | 约束解码语法（纯加法，mode 结构与 v1.1 一致） |

> **2026-11-23 修订**：`act-steps-1..6` 原先漏收外层 `}`（旧指纹
> `fd5a0d4b17cd68939a141b3ad5e0f291f9bb63d1aeeaea1e3cd761af734e7db2`），使整段
> `{"mode":"act","steps":[...]}` 无法被语法闭合。本次改为 `steps-open steps-N ws "]" ws "}"`，
> 其余规则与字节不变。`mibot_canonical_v11.gbnf` 有同构缺陷，但它只被 legacy 语法结构测试读取，
> 不在运行时路径上（运行时自 2026-11-23 起只加载 v1.2 三件），故本次未改、保持冻结。

切换步骤（见 docs/INTEGRATION_GUIDE.md 同名分支说明）：替换 Contract 三元组 → 重算并登记 hash → GBNF 挂 llama-server `--grammar` → 跑 `BrainV12ProtocolTest`。
