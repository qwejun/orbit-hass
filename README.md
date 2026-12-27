# Orbit · Home Assistant 圆屏中控

独立 Android 应用（包名 `com.orbit.hass`，与 MIRA 无关），面向 **800×800 圆形触摸屏**（MAGNEO C110001，Android 5.1）。
原生 Canvas 自绘 5 页界面：概览 / 灯光 / 温控 / 媒体 / 环境；直连 Home Assistant REST + WebSocket，不嵌 WebView，不依赖 HACS / Marketplace。

- 当前版本：**1.3.5（versionCode 23）**
- 详细设备与部署说明：[docs/DEVICE.md](docs/DEVICE.md)
- 完整版本记录：[docs/CHANGELOG.md](docs/CHANGELOG.md)

---

## 实机截图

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
| 屏幕与运行 | 竖屏锁定、全屏沉浸、屏幕常亮；关闭硬件层避免 Android 5.1 翻页残影 |
| 圆屏几何 | 绘制以 800 为基准（`u = min(w,h)/800`）；中心球 r=144，快捷胶囊 r=288，控制环（箭头/页点）r=334，刻度环 358→380，可视半径约 389 |
| 配置服务 | `http://<设备IP>:8765`（端口 8765–8785，仅设置页打开时启动，4 位配对码每次重生成） |
| 签名 | 固定 `.signing/orbit-release.jks`（alias `orbit`，SHA-256 `2d83ccc6…28088`），升级必须同签名并递增 versionCode |
| 实测 HA | Home Assistant 2026.12.3，691 个实体在线 |

设备详细参数、Home Assistant 侧实体/服务要求、安装升级、手势速查与已知限制见 [docs/DEVICE.md](docs/DEVICE.md)。

---

## 5 页与操作

| 页 | 圆屏内容 | 交互 |
|---|---|---|
| 0 概览 | 房间名、时钟日期、室温湿度；主灯 / 温控 / 窗帘 / 音箱 4 节点 | 主灯开关、温控跳第 2 页、窗帘开合、音箱播放暂停 |
| 1 灯光 | 已开盏数、平均亮度、4 路灯光 | 点中心「N 盏已开」展开/收起灯光列表；列表内轻点开关、长按按 25/50/75/100% 循环亮度；底部全部打开/全部关闭 |
| 2 温控 | 设备指示点、设备名、大号目标温度、分隔线、双列指标（当前/湿度 或 当前/预设）；四角制冷/制热/除湿/送风（水暖毯为 加热/电源/普通/除螨）；底部 －/开机·关机/＋ | **圆内左右滑动**切换空调/水暖毯（或点指示点）；圆外滑动翻页；空调按 `target_temp_step` 调温并夹在 `min_temp..max_temp`，水暖毯 1℃ 步进（25–55℃） |
| 3 媒体 | 设备名、歌名/歌手/进度/状态；上一首/播放暂停/音量/下一首 | 对应 `media_player` 服务；离线显示不可用 |
| 4 环境 | 温度大字、更新时间与空气质量；湿度 / PM2.5 / CO₂ / 光照 | 只读 |

通用手势：
- 圆屏外环区域左右滑动或点两侧箭头翻页，点底部页点直达，顶部弧段随页面移动。
- 点顶部状态胶囊或**长按中心圆环**打开设置。
- 返回键：先收灯光列表 → 再关设置 → 再回概览页。
- 未绑定节点点一下直接进设置。

---

## 首次配置

### 方式 A：扫码 / 网页配置（推荐）

1. 首次启动直接进入扫码页：`Orbit` 标题、二维码、4 位配对码、地址 `http://<设备IP>:8765`、底部「跳过」。
2. 手机扫码（自动带入配对码）或浏览器打开该地址，默认「账号密码」模式：
   - **HA 地址**：如 `http://hiwbj.cn:8123`、`https://ha.example.com` 或裸 `192.168.6.103:8123`（自动探测 http/https）
   - **账号 / 密码**：HA 登录账号，走 `/auth/login_flow` + `/auth/token` 换 `access_token` + `refresh_token`
   - 或切到「长期令牌」粘贴 HA 长期访问令牌（开 MFA 的账号用这个）
3. 点「连接」→ 显示 HA 版本与实体列表。
4. 填写房间名称、选择各页实体绑定 → 点「保存」。
5. 设备检测到保存后自动跳到配置页，并保存登录信息/令牌（refresh_token 过期前 60 秒自动续期）；关闭设置回主界面。
6. 点「跳过」→ 关闭扫码页进入主界面（未配置状态）。

说明：
- 配对码每次打开设置页重新生成；网页保存接口必须带正确配对码。
- 配对码填了之后令牌可留空 = 沿用设备上已保存的令牌。
- 网页直接访问 `/api/info` 不返回令牌本身，只返回是否已保存、地址、绑定与 TLS 标记。

### 方式 B：已在设备上配置后修改

