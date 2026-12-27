<h1 align="center">
  <img src="docs/MineKUmusic-logo-1024.png" width="52" height="52" align="absmiddle" alt="">
  MineKUmusic
</h1>

<p align="center">
  在 Minecraft 里按 <kbd>M</kbd> 打开播放器，听自己的歌单，或加入全服频道，和其他玩家轮流点歌。
</p>

<p align="center">
  <a href="https://github.com/kuxiaole/MineKUmusic/releases/latest"><strong>下载最新版</strong></a> ·
  <a href="全服音乐玩家使用说明.md">玩家指南</a> ·
  <a href="SERVER-MUSIC.md">服主指南</a> ·
  <a href="https://github.com/kuxiaole/MineKUmusic/issues">反馈问题</a>
</p>

![MineKU Music 播放器首页。顶栏可以搜索歌曲、切换音源或进入全服音乐，中间显示歌曲封面，下方是波形进度条和播放控制。](docs/screenshots/player-home.png)

<p align="center"><sub>播放器首页 · 本页图片由 1.9.0 客户端界面代码离屏绘制，歌曲、封面和玩家信息均为示例。</sub></p>

## 安装客户端

**只想自己听歌，安装客户端就够了。** 想和其他玩家同步收听，还需要服务器安装配套插件。游戏内的模组名称是 **MineKU Music**。

| Minecraft 版本 | 加载器 | 可用功能 |
| --- | --- | --- |
| 26.1.2、26.2、26.3、26.4 | Fabric、NeoForge | 个人音乐、全服频道 |
| 26.4.1 | Fabric | 个人音乐、全服频道 |

