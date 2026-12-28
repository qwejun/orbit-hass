# Orbit · Home Assistant 圆屏中控

独立 Android 应用（包名 `com.orbit.hass`，与 MIRA 无关），面向 **800×800 圆形触摸屏**（MAGNEO C110001，Android 5.1）。
原生 Canvas 绘制可排序的设备表盘、系统页与独立待机时钟。直连 Home Assistant REST + WebSocket，不嵌 WebView，不依赖 HACS / Marketplace。

**1.8.0 开发版 · versionCode 30**　[项目进度与待办](docs/PROGRESS.md) · [测试包与真机反馈](https://github.com/qwejun/orbit-hass/issues/1#issuecomment-8117631337) · [语音交互模拟](docs/Orbit-1.7.0-voice-demo.html)

已完成本地编译与模拟回归。本版在待机时钟页加入天气与室内温湿度，可在手机网页开关和选择实体。天气数据来自 HA 的天气集成（如 Met.no、OpenWeatherMap）。

- 详细设备与部署说明：[docs/DEVICE.md](docs/DEVICE.md)
- 完整版本记录：[docs/CHANGELOG.md](docs/CHANGELOG.md)

---

## 快捷设置与免触唤醒

已连接 HA 时，点顶部状态或长按中央圆盘进入快捷设置。四个圆钮分别切换免触唤醒、语音播报、待机时长和进入手机扫码。点中央「完成」回到表盘。未配对时直接显示二维码。

1. 在 HA「设置 → 语音助手」中给首选助手配置唤醒词引擎、唤醒词、语音转文字和对话代理。若需要播报再配置文字转语音。中文指令取决于识别和对话语言，唤醒词取决于唤醒引擎。参考 [HA 唤醒词配置](https://www.home-assistant.io/voice_control/install_wake_word_add_on/) 及 [Assist 协议](https://developers.home-assistant.io/docs/voice/pipelines/)。
2. 首次默认关麦。由使用者在圆屏点「免触唤醒」，阅读说明后同意启用。退出设置后等待麦克风标记。说出 HA 配置的唤醒词，出现聆听声波后说指令，停顿即可。每轮需要唤醒，60 秒内尝试沿用同一会话。聊天、设备控制和可见实体由 HA 及所选对话代理决定。建议只暴露低风险设备，唤醒词不能识别说话人身份。
3. 麦克风只在圆屏应用前台表盘和时钟页使用。声音门限在本地运行，约半秒预留音频只在内存中滚动。达到门限后，含旁人说话或电视声的片段也可能在确认唤醒词前发送给 HA。唤醒检测在 HA 端，后续可能由 HA 配置的云服务处理。应用不保存麦克风录音。推荐可信 HTTPS，内网 HTTP 未加密。公网 HTTP 和忽略证书错误的连接不能开麦。
4. 轻触麦克风标记或语音页的「关闭麦克风」关闭并记住。切后台、打开设置或设备库、断线、播报时停止采音。没有播报引擎时显示字幕。取消只停止当前交互，无法撤销已执行的指令。启用状态仅由本机设置控制，不随扫码网页下发。

## 待机时钟显示

空闲后进入的时钟页默认在时间上方显示天气（图标 + 温度 + 中文状况），在日期下方显示室内温湿度，例如「24° 多云」「室内 21° · 46%」。数据全部来自 HA 现有实体状态，不新增服务调用；第一下触摸只回首页。天气或传感器不可用、断网时对应行自动隐藏。

手机网页「时钟待机显示」可分别开关天气和室内温湿度，并选择天气实体与温湿度传感器（留空自动取第一个可用实体，跳过室外机、打印机等读数），网页时钟预览同步显示。天气实体需先在 HA 安装天气集成（设置 → 设备与服务 → 添加集成 → Met.no 或 OpenWeatherMap）。详见 [1.8.0 验收单](docs/DEVICE-1.8.0.md)。

## 首页与手机配置

在快捷设置点「手机配置」，手机扫码进入网页。在「我的表盘」添加设备，一张设备表盘对应一台设备。拖动小表盘排序，拖动功能圆钮交换位置。可以删除系统页或设备表盘，保留至少一个非时钟页。第一个非时钟页为首页。

圆屏上长按功能圆钮约半秒，更换同一台设备的功能或留空。改动保存在圆屏，下次启动及重新扫码时仍保留。支持调光且已开的灯可以上下滑动预览，松开应用。默认闲置 60 秒进入时钟，网页可选择 30 秒、1 分钟、3 分钟、5 分钟或关闭。唤醒不执行设备操作。

首次连接后保存，再次扫码可使用圆屏已连接的 HA 房间信息。在网页常用总览点位置，再点设备旁的「放这里」。四个位置可交换、留空、恢复跟随收藏。未固定时按前四个收藏显示，没有收藏时使用已有的灯光、温控、窗帘和媒体快捷位。圆屏标题与 HA 区域独立。

常用总览轻点灯、开关、风扇等可直接切换，长按看详情。其他圆形按钮轻点看详情。暖黄光晕、实心灯泡和「已开」表示灯已开启。未连接时保留设备名并停止高亮。轻点空位显示扫码配置。房间来自 HA 的区域、设备及实体注册表，实体单独设置优先。无法读取时仍可使用全部实体和类型筛选。

运行 `./tests/check.ps1` 做本地回归，详见 [1.8.0 验收单](docs/DEVICE-1.8.0.md)。网页配置仅在可信局域网上使用，保存后圆屏关闭配对服务。

## 全部设备与收藏

点常用总览中央圆盘打开设备库。有收藏时优先显示收藏，点「全部设备」可搜索 HA 名称、类型或实体 ID。点设备查看状态、收藏或置顶。新增实体由 HA 事件同步，也可点「刷新」。圆屏和手机可按实际类型筛选，再搜索简称、原名或实体 ID。手机每批显示 40 条，可点「显示更多」。点设备名可设简称，清空即恢复原名，保存后只影响 Orbit。手机还支持上移与移除收藏。快捷位可以留空，空位不会在重启时被填充。

设备库按 HA 实体显示，一个物理设备可能对应多行。支持灯、开关、风扇、加湿器、部分遮阳设备、温控、媒体与选项类实体的常用操作。无对应控制或离线时只显示状态。详见 [1.4.0 基础验收](docs/DEVICE-1.4.md) 和 [1.4.1 增量验收](docs/DEVICE-1.4.1.md)。

在项目根目录执行 `node tests/webconfig.test.cjs` 检查配置交互，执行 `node tests/demo.cjs` 生成离线体验页 Orbit-demo.html。只使用模拟数据，可在浏览器本地保存演示布局。

## 1.3.5 实机截图

全部截图取自真机（800×800）与手机端网页配置页，位于 `docs/screenshots/`。

| 概览 | 灯光 | 灯光列表（点中心展开） |
|---|---|---|
| ![概览](docs/screenshots/01-overview.png) | ![灯光](docs/screenshots/02-lights.png) | ![灯光列表](docs/screenshots/03-lights-list.png) |

| 温控 · 空调 | 温控 · 水暖毯 | 媒体 |
|---|---|---|
| ![温控-空调](docs/screenshots/04-climate-ac.png) | ![温控-水暖毯](docs/screenshots/05-climate-blanket.png) | ![媒体](docs/screenshots/06-media.png) |

| 环境 | 设置 · 配置页 | 设置 · 扫码页 |
|---|---|---|
| ![环境](docs/screenshots/07-environment.png) | ![设置配置页](docs/screenshots/08-settings-config.png) | ![扫码页](docs/screenshots/09-settings-qr.png) |

| 手机网页配置（账号密码登录） |
|---|
| <img src="docs/screenshots/10-webconfig-mobile.png" width="360" alt="手机网页配置" /> |

---

## 设备说明（摘要）

| 项目 | 参数 |
|---|---|
| 设备 | MAGNEO C110001 圆形触摸屏，800×800 px，Android 5.1（API 22） |
| 应用 | `com.orbit.hass`，minSdk 22 / targetSdk 34 / compileSdk 34，Kotlin + 原生 View（无 Compose） |
| 屏幕与运行 | 竖屏锁定、全屏沉浸、屏幕常亮；翻页采用相邻裁剪区域，分别平移两页 |
| 圆屏几何 | 绘制以 800 为基准（`u = min(w,h)/800`）；中心球 r=144，快捷胶囊 r=288，控制环（箭头/页点）r=334，刻度环 358→380，可视半径约 389 |
| 配置服务 | `http://<设备IP>:8765`（端口 8765–8785，仅扫码页打开时启动，4 位配对码每次重生成） |
| 签名 | 固定 `.signing/orbit-release.jks`（alias `orbit`，SHA-256 `2d83ccc6…28088`），升级必须同签名并递增 versionCode |
| 历史实测 HA | Home Assistant 2026.12.3，691 个实体在线 |

设备详细参数、Home Assistant 侧实体/服务要求、安装升级、手势速查与已知限制见 [docs/DEVICE.md](docs/DEVICE.md)。

---

## 表盘与操作

| 页 | 圆屏内容 | 交互 |
|---|---|---|
| 设备表盘 | 一台设备及最多四个功能 | 短按执行或选择参数，长按更换并记住，点中心打开设备详情 |
| 时钟 | 显示时间、日期和环形秒针 | 轻触回首个非时钟页 |
| 常用总览 | 房间名、设备库及四个快捷入口 | 轻点开关，长按看详情 |
| 灯光 | 已开盏数、平均亮度、4 路灯光 | 点中心「N 盏已开」展开/收起灯光列表；列表内轻点开关、长按按 25/50/75/100% 循环亮度；底部全部打开/全部关闭 |
| 温控 | 六个温控快捷位，按 HA 上报的模式和预设生成操作 | 圆内横滑切设备，点中心查看完整模式，底部调温与开关 |
| 媒体 | 设备名、歌名/歌手/进度/状态；上一首/播放暂停/音量/下一首 | 对应 `media_player` 服务；离线显示不可用 |
| 环境 | 温度大字、更新时间与空气质量；湿度 / PM2.5 / CO₂ / 光照 | 只读 |

通用手势：
- 圆屏外环区域左右滑动或点两侧箭头翻页，点底部页点直达，顶部弧段随页面移动。
- 点顶部状态胶囊或**长按中心圆环**打开设置。
- 返回键：先收灯光列表 或退出当前浮层，再回首个非时钟页。
- 常用总览空位点一下进设置，设备表盘空位可选择功能。

---

## 首次配置

### 方式 A：扫码 / 网页配置（推荐）

1. 首次启动直接进入扫码页：`Orbit` 标题、二维码、4 位配对码、地址 `http://<设备IP>:8765`、底部「返回」。
2. 手机扫码（自动带入配对码）或浏览器打开该地址，默认「账号密码」模式：
   - **HA 地址**：如 `http://homeassistant.local:8123`、`https://ha.example.com` 或裸 `192.168.1.20:8123`（自动探测 http/https）
   - **账号 / 密码**：HA 登录账号，走 `/auth/login_flow` + `/auth/token` 换 `access_token` + `refresh_token`
   - 或切到「长期令牌」粘贴 HA 长期访问令牌（开 MFA 的账号用这个）
3. 点「连接」→ 显示 HA 版本与实体列表。
4. 填写房间名称、选择各页实体绑定 → 点「保存」。
5. 保存后自动退出扫码并返回主界面。
6. 点「返回」→ 关闭扫码页进入主界面（未配置状态）。

说明：
- 配对码每次打开扫码页重新生成；网页保存接口必须带正确配对码。
- 配对码填了之后令牌可留空 = 沿用设备上已保存的令牌。
- 网页直接访问 `/api/info` 不返回令牌本身，只返回是否已保存、地址、绑定与 TLS 标记。

### 方式 B：已在设备上配置后修改

- 点顶部状态胶囊或长按圆环中心进入快捷设置。点「手机配置」进入扫码页，保存后返回表盘。
- 快捷位由用户选择。手机与圆屏共用六个温控位置，收藏独立保存。

---

未配置原发布签名时，assembleRelease 输出未签名 APK，须由设备端签名后再安装。调试包仅用于测试。

## HTTP / HTTPS 支持

- `http://host:port` ↔ `ws://host:port/api/websocket`（已开启 `usesCleartextTraffic`）
- `https://host:port` ↔ `wss://host:port/api/websocket`
- 裸地址自动探测：先 http 后 https；端口 443/8443/9443 先 https
- HTTPS 证书默认走系统信任链；自签名 / 私有 CA 在 probe 阶段自动以宽松 TLS 重试并记住 `insecureTls`，保存后 REST + WSS 沿用
- 地址统一规范化为带协议形式保存（`HassClient.normalizeBase`）

## 连接与容错

- 连接顺序：`GET /api/states` 拉全量 → `ws://host:8123/api/websocket` → `auth` → `subscribe_events(state_changed)`
- 令牌无效（401 / `auth_invalid`）：顶部显示「令牌无效」，停止重连，避免触发 HA `ip_ban`
- 断线：2s→4s→8s→16s→30s 指数退避重连，OkHttp 20s ping 保活
- 圆屏直接控制设备走 `POST /api/services/<domain>/<service>`，语音请求另走 Assist WebSocket

---

## 目录结构

```
orbit-hass-android/
├─ app/src/main/java/com/orbit/hass/
│  ├─ OrbitApp.kt                Application，持有全局 HassRepository
│  ├─ MainActivity.kt            全屏沉浸、圆屏视图、设置浮层、返回键处理
│  ├─ data/
│  │  ├─ HassState.kt            实体状态模型（state/attributes 取值）
│  │  ├─ HassClient.kt           REST + 登录/刷新令牌（/auth/login_flow、/auth/token）
│  │  ├─ HassRepository.kt       WebSocket 长连接、自动重连、令牌自动续期、服务调用
│  │  └─ EntityBindings.kt       表盘顺序、功能、系统快捷位与收藏
│  ├─ data/AssistSession.kt      HA 首选助手、唤醒词及语音事件
│  ├─ voice/                     麦克风、字幕与播报生命周期
│  ├─ settings/SettingsStore.kt  地址/令牌/绑定持久化，令牌 API 23+ 优先使用 AndroidKeyStore，API 22 仅 Base64 编码
│  ├─ web/
│  │  ├─ WebConfigServer.kt      扫码页期间的局域网配置 HTTP 服务（8765-8785，4 位配对码）
│  │  └─ QrCode.kt               纯 Kotlin 二维码编码器（byte 模式 / EC M / V1-10）
│  └─ ui/
│     ├─ DialPagerView.kt        圆屏自绘：刻度、中心球、4 节点、胶囊、箭头、页点、手势
│     ├─ SettingsOverlay.kt      快捷设置及扫码配对
│     ├─ VoiceView.kt            等待、聆听、思考、回复与关闭麦克风
│     ├─ QuickSettings.kt        圆屏四个快捷设置按钮
│     └─ QrCodeView.kt           绘制扫码二维码
├─ app/src/main/assets/webconfig.html  手机/电脑网页配置页（深色、响应式、原生 JS）
├─ app/src/main/res/             vector 图标（灯/空调/窗帘/音箱/模式/预设）、主题、图标
├─ docs/
│  ├─ PROGRESS.md                任务、优先级、验收结论与剩余工作
│  ├─ DEVICE.md                  设备参数、HA 要求、安装升级、手势、已知限制
│  ├─ CHANGELOG.md               完整版本记录
│  └─ screenshots/               10 张实机/网页配置截图
├─ .signing/                     发布签名（orbit-release.jks + orbit-release.properties，不入库）
├─ local.properties              本机 SDK 路径（不入库）
└─ release-output/               各版本 APK 副本（*.apk 不入库）
```

---

## 构建

从项目根目录运行。使用 JDK 17、Android SDK 34、Gradle 8.2、AGP 8.2.0 和 Kotlin 1.9.20。配置 ANDROID_HOME 或不入库的 local.properties。依赖已缓存时可加 --offline。Windows 项目路径含非 ASCII 字符且 Gradle 阻止构建时，可改用纯英文路径。

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleRelease
```

未配置本地签名时，发布产物位于 `app/build/outputs/apk/release/app-release-unsigned.apk`。请按 [签名和安装步骤](docs/DEVICE-1.7.0.md) 在设备侧处理。不要用调试签名覆盖正式版。1.8.0 验证记录见 [1.8.0 验收单](docs/DEVICE-1.8.0.md)。

## 验证

- 用 Node.js 运行 `node tests/webconfig.test.cjs`。完整离线检查使用 PowerShell 执行 `./tests/check.ps1`，需要 JDK 17、Gradle 8.2 和项目依赖缓存。独立安装工具链时设置 JAVA_HOME、GRADLE_HOME 和 GRADLE_USER_HOME。
- [当前进度与回执索引](docs/PROGRESS.md)区分本地模拟结果和真机结论。1.8.0 已完成 Debug、Release 组装和本地检查，未运行完整 lint。
- 顶部历史截图来自 1.3.5，当前表盘、待机和快捷设置以开发版为准。语音交互模拟需下载单个 HTML 后打开，不使用麦克风。

---

## 已经做了什么（版本进度）

| 版本 | versionCode | 内容 |
|---|---|---|
| 1.0.0 – 1.2.1 | — | 原生 5 页圆屏应用骨架、REST + WebSocket、KeyStore 加密存令牌、二维码 + 网页配置服务、HTTPS/自签证书探测、自动绑定、基础控制 |
| 1.2.2 | 6 | 首屏改扫码优先（名字 + 二维码 + 配对码 + 地址 + 跳过），修复网页窄屏溢出 |
| 1.2.3 | — | 快速翻页残影修复、动画期间点击不丢、去硬件层 |
| 1.2.4 – 1.2.7 | — | 外环/刻度/页点/箭头多轮重排，按实拍拟合可视半径定在 r=380 |
| 1.2.8 | — | 去掉蓝色游标弧，仅保留 60 格刻度环 |
| 1.2.9 – 1.2.11 | — | 未联网提示 + Wi-Fi 设置入口 + 返回自动重查；设置页标题居中避边；圆形启动图标 |
| 1.2.12 – 1.2.13 | — | 扫码页垂直居中；「返回」改小按钮 |
| 1.3.0 | 18 | 网页配置支持 HA 账号密码登录（login_flow + token），refresh_token 过期前 60 秒自动续期 |
| 1.3.1 | 19 | 灯光页中心「N 盏已开」点开为灯光列表卡片（开关 / 长按调亮度 / 收起） |
| 1.3.2 | 20 | 温控拆为空调 1–4 + 水暖毯 1–2 多设备页；按能力分类与自适应布局；离线置灰；温湿度传感器成对自动绑定 |
| 1.3.3 | 21 | 温控页去掉箭头按钮，改圆内左右滑动切换 + 顶部指示点（可点选），圆外滑动仍翻页 |
| 1.3.4 | 22 | 温控页中心去重：胶囊改「温控 3/6 · 已关」、标题仅设备名、温度加「目标温度」小标、次要行小字 |
| 1.3.5 | 23 | 温控页圆内排版重做：垂直居中、88sp 细体温度、上标单位、双列指标（当前 / 湿度或预设）；补齐 `docs/` 截图与文档 |
| 1.4.0 | 24 | 按实体能力生成操作、全部设备及收藏、六个温控快捷位、空位与网页保存修复 |
| 1.4.1 | 25 | 设备简称、类型和搜索、列表返回及防误触 |
| 1.5.0 | 26 | HA 区域自动归类、网页设置首页和状态同步测试 |
| 1.5.1 | 27 | 恢复圆形风格，灯态和常用设备 H1–H5 通过 |
| 1.6.0 | 28 | 单设备四功能表盘、拖动编辑、独立待机时钟、翻页裁剪和调光 |
| 1.7.0 | 29 | 圆屏快捷设置、HA 免触唤醒、字幕与可选播报，待真机验收 |
| 1.8.0 | 30 | 待机时钟页天气与室内温湿度，网页可开关与选择实体 |

更细的逐版本说明（含修复原因与实测记录）见 [docs/CHANGELOG.md](docs/CHANGELOG.md)。

## 已知限制

- 仅适配 800×800 圆屏，其他分辨率 / 矩形屏未适配。
- 无 Compose，原生 View 自绘（受 Android 5.1 / API 22 限制）。
- 开启 MFA 的 HA 账号需使用长期访问令牌。
- 离线实体：温控页显示「离线」+ `--` 占位，媒体页显示「不可用」，按钮不发请求。
- 本机 Launcher3 卸载后可能残留旧图标：桌面拖拽卸载旧条目再重装。
