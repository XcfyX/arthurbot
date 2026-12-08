# MiBot 远程配置页（assets/remote-config/index.html）

## 用途

Mi9（小米 9）通过 Tailscale 提供一个本机 HTTP 配置中心，小屏生成一次性会话引导码的二维码，手机扫码后用这一个离线页面完成远程配置。本目录只包含前端资产，不包含任何 Kotlin 或服务端逻辑。

## 集成方式

- 文件：`app/src/main/assets/remote-config/index.html`（单文件，HTML/CSS/JS 全内联）。
- 由 Mi9 Host HTTP 服务（默认端口 `18312`）静态提供，典型入口：`/#session=<一次性引导码>`。引导码只在 URL 片段里，不会发给服务器，也不会进入访问日志。
- 页面所有请求使用**根相对路径**（`/api/config` 等），因此无论挂在 `/remote-config/` 还是其他子路径都能正确命中。
- 体积约 37.6 KB（< 60 KB）；离线自检：页面源码中无任何协议开头的 URL 字面量，无 CDN、外链字体、统计脚本、第三方 JS 库。

## 令牌与鉴权

- 启动时从 `location.hash` 读取一次性引导码，`POST /api/session` 换 `HttpOnly` 会话 Cookie；随后清掉 URL 片段。
- 之后每个请求只依赖同源 Cookie（`credentials: same-origin`），不再拼接 `?token=`；`X-Token` 头仍是 API 的兼容入口，但页面本身不持有令牌。
- 收到任一 `401`：状态栏变为“令牌失效”，页面顶部显示固定文案
  `令牌失效，请在小屏上刷新 Token 后重新扫码`
  并一次性锁定所有输入与操作按钮；**不重试、不弹窗、不轮询**。

## 渲染模型（完全由后端描述符驱动）

`GET /api/config` 返回什么分组、什么字段就渲染什么，前端不硬编码字段清单。分组可折叠，顶部显示连接状态与“保存并生效”按钮，脏字段高亮并显示“待保存”。

支持的字段类型：

| type | 渲染 |
| --- | --- |
| `text` | 单行文本 |
| `password` | 密码框（配合 `secret`） |
| `number` | 数字框（提交为 JSON number，空值为 `""`） |
| `select` | 下拉选择；`options` 支持 `["a","b"]`、`[{"value":"a","label":"A"}]` 或 `{"a":"A"}` |
| `toggle` | 开关；提交为 JSON boolean |
| `readonly` | 只读展示（如“当前估计偏航角”“网络类型”“服务端口”） |
| `action` | 动作按钮行；用于云台回中 / 归零 |

`secret: true`：输入框始终为空，只显示 `maskedValue`（不显示明文）；留空表示不修改，非空才覆盖，输入时提示“将覆盖现有密钥”，保存成功后结果条追加“已覆盖密钥：…”。

`action` 字段：

```json
{"key":"gimbal.actions","label":"云台动作","type":"action",
 "actions":[{"key":"recenter","label":"云台回中","endpoint":"/api/gimbal/recenter"},
            {"key":"zero","label":"云台归零","endpoint":"/api/gimbal/zero"}]}
```

- `actions` 缺省时，按字段 key 含 `recenter` / `zero` 推断端点；都不含则默认输出云台回中、云台归零两键。
- 点击后调用 `method`（默认 `POST`），行内与顶部结果条同时显示返回的 `yawDeg`、`message`。
- 只要描述符里出现 action 字段，页面底部的“设备操作”就不再重复显示云台按钮（仅保留“测试云端连通性”）；没有 action 字段时自动回退显示两键。

## 接口契约（与后端对齐）

```
GET /api/config       (Cookie 或 X-Token: <会话>)
 -> {"groups":[{"id","title","fields":[{"key","label","type","value",
     "options"?,"placeholder"?,"help"?,"secret":bool,"maskedValue"?,"hasValue"?}]}]}

POST /api/config   body {"updates":{"key":"value"}}
 -> {"ok":true,"changed":["key"]}

POST /api/test-cloud
 -> {"ok":bool,"statusCode":int|null,"latencyMs":int,"message":"…"}

POST /api/gimbal/recenter
 -> {"ok":bool,"yawDeg":number,"message":"…"}

POST /api/gimbal/zero
 -> {"ok":bool,"yawDeg":0,"message":"…"}
```

请求细节：`Content-Type: application/json; charset=utf-8`，POST 体为 JSON；仅根相对路径，无跨域。

## 保存语义

- 只提交用户改动过的字段（脏字段集合）；未改字段不出现在 `updates` 中。
- `secret` 字段留空视为“不修改”，非空才提交。
- 成功后顶部结果条显示
  `已保存并立即生效（无需重启应用）：<改动字段标签>；已覆盖密钥：…`
  随后立即 `GET /api/config` 重新拉取并刷新显示值，尤其确保 `secret` 的 `maskedValue` 更新。
- 失败显示 HTTP 状态码与后端 `message` / 原始响应片段，不静默；`ok:false` 也会作为失败提示。

## 顶部信息

- 当前连接地址与端口：读 `location.host`（如 `100.64.0.10:18312`）。
- 网络标签：优先读取后端描述符中含 `network` / `网络` 的字段值；读不到时按页面 host 判断——`100.64.0.0/10` 或 `*.ts.net` 视为 `[Tailscale]`，`10.x` / `192.168.x` / `172.16–31.x` / `localhost` / mDNS 名为 `[局域网]`。
- “复制链接”复制当前完整 URL（含 token）；“刷新”重载页面。
- 底部固定安全提示：链接含访问令牌，勿发给不信任的人。

## 本地验证（mock，脚本不在仓库内）

用 Python 标准库起 mock（端口 `18999`，样例配置含上述四组与全部字段类型），实测三条路径：

1. **渲染**：`GET /api/config`（Cookie 或 `X-Token: good-token`）→ `200`，`groups=4`，四个必需分组齐全（大脑与云端模型 / 本地模型参数 / 飞利浦 BLE 云台 / 自主调度与调试），action、readonly、secret 均存在。
2. **保存**：页面把 `gimbal.stepDeg` 改为 15 后点“保存并生效” → `POST /api/config` 请求体仅含该键，服务端 `changed=gimbal.stepDeg`；随后自动 `GET /api/config` 刷新；结果条原文为“已保存并立即生效（无需重启应用）：步进角度 (°)”。secret 覆盖测试同样只提交 `cloud.apiKey`，刷新后 `maskedValue` 由 `sk-****7f3a` 变为 `sk-****88`，输入框已清空。
3. **401**：以错误会话（无 Cookie、`X-Token: bad-token`、或错误引导码）打开 → `GET /api/config` 返回 `401`，页面显示固定文案并锁定保存与操作按钮，无重试。

另有 19 项命令行断言（资源 200 且无外部 URL、四组齐全、类型覆盖、只提交脏字段、secret 不泄露明文、maskedValue 刷新、test-cloud、recenter、zero、401 ×2）全部通过。

## 假设与未验证

- 服务端由毕昇并行实现；本页假设其按上述契约与根相对路径提供，**尚未与真实 Mi9 / Host 服务联调**。
- `action` 字段的 `actions` 结构为本页与后端约定的补充；若后端采用别的字段名，需要一行对齐。
- 数值以 JSON number 提交；若后端只接受字符串，需要同步约定。
- 暗色模式、桌面/移动双端仅做了样式级实现与桌面宽度截图验证；未在真机小屏与 Tailscale 实网验证。
