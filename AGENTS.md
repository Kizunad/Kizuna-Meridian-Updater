# 仓库协作约定

- 本仓是 Minecraft Java 版 26.2 的模组更新附属：拉签名清单、按 SHA-256 比本机模组、点了才下、退出后换文件、能回滚。
- **只依赖 Fabric Loader 和 Fabric API**，不依赖任何 Kizuna 模组，也不进 full-assembly 的开发运行（别的仓客户端测试不该连更新服务器）。
- `core` 包不碰 Minecraft 的类；换文件进程 `Swapper` 只用 JDK 和 `core` 里的类（不用 Gson、slf4j），从 `mods/.kizuna-update/swapper.jar` 拷贝启动。
- 签名公钥只在 `OfficialKey` 里写死，不许做成配置；私钥只在 orch 机。测试用现生成的测试密钥。
- 只连固定主机，全程 HTTPS，跳转逐跳核主机；不加遥测。
- 简体中文沟通、文档与函数内意图注释；公开标识符用英文。
- 未获授权不提交、推送或远端建仓。许可为 PolyForm Noncommercial 1.0.0。

## 构建和测试

构建、测试一律走工作区的 `kz`（`~/Code/Kizuna-remote-session/scripts/kz`），不直接运行 `./gradlew`。

- 单测和集成（本地 HTTP、真起换文件进程）：`kz test ~/Code/<本仓的 worktree> --part unit`
- 客户端截图验收：`kz client ~/Code/<本仓的 worktree> menu`
