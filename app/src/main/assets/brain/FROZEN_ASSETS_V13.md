# Frozen Brain Assets v1.3（G-Brain Step 2 · 2026-11-29）

> v1 / v1.1 / v1.2 冻结资产与 `ProductBrainContract` 的既有 SHA-256 校验**不变**；本清单登记 v1.3
> 新增三件套的指纹。三者是**一份契约**：换任何一件都必须同时换另外两件，混搭会被
> `ProductBrainContract` 的 init 校验直接拒绝。
>
> v1.3 **不是**运行时默认：`LocalBrainProvider` 仍加载 v1.2 三件，直到真正给模型下发 v1.3 的
> system prompt + GBNF（模型载体是单独决策，见方案文末第 5 问）。注册表与解码器已经支持 v1.3 词表，
> 离线回放与真机联调在 Step 5 完成。

| 资产 | SHA-256 | 字节数 | 用途 |
|---|---|---|---|
| MIBOT_PRODUCT_SYSTEM_PROMPT_V13.md | `7556c11af46f5f92282c4d9fc6237c877d6c70609c19fb429f83cbcc00105438` | 3055 | 系统提示词（`---` 之后正文 1331 字） |
| SKILL_SET_FROZEN_V13.json | `90cda9a795de505f0be5648ee1e057b6f427cd66884c56f09f45ca297ca5f514` | 4690 | 词表：15 保留技能 + 云台四件 + observe_scene = 20 |
| mibot_canonical_v13.gbnf | `77de9a9967d78b290b1ad6eb8906240795688fbaaa4078e02eede0b10ab5ed8b` | 9397 | 约束解码语法（v1.2 纯加法：+5 技能，-4 观测名） |

v1.3 的 system 正文指纹（`ProductBrainContract.canonicalPromptBody` 的结果，用于防止资产被误改；
它**不是**训练集对齐指纹——v1.3 还没有训练语料）：

`9d33b9ba6830f9aafe9920b90738cc661d65cab8b31cb0235ad25744d65c77bb`

## 词表变化

| 变化 | 技能 | 原因 |
|---|---|---|
| 新增 | `gimbal_look_at` (yaw_deg -180..180，左正) | 云台绝对偏航；**没有** pitch 字段（D-20261128-04） |
| 新增 | `gimbal_scan_surroundings`（无参，20 s 上限） | 软限位内左右环视 |
| 新增 | `gimbal_track_target` (label 1..64) | 需要新鲜视觉帧；未接线如实报不可用 |
| 新增 | `gimbal_recenter`（无参） | 回中 |
| 新增 | `observe_scene` (prompt 可选 1..200，8 s 上限，READ_ONLY) | 一次新观测并描述场景 |
| 退役 | `look` / `look_direction` / `detect_person` / `detect_object` | "一套功能只留一条活路"：收敛到 `gimbal_*` + `observe_scene` |

云台四件的参数面与 `core/.../autonomy/ActionToolRegistry.kt` **同名同参**；解码器把参数整包交给
注册表校验（`CanonicalV13.validate`），不再维护第二份范围表。

## 重新计算指纹

```powershell
Get-FileHash -Algorithm SHA256 app/src/main/assets/brain/MIBOT_PRODUCT_SYSTEM_PROMPT_V13.md
Get-FileHash -Algorithm SHA256 app/src/main/assets/brain/SKILL_SET_FROZEN_V13.json
Get-FileHash -Algorithm SHA256 app/src/main/assets/brain/mibot_canonical_v13.gbnf
```

改完三件必须同步 `core/.../brain/ProductBrainProvider.kt` 的 `PROMPT_V13` / `VOCABULARY_V13` /
`GRAMMAR_V13` / `PROMPT_BODY_V13`，否则 `ProductBrainContract` 构造即失败（这是有意的）。
