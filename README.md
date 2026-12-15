# Kizuna Meridian Updater / 经脉模组更新

Checks the signed official Kizuna Meridian mod list and updates your mods, on request.
拉签名过的官方经脉模组清单，按 SHA-256 逐个比本机模组，点了才更新。

- 只依赖 Fabric Loader 和 Fabric API：别的 Kizuna 模组坏了、旧了，它照样能打开、能修。
- 清单：`https://github.com/Kizunad/Kizuna-Meridian-Releases/releases/latest/download/index.json`，
  ed25519 签名在同目录 `index.json.sig`；公钥写死在 `OfficialKey`，配置改不了。
- 比对只看 SHA-256（我们的模组版本号基本不变）。分四类：已是最新、要更新、新增、已下架（另有同 ID 多份的「重复」）。
  `fabric.mod.json` 的 `environment` 不属于本端的 JAR 不参与比对（Fabric 也不加载它），所以两端同 ID 的 JAR 混放不算重复。
- 客户端：主菜单右上角入口一直在：有要处理的写「模组更新（N）」，验签不过写「模组更新（！）」，其余写「模组更新」。
  清单页「全部更新」「回滚到上一次」「稍后」；没有要处理的时「全部更新」换成「再查一遍」。
- 下到 `mods/.kizuna-update/staging/`，逐个核 SHA-256 和字节数，有一个不对整批作废、不动 `mods/`。
- 游戏退出后由同一 JAR 里的换文件进程（`dev.kizuna.meridian.updater.core.Swapper`）换：旧的进
  `mods/.kizuna-update/backup/<时间>/`，结果写 `mods/.kizuna-update/last.json`，中途失败全部换回。
- 查不成分开说：连不上、超时、服务器出错写「连不上更新服务器」；清单或签名回 404 写「服务器上还没有模组清单」。
- 专用服务器：启动时查一遍写日志；OP 命令 `/kizuna_update check|apply|rollback`，apply 也是停服后换。
- 配置 `config/kizuna-meridian-updater.json`：`checkOnStartup`（关掉启动检查）、`manifestUrl`（测试用）。
- 只连清单主机、`github.com`、`*.githubusercontent.com`、`cdn.modrinth.com`，全程 HTTPS（测试时本机回环可用 http），不发遥测。

已知：

- 回滚时挪走的文件进 `mods/.kizuna-update/trash/<时间>/`，不会自动清（备份只留最近 3 份，trash 没限），要省空间可手动删。
- 换文件只在 Linux 上实测过；Windows 文件锁、启动器退出时连带杀子进程，等第一个正式 Release 时实测。

发版端：`Kizuna-remote-session/scripts/publish-release.py`（`--dry-run` 只打印）。

许可：PolyForm Noncommercial 1.0.0。
