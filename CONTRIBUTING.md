# Contributing to ArthurBot

感谢你对 ArthurBot 的兴趣！欢迎提交 Bug 修复、文档改进、仿真用例与新硬件适配。

## 提交前检查清单

1. **核心测试全绿**：所有改动提交前须通过核心单元测试（`./gradlew :core:test`）。
2. **守住安全契约**：不得削弱 `SafetyGate`、`SafetyValidator`、`MotionHandoff`、`STOP` 锁存、租约 TTL 或 `ARM` 门禁逻辑（详见 `SECURITY.md`）。
3. **零隐私与零密钥**：切勿在代码、注释、测试夹具或提交信息中包含真实 API Key、Token、内网 IP、个人路径或个人生物特征数据。
4. **提交规范**：建议使用 Conventional Commits（如 `feat(core): ...`、`fix(motion): ...`、`docs: ...`）。

## 协议说明

向本仓库提交 Pull Request 即表示你同意你的贡献代码将以本项目采用的 **GNU General Public License v3.0 (GPL-3.0)** 协议发布。
