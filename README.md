# MineKUmusic

本版本由 **小乐** 开发，基于 **Sorihiko / DangoMusic** 修改，提供个人音乐和自愿加入的全服音乐频道；服务端队列与 Velocity 群组服实现参考 **Coloryr / AllMusic**。项目、插件和发行文件名称为 **MineKUmusic**，客户端内显示为 **MineKU Music**。

全服频道支持 Minecraft **26.1.2 / 26.2 / 26.3 / 26.4 Fabric / NeoForge 客户端**、**Paper / Folia 通用服务器插件**和 **Velocity 插件**，使用 Java 25。Releases 也提供 1.20.1（Fabric / Forge）以及 1.21.1、1.21.10、1.21.11（Fabric / NeoForge）的个人播放客户端。

源码仓库：[kuxiaole / MineKUmusic](https://github.com/kuxiaole/MineKUmusic)。问题反馈：[Issues](https://github.com/kuxiaole/MineKUmusic/issues)。下载和更新记录：[Releases](https://github.com/kuxiaole/MineKUmusic/releases)。

玩家安装、点歌、收费、投票和常见问题见 [玩家使用说明](全服音乐玩家使用说明.md)。

## 功能

- 个人音乐支持网易云、QQ 音乐和酷狗，提供扫码登录、歌单、推荐和逐字歌词。
- 网易云、QQ 音乐和酷狗支持每日推荐，可从歌曲列表打开专辑。网易云支持私人 FM 和红心；酷狗支持概念版扫码登录，个人 QQ 音乐支持登录自动续期。
- 歌词支持中文翻译、自由配色、封面取色、渐变与彩虹、自定义字体，可开启夜间发光、生物节拍动画。
- 支持音量均衡和环境音效，歌曲随水下、房间材质及天气变化。
- 个人音乐可选择标准、极高、无损音质，在设置中选择默认档位，播放栏可为当前歌曲临时切换；权限或文件不足时自动降档。
- 支持 10 段均衡器、11 个预设、0.5～2 倍速和 ±12 半音，可按歌曲记住设置。
- Windows 可显示其他播放器正在播放的歌曲与歌词；三平台支持添加歌曲到自建歌单。
- 全服音乐支持网易云和 QQ 音乐，提供队列等待时间、播放历史、重新点歌、投票切歌和可选点歌收费。
- 支持独立 Paper / Folia 服务器和 Velocity 群组服，切服后继续收听。

## 来源与署名

| 项目 | 作者 | 在 MineKUmusic 中的作用 |
| --- | --- | --- |
| [DangoMusic](https://github.com/Sorihiko/DangoMusic) | Sorihiko | 直接代码基础：客户端播放器、音频播放、歌词、HUD、界面及加载器适配 |
| [AllMusic](https://github.com/Coloryr/AllMusic) | Coloryr | 服务端实现参考：队列、点歌、服务端管理播放状态、客户端播放和 Velocity 代理接入 |

DangoMusic 原有界面代码还注明排版参考 MuoniumPlayer，此项上游设计署名一并保留。完整来源、区别与开源组件见 [CREDITS.md](CREDITS.md)。

## 安装

| 组件 | 文件 | 安装位置 |
| --- | --- | --- |
| 26.4 Fabric 客户端 | `MineKUmusic-1.9.0+26.4-fabric.jar` | 26.4 客户端 `mods`，同时安装对应 Fabric API |
| 26.4 NeoForge 客户端 | `MineKUmusic-1.9.0+26.4-neoforge.jar` | 26.4 客户端 `mods` |
| 26.3 Fabric 客户端 | `MineKUmusic-1.9.0+26.3-fabric.jar` | 26.3 客户端 `mods`，同时安装对应 Fabric API |
| 26.3 NeoForge 客户端 | `MineKUmusic-1.9.0+26.3-neoforge.jar` | 26.3 客户端 `mods` |
| 26.2 Fabric 客户端 | `MineKUmusic-1.9.0+26.2-fabric.jar` | 26.2 客户端 `mods`，同时安装对应 Fabric API |
| 26.2 NeoForge 客户端 | `MineKUmusic-1.9.0+26.2-neoforge.jar` | 26.2 客户端 `mods` |
| 26.1.2 Fabric 客户端 | `MineKUmusic-1.9.0+26.1.2-fabric.jar` | 26.1.2 客户端 `mods`，同时安装对应 Fabric API |
| 26.1.2 NeoForge 客户端 | `MineKUmusic-1.9.0+26.1.2-neoforge.jar` | 26.1.2 客户端 `mods` |
| 独立 Paper / Folia 插件 / 群组服经济桥接 | `MineKUmusic-server-1.9.0.jar` | Paper 26.1.2 / 26.2 / 26.3 / 26.4，或 Folia 26.1.2 / 26.2 / 26.3 的 `plugins`，群组服收费时使用经济桥接模式 |
| Velocity 群组服插件 | `MineKUmusic-server-1.9.0-velocity.jar` | Velocity `plugins`，统一管理全服队列 |

26.1.2 客户端 JAR 同时适用于 26.1 / 26.1.1，选择对应游戏版本的加载器及 Fabric API。

停服备份完整插件数据目录，替换客户端和对应插件 JAR 后完整重启，保留配置、账号、队列、交易记录和 `server-id`。收费服需一起保留 `payments.json` 与 `payments.jsonl`（如存在）。群组服需同时更新代理与后端插件。详细部署、账号配置与权限说明见 [SERVER-MUSIC.md](SERVER-MUSIC.md)。

## 使用

- 按 `M` 打开播放器，从顶栏选择歌单、推荐或全服音乐。点击底部播放栏的封面或歌名打开正在播放页，右键歌曲可加入个人队列或安排下一首。
- 个人音乐支持歌手页、三平台云盘，以及 MP3、FLAC、Ogg Vorbis 播放。点击歌手名进入歌手页，云盘从歌单页打开。个人登录凭证保存在系统用户的 `MineKUmusic` 数据目录中（Linux 为 `minekumusic`），现有登录首次启动时自动迁移。
- 可拖动、缩放播放器窗口，并在设置中选择音频输出和音量均衡。
- 播放栏可打开均衡器、变速变调，歌名旁的“+”可加入自建歌单；全服频道固定为 1 倍速，音调与均衡器仍可自行调整。
- Windows 用户可在设置中打开“显示其它播放器”，个人音乐空闲时显示其他 App 的歌曲与歌词；全服频道不会被其他播放器接管。
- 播放音乐时自动暂停原版背景音乐，暂停或停止播放后恢复；音乐盒和其他游戏声音照常播放。
- 在“设置 → 播放设置”中开启环境音效；在“驾驶舱歌词”中开启侧边歌词。将自定义字体放入 `config/dangomusic/fonts` 后，可在“三维歌词”中选择。
- 在“全服音乐”中自行加入频道，搜索点歌、查看队列、撤回自己的待播歌曲和投票切歌。
- “全服队列”及 `/music queue` 会估算每首歌还要等多久。“播放历史”及 `/music history [页码]` 可查看最近 50 首歌，加入频道后可重新点歌并确认费用。
- 管理员可在 `config.properties` 设置 `idle-playlist` 和 `idle-delay-seconds`，让有听众的空闲频道循环播放指定歌曲。默认关闭，玩家点歌成功后优先播放。详见 [空闲自动播放](SERVER-MUSIC.md#空闲自动播放)。
- 管理员使用 `/music diagnose` 查看队列、存档、未决交易、两平台账号状态及最近一次音源请求耗时。群组服在 Velocity 执行。
- “全服音乐 → 音乐账号”显示网易云、QQ 音乐账号状态。账号不可用时，玩家可扫码共享有效会员账号；贡献者享受对应平台免费点歌，并可随时撤回共享。
- 管理员执行 `/music login netease` 或 `/music login qq`，在客户端扫码登录对应音源。搜索和扫码免费。
- 有人成功点歌时，所有在线玩家都会收到聊天公告，可点击“加入全服音乐”或输入 `/music join` 免费收听；收到公告不会自动加入。群组服由 Velocity 统一公告。
- 聊天中输入 `/music search <关键词>` 可查看彩色搜索结果，每页 10 首，支持点击点歌、上一页、下一页与悬停查看完整歌曲信息。搜索和翻页免费，点击点歌后仍在客户端确认费用。
- 全服点歌先弹窗确认费用；可通过 Vault 对接经济插件，仅点歌收费，搜索、收听、投票均免费。收费默认关闭，启用后默认每首 10 KU币，金额和币名可以修改。
- 切歌需要当前频道成员人数的 15%，向上取整且至少 1 票；聊天支持点击投票，旧投票消息绑定原歌曲。
- 暂停只暂停本人收听；手动退出频道恢复个人播放。从全服频道退服后，个人音乐自动暂停；原本在个人频道则保留播放状态。群组切服由 Velocity 维持同一频道。
- `/minekumusic` 或 `/minekumusic help` 显示彩色中文帮助，品牌标题只显示一次，每条指令提供执行或填入输入框的按钮；也可使用 `/music`、`/kum` 两个别名。Tab 按权限和输入前缀补全指令、队列页码及可操作的待播条目 ID。管理员使用 `/minekumusic reload` 热重载常用配置、聊天语言和配色，保留播放、队列和交易记录；`/minekumusic help reload` 查看重载范围。

26.1.2 使用 OpenGL；26.2 / 26.3 已适配 OpenGL 或 Vulkan，Vulkan 通过离屏 OpenGL 环境绘制，需要驱动支持创建该环境，3D 歌词会覆盖手部画面。26.4 客户端适配已编译验证，尚未进行游戏内测试；Paper 26.4 API 编译与服务端检查通过，尚未进行游戏内服务器测试；Folia 支持范围仍到 26.3。全服频道仅使用音源正常授权返回的完整 MP3，服务器账号与客户端个人登录分开配置。全服账号分别保存在 `netease-cookie.json` 和 `qq-cookie.json`，格式为浏览器 Cookie JSON 数组；群组服在 Velocity 端配置。详见 [JSON 账号配置](SERVER-MUSIC.md#配置会员账号仅-json)。

## 聊天语言与配色

插件首次启动生成带中文注释的 `messages.properties`，可修改帮助、搜索、翻页按钮、悬浮说明、投票、点歌公告、加入按钮、交易及错误提示。`request.announcement` 和 `join.*` 控制点歌公告与加入提示；`color.*` 统一调整主题色，支持英文颜色名和 `#RRGGBB`；也可在单条文案中使用颜色标签。修改后执行 `/minekumusic reload`，错误配置会保留原运行设置。

群组服的全服消息在 Velocity 端配置，Paper / Folia 桥接后端的本地提示分别配置。示例见 [messages.properties.example](messages.properties.example)，完整说明见 [语言与配色客制化](SERVER-MUSIC.md#聊天语言与配色客制化)。客户端播放器继续保留自身语言切换。

## 点歌收费

在独立 Paper / Folia 或 Velocity 的 `config.properties` 中配置：

```properties
request-fee-enabled=true
request-fee-amount=10
currency-name=KU币
```

独立 Paper / Folia 服需要 Vault 兼容接口及经济插件。群组服还需要在各 Paper / Folia 后端安装本项目的服务器插件，设置 `economy-bridge-only=true`，并在代理和后端填写相同的 `economy-bridge-secret`；后端经济插件需共用余额数据。币名是显示文字，不会创建新的货币账户。详见 [收费部署与交易恢复](SERVER-MUSIC.md#点歌收费)。

## 构建

Windows 在仓库根目录执行 `.\build-all.bat` 可构建客户端和两种插件，运行测试，并在 `dist` 生成按版本分开的安装包、ZIP 和 SHA-256 清单。用环境变量 `DANGO_JDK21`、`DANGO_JDK25` 指定 JDK 目录。依赖已缓存时可加 `-Offline`。`-PackageOnly` 仅校验和打包已有产物，`-IncludeLegacy` 另需 JDK 8，单独输出 1.8.9 版本，不放入发行 ZIP。

在 `modern26` 目录使用 Java 25：

```powershell
.\gradlew.bat :26.1.2-fabric:build :26.1.2-neoforge:build
.\gradlew.bat :26.2-fabric:build :26.2-neoforge:build
.\gradlew.bat :26.3-fabric:build :26.3-neoforge:build
.\gradlew.bat :26.4-fabric:build :26.4-neoforge:build
.\gradlew.bat -p ..\common :sources:test :core:test
.\gradlew.bat -p ..\server build
```

Linux / macOS 在同一目录使用：

```sh
./gradlew :26.1.2-fabric:build :26.1.2-neoforge:build
./gradlew :26.2-fabric:build :26.2-neoforge:build
./gradlew :26.3-fabric:build :26.3-neoforge:build
./gradlew :26.4-fabric:build :26.4-neoforge:build
./gradlew -p ../common :sources:test :core:test
./gradlew -p ../server build
```

客户端输出在 `modern26/versions/<游戏版本>-<加载器>/build/libs`，插件输出在 `server/build/libs`。名称带 `dev` 的 JAR 是中间产物。

## 兼容与许可证

项目、插件名称和发行文件使用 `MineKUmusic`，mod 列表与客户端界面显示 `MineKU Music`。为兼容已有客户端设置、资源和权限配置，内部 mod ID `dangomusic`、`dangomusic:channel` 协议、`dangomusic.*` 权限及原代码包名继续保留。Velocity 的内部插件 ID 保持小写 `minekumusic`；主指令为 `/minekumusic`，别名为 `/music` 和 `/kum`，不再注册 `/dgm`。

采用上游的 [GPL-3.0](LICENSE)，保留原作者署名与第三方许可证。`CREDITS.md` 随所有客户端和插件 JAR 及发行包提供；客户端第三方许可证还保存在 JAR 的 `META-INF/licenses/`。