- 点顶部状态胶囊或长按圆环中心打开设置，直接进配置页：连接状态、房间名称、实体绑定列表、「重新配置」「保存」。
- 「重新配置」回到扫码页（新二维码 + 配对码 + 跳过）；改完保存回主界面。
- 自动绑定规则见 [docs/DEVICE.md](docs/DEVICE.md#3-home-assistant-侧要求)；绑定不对可在配置页逐行点选修改。

---

## HTTP / HTTPS 支持

- `http://host:port` ↔ `ws://host:port/api/websocket`（已开启 `usesCleartextTraffic`）
- `https://host:port` ↔ `wss://host:port/api/websocket`
- 裸地址自动探测：先 http 后 https；端口 443/8443/9443 先 https
- HTTPS 证书默认走系统信任链；自签名 / 私有 CA 在 probe 阶段自动以宽松 TLS 重试并记住 `insecureTls`，保存后 REST + WSS 沿用
- 地址统一规范化为带协议形式保存（`HassClient.normalizeBase`）

## 连接与容错

- 连接顺序：`GET /api/states` 拉全量 → `ws://host:8123/api/websocket` → `auth` → `subscribe_events(state_changed)`
- 令牌无效（401 / `auth_invalid`）：顶部显示「令牌无效」，停止重连，避免触发 HA `ip_ban`
- 断线：1s→2s→4s→8s→16s→30s 指数退避重连，OkHttp 20s ping 保活
- 所有写操作走 `POST /api/services/<domain>/<service>`，失败弹出 HA 返回的 message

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
│  │  └─ EntityBindings.kt       5 页实体槽位、水暖毯分类、首次连接自动匹配
│  ├─ settings/SettingsStore.kt  地址/令牌/绑定持久化，令牌 AndroidKeyStore AES-GCM 加密
│  ├─ web/
│  │  ├─ WebConfigServer.kt      设置页期间的局域网配置 HTTP 服务（8765-8785，4 位配对码）
│  │  └─ QrCode.kt               纯 Kotlin 二维码编码器（byte 模式 / EC M / V1-10）
│  └─ ui/
│     ├─ DialPagerView.kt        圆屏自绘：刻度、中心球、4 节点、胶囊、箭头、页点、手势
│     ├─ SettingsOverlay.kt      设置页：配置页、扫码页、实体选择器
│     └─ QrCodeView.kt           绘制扫码二维码
├─ app/src/main/assets/webconfig.html  手机/电脑网页配置页（深色、响应式、原生 JS）
├─ app/src/main/res/             vector 图标（灯/空调/窗帘/音箱/模式/预设）、主题、图标
├─ docs/
│  ├─ DEVICE.md                  设备参数、HA 要求、安装升级、手势、已知限制
│  ├─ CHANGELOG.md               完整版本记录
│  └─ screenshots/               10 张实机/网页配置截图
├─ .signing/                     发布签名（orbit-release.jks + orbit-release.properties，不入库）
├─ local.properties              sdk.dir=E:/mira-build/sdk（不入库）
└─ release-output/               各版本 APK 副本（*.apk 不入库）
```

---

## 构建

```powershell
# 目录：C:\Users\wbj\WorkBuddy\2026-12-16-10-10-16\orbit-hass-android
$env:JAVA_HOME = "C:\Users\wbj\Tools\jdk-21.0.12.1"
E:\mira-build\gradle-8.2\bin\gradle.bat :app:assembleRelease --offline
# 产物：app\build\outputs\apk\release\app-release.apk
```

- Gradle 8.2 / AGP 8.2.0 / Kotlin 1.9.20 / compileSdk 34 / minSdk 22 / targetSdk 34 / Java 17
- 依赖：appcompat 1.6.1、core-ktx 1.12.0、lifecycle-runtime-ktx 2.7.0、okhttp 4.12.0、gson 2.10.1、coroutines 1.7.3（本地缓存可离线构建）
- 正式签名固定用 `.signing/orbit-release.jks`（alias `orbit`），升级必须同签名并递增 `versionCode`

## 验证

```powershell
adb install -r app\build\outputs\apk\release\app-release.apk
adb shell am start -n com.orbit.hass/.MainActivity
adb shell screencap -p /sdcard/orbit.png && adb pull /sdcard/orbit.png
```

预期：启动进入圆屏概览页（未配置时顶部「未配置」灰色胶囊，并自动进扫码页）；保存正确地址+账号密码/令牌后顶部变「客厅 · 已连接」绿色，节点随 HA 实体状态点亮/熄灭，HA 里操作实体后圆屏 1 秒内同步。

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
| 1.2.12 – 1.2.13 | — | 扫码页垂直居中；「跳过」改小按钮 |
| 1.3.0 | 18 | 网页配置支持 HA 账号密码登录（login_flow + token），refresh_token 过期前 60 秒自动续期 |
| 1.3.1 | 19 | 灯光页中心「N 盏已开」点开为灯光列表卡片（开关 / 长按调亮度 / 收起） |
| 1.3.2 | 20 | 温控拆为空调 1–4 + 水暖毯 1–2 多设备页；按能力分类与自适应布局；离线置灰；温湿度传感器成对自动绑定 |
| 1.3.3 | 21 | 温控页去掉箭头按钮，改圆内左右滑动切换 + 顶部指示点（可点选），圆外滑动仍翻页 |
| 1.3.4 | 22 | 温控页中心去重：胶囊改「温控 3/6 · 已关」、标题仅设备名、温度加「目标温度」小标、次要行小字 |
| 1.3.5 | 23 | 温控页圆内排版重做：垂直居中、88sp 细体温度、上标单位、双列指标（当前 / 湿度或预设）；补齐 `docs/` 截图与文档 |

更细的逐版本说明（含修复原因与实测记录）见 [docs/CHANGELOG.md](docs/CHANGELOG.md)。

## 已知限制

- 仅适配 800×800 圆屏，其他分辨率 / 矩形屏未适配。
- 无 Compose，原生 View 自绘（受 Android 5.1 / API 22 限制）。
- 开启 MFA 的 HA 账号需使用长期访问令牌。
- 离线实体：温控页显示「离线」+ `--` 占位，媒体页显示「不可用」，按钮不发请求。
- 本机 Launcher3 卸载后可能残留旧图标：桌面拖拽卸载旧条目再重装。
