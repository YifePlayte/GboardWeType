# 待办

- [ ] **release 正式签名**：`app/build.gradle.kts` 的 release 目前仍使用 debug 签名；后续接入正式 keystore（或环境变量注入签名配置）后再移除 debug fallback。当前暂不处理。
- [ ] **启用 GitHub Actions**：`.github/workflows/ci.yml.disabled` 已准备，当前按要求禁用；需要时重命名为 `.yml` 并在仓库启用 Actions。