只维护支持全服频道的客户端。1.20.1、1.21.1、1.21.10、1.21.11 仅支持个人音乐，已停止更新，仍可从 [v1.9.2](https://github.com/kuxiaole/MineKUmusic/releases/tag/v1.9.2) 下载。

1. 从 [Releases](https://github.com/kuxiaole/MineKUmusic/releases/latest) 选择与游戏版本和加载器匹配的 **一个** 客户端 JAR。26.4.1 Fabric 对应 `MineKUmusic-1.9.7+26.4.1-fabric.jar`。若下载页没有对应文件，可[从源码构建](#从源码构建)。
2. 关闭游戏，将 JAR 放进当前游戏实例的 `mods` 目录。Fabric 还需安装对应版本的 Fabric API。移除旧版 MineKUmusic 或 DangoMusic，避免重复加载。
3. 启动游戏，按 <kbd>M</kbd> 打开播放器。26.x 客户端使用 Java 25。若按键冲突，可在游戏按键设置中改键。

26.1 和 26.1.1 客户端可使用 26.1.2 的 JAR。**26.4 NeoForge 客户端和 Paper 26.4 已通过编译检查，尚未实机验证。Folia 支持到 26.3。**

使用 Vulkan 时，播放器会通过离屏 OpenGL 绘制界面。若提示无法创建绘制环境，请将游戏的图形接口切换为 OpenGL 并重启。

## 个人音乐

在顶栏选择 **网易云音乐、QQ 音乐或酷狗音乐**，输入歌名或歌手，按回车搜索。点击歌曲即可播放，右键可以安排下一首。登录对应平台后，还可以浏览自己的歌单、每日推荐和云盘。可播放的曲目与音质取决于平台和账号权限。

| 想做什么 | 在哪里操作 |
| --- | --- |
| 调整菜单字号 | 打开 **设置 → 通用 → 界面 → 菜单字号**，拖动滑块或点击百分比输入 80 到 120，默认 100%。调整会自动保存，不影响游戏内悬浮歌词。 |
| 看歌词 | 点击首页封面或底部播放栏的歌名，展开正在播放页。歌曲支持时可显示逐字歌词和翻译。想在游戏画面里看歌词，可在设置中开启 **三维歌词** 或 **驾驶舱歌词**。 |
| 调整音质和听感 | 在播放栏切换音质、打开 10 段均衡器，或调整速度和音调。个人播放支持 0.5 至 2 倍速。 |
| 让音乐随游戏环境变化 | 在 **设置 → 播放设置** 开启环境音效，水下、建筑内部和不同天气会影响听感。 |
| 显示其他播放器的歌词 | Windows 用户可在设置中开启 **显示其它播放器**，个人音乐空闲时生效。 |

播放时会自动暂停游戏原版背景音乐，音乐盒和其他游戏音效仍可正常播放。想换歌词字体，可将字体文件放入 `config/dangomusic/fonts`，再到 **三维歌词** 中选择。

## 全服音乐

![全服音乐界面。左侧显示当前歌曲、点歌人、收听人数和切歌投票，右侧列出待播歌曲及各自的预计等待时间。](docs/screenshots/server-queue.png)

**收听免费，无需登录个人音乐账号。** 在顶栏打开 **全服音乐 → 加入频道**，或点击聊天公告中的加入按钮。首次进入服务器时由你选择是否加入，客户端会记住这个选择。

1. **点歌**　打开 **搜索点歌**，选网易云音乐、QQ 音乐或酷狗音乐，搜索后点击歌曲右侧的 `+`。也可以切到 **排行榜** 或 **歌单** 浏览，在搜索框粘贴歌单链接或 ID 直接打开；检查歌名和费用，再点 **确认点歌**。服务器允许且未开启收费时，还可以在歌单页点击 **整单加入**，一次加入多首歌曲。播放器里的推荐、排行榜和歌单详情页也提供 **推全服**：歌单页使用标题旁的按钮，歌单卡片悬停时点击左下角的 `↑`，把该歌单开头的歌曲交给服务端校验后加入队列。
2. **看排队时间**　在 **全服队列** 查看预计等待时间。点击自己待播歌曲右侧的 `×` 可以撤回。
3. **重听一首歌**　打开 **播放历史**，从最近 50 首中重新点歌。每次点歌都会重新确认费用。
4. **切歌**　点击 **切歌投票** 或播放栏的下一首。票数达到频道成员的 15% 即可切歌，向上取整，至少 1 票。

只有服务器启用收费并且点歌成功时才扣费。搜索、收听和投票始终免费。**点歌成功后，撤回或投票切歌不会退款。**

暂停只影响自己，恢复时会跟上频道进度。退出频道会恢复个人队列。在同一 Velocity 群组内切服可以继续收听。如果在收听全服音乐时离开服务器，播放器会恢复个人进度并暂停。

### 共享会员账号

个人登录和服务器账号分开管理。服务器缺少可用账号时，可在 **全服音乐 → 音乐账号** 自愿扫码共享有效会员。确认后，服务器会保存并使用该账号播放音乐。请只在信任的服务器上共享。

共享期间，**你在所共享的平台点歌免费**，其他平台仍按服务器设置计费。退出游戏不会自动撤回共享。要停止共享，请回到 **音乐账号**，点击 **撤回共享 → 确认撤回**。

<details>
<summary>查看音乐账号管理界面</summary>

![音乐账号页。网易云音乐显示由当前玩家共享，可撤回共享。QQ 音乐尚未配置，可扫码共享。](docs/screenshots/music-accounts.png)

</details>

### 聊天指令

| 指令 | 用途 |
| --- | --- |
| `/music open` | 打开播放器首页，不切换频道。需要服务器和 26.x 客户端都支持该指令。 |
| `/music join` | 加入当前频道 |
| `/music search 夜航` | 在网易云音乐搜索，点击聊天结果发起点歌 |
| `/music search qq 夜航` | 改用 QQ 音乐搜索 |
| `/music queue` | 查看队列和预计等待时间 |
| `/music history` | 查看播放历史，点击重新点歌 |
| `/music clearhistory` | 管理员清空全服播放历史 |
| `/music vote` | 为当前歌曲投切歌票 |
| `/music help` | 查看可用指令和权限 |

`/music` 和 `/kum` 都是 `/minekumusic` 的别名。更多操作见 [玩家指南](全服音乐玩家使用说明.md)。

## 部署服务器

服务端使用 Java 25。将对应插件放入 `plugins` 目录，启动后再配置。玩家需要安装支持全服频道的客户端才能收听。

| 部署方式 | 安装文件 | 频道由谁管理 |
| --- | --- | --- |
| 独立 Paper 或 Folia | `MineKUmusic-server-1.9.7.jar` | 当前服务器 |
| 独立 Fabric 26.4.1 服务端 | `MineKUmusic-server-1.9.7+26.4.1-fabric.jar`（需搭配 Fabric API `0.170.1+26.4.1`） | 当前服务器 |
| Velocity 群组服 | `MineKUmusic-server-1.9.7-velocity.jar` | 代理统一管理队列和播放进度 |

独立服支持 Paper 26.1.2、26.2、26.3、26.4、Folia 26.1.2、26.2、26.3，以及 Fabric 26.4.1 服务端模组（放入服务端 `mods` 目录，数据位于 `config/minekumusic/`；权限使用 OP 等级 `admin-op-level`，安装 LuckPerms 时兼容 `dangomusic.*` 节点；点歌固定免费，不接 Vault）。Velocity 免费模式只需安装代理插件。开启收费时，每个后端还需安装服务端 JAR 并启用经济桥接，详见 [点歌收费与交易恢复](SERVER-MUSIC.md#点歌收费)。

- **配置音源**　管理员在游戏内执行 `/music login netease`、`/music login qq` 或 `/music login kugou`，用对应 App 扫码确认。全服频道仅播放平台正常授权返回的完整 MP3，酷狗需要先登录服务器账号才能取得播放地址。详见 [音源与账号配置](SERVER-MUSIC.md#音源)。
- **调整点歌规则**　在 `config.properties` 中设置队列上限、冷却时间、费用和整单点歌开关（`batch-request-enabled`、`batch-request-admin-only`、`batch-request-limit`）；队列及整单数量上限可设为 `-1` 表示不限制。收费默认关闭，启用时需配置 Vault 兼容的经济插件。查看 [配置示例](config.properties.example)。
- **设置空闲歌单**　配置 `idle-playlist` 和 `idle-delay-seconds`。有听众且队列空闲时循环播放，玩家点歌成功后优先播放。详见 [空闲自动播放](SERVER-MUSIC.md#空闲自动播放)。
- **管理频道**　参照 [消息示例](messages.properties.example) 修改 `messages.properties` 中的聊天文案和配色。用 `/music reload` 重载常用配置，用 `/music diagnose` 检查队列、账号和未决交易。群组服在代理端管理。
- **使用统计**　Paper / Folia 后端（含经济桥接模式）和 Velocity 代理分别通过 bStats 统计插件版本、在线人数和运行环境等基础信息，不上报歌单、音乐账号或交易记录。要关闭统计，请在后端的 `plugins/bStats/config.yml` 中设置 `enabled: false`，在代理的 `plugins/bStats/config.txt` 中设置 `enabled=false`，再重启对应服务。每个开关对该服务上使用 bStats 的所有插件生效。

升级前请停服并备份完整插件数据目录，保留 `server-id`、账号、队列及 `payments.json`、`payments.jsonl`（如存在）。群组服同时更新代理与后端。详见 [服主指南](SERVER-MUSIC.md)。

## 从源码构建

<details>
<summary>Windows 一键打包与跨平台 Gradle 命令</summary>

Windows 安装 JDK 25 后，在仓库根目录运行以下命令。可通过 `DANGO_JDK25` 指定 JDK 目录。

```powershell
.\build-all.bat
```

脚本只构建 [全服频道客户端](modern26/targets.txt)、两款服务端插件和 Fabric 服务端模组，运行测试后在 `dist` 下生成 JAR、完整 ZIP 和 SHA-256 清单。依赖已缓存时可加 `-Offline`。`-PackageOnly` 只校验和打包已有产物。若本地已有包含旧客户端的同版本发行目录，用 `-Preview` 将结果写到 `dist/preview`，避免覆盖历史包。

Linux 或 macOS 可在仓库根目录使用 Java 25 构建指定的客户端和服务端。以下以 26.4.1 Fabric 为例。

```sh
cd modern26
./gradlew :26.4.1-fabric:build
./gradlew -p ../server build :common:sources:test :common:core:test :common:ui:test
```

Windows 可将 `./gradlew` 换成 `.\gradlew.bat`。客户端输出在 `modern26/versions/<游戏版本>-<加载器>/build/libs`，服务端输出在 `server/build/libs`（Fabric 服务端模组为 `MineKUmusic-server-1.9.7+26.4.1-fabric.jar`）。带 `dev` 的 JAR 是中间产物。

</details>

## 项目与许可

MineKUmusic 由 **小乐** 开发，基于 [Sorihiko 的 DangoMusic](https://github.com/Sorihiko/DangoMusic) 修改。服务端队列与 Velocity 接入参考 [Coloryr 的 AllMusic](https://github.com/Coloryr/AllMusic)，保留上游对 MuoniumPlayer 界面设计的署名。

项目采用 [GPL-3.0](LICENSE)。为兼容已有配置，保留 `dangomusic` 模组 ID、`dangomusic:channel` 协议和 `dangomusic.*` 权限。完整来源与第三方许可见 [CREDITS.md](CREDITS.md)。
