# 待办

- [x] **release 签名配置接入（正式签名 release 验证见 ROADMAP 5E）**：`app/build.gradle.kts` 已接入环境变量签名（`SIGNING_STORE_FILE` / `SIGNING_STORE_PASSWORD` / `SIGNING_KEY_ALIAS` / `SIGNING_KEY_PASSWORD`）；GitHub Actions 使用 `SIGNING_KEYSTORE_BASE64` 等 secrets 解码到临时 keystore；本地未配置签名环境变量时保留 debug 签名回退。
- [ ] **启用 GitHub Actions**：`.github/workflows/ci.yml.disabled` 已准备，当前按要求禁用；需要时重命名为 `.yml` 并在仓库启用 Actions，同时配置四个签名 secrets。
