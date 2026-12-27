# Orbit · Home Assistant 圆屏中控

独立 Android 应用（与 MIRA 无关），包名 `com.orbit.hass`，面向 800×800 圆形触摸屏。
原生自绘 5 页界面：概览 / 灯光 / 空调 / 媒体 / 环境。直连 Home Assistant REST + WebSocket，不嵌 WebView，不依赖 HACS/Marketplace。

## 目录

```
orbit-hass-android/
├─ app/src/main/java/com/orbit/hass/
│  ├─ OrbitApp.kt                Application，持有全局 HassRepository
│  ├─ MainActivity.kt            全屏沉浸、圆屏视图、设置浮层、返回键处理
│  ├─ data/
│  │  ├─ HassState.kt            实体状态模型（state/attributes 取值）
│  │  ├─ HassClient.kt           REST：/api/states、/api/services、/api/config
│  │  ├─ HassRepository.kt       WebSocket 长连接、自动重连、服务调用、状态流
│  │  └─ EntityBindings.kt       5 页实体槽位 + 首次连接自动匹配
│  ├─ settings/SettingsStore.kt  地址/令牌/绑定持久化，令牌 AndroidKeyStore AES-GCM 加密，insecureTls 标记
│  ├─ web/
│  │  ├─ WebConfigServer.kt      设置页打开期间启动的局域网配置 HTTP 服务（8765-8785，4 位配对码）
│  │  └─ QrCode.kt               纯 Kotlin 二维码编码器（byte 模式 / EC M / V1-10），与 qrcode 库逐矩阵校验一致
│  └─ ui/
│     ├─ DialPagerView.kt        圆屏自绘：刻度、弧、中心 Hub、4 节点、场景胶囊、箭头、页点、手势
│     ├─ SettingsOverlay.kt      设置页：连接配置、HTTP/HTTPS 探测测试、实体选择器、二维码/网页配置卡片
│     └─ QrCodeView.kt           绘制扫码二维码
├─ app/src/main/assets/webconfig.html  电脑/手机网页配置页（深色、响应式、原生 JS，无外部依赖）
├─ app/src/main/res/             vector 图标（灯/空调/窗帘/音箱/模式/场景）、主题、图标
├─ .signing/                     发布签名（orbit-release.jks + orbit-release.properties）
├─ local.properties              sdk.dir=E:/mira-build/sdk
└─ release-output/
   ├─ Orbit-1.0.0.apk
   └─ Orbit-1.1.0.apk
```

## 5 页与操作

| 页 | 圆屏内容 | 点击动作 |
|---|---|---|
| 0 概览 | 房间、时钟日期、室温湿度；主灯 / 空调 / 窗帘 / 音箱 4 节点；3 个场景胶囊 | 主灯开关、进空调页、窗帘开合、音箱播放暂停、场景 scene.turn_on |
| 1 灯光 | 开灯数量、平均亮度；4 路灯光 | 点按开关；**长按**按 25/50/75/100% 循环亮度；底部全部打开/全部关闭 |
| 2 空调 | 目标温度、室温湿度；制冷/制热/除湿/送风 | 切模式；底部 －/开机·关机/＋ 调温（climate.set_temperature） |
| 3 媒体 | 歌名、歌手、进度、状态；上一首/播放暂停/音量/下一首 | media_player 对应服务 |
| 4 环境 | 温度大字、更新时间与空气质量；湿度 / PM2.5 / CO₂ / 光照 | 只读 |

通用手势：
- 左右滑动圆屏或点两侧箭头翻页，点底部页点直达，顶部弧段随页面旋转
- 点顶部状态条或**长按中心圆环**打开设置
- 返回键：先关设置 → 再回概览页
- 概览页空调节点点一下跳到空调页
- 未绑定节点点一下直接进设置

## 首次配置

安装 `release-output/Orbit-1.2.2.apk`（Android 5.1+，签名指纹 SHA-256 `2d83ccc6…28088`）。

### 方式 A：扫码 / 网页配置

1. 首次启动直接进入扫码页：标题 `Orbit`、二维码、配对码（4 位）、地址 `http://<设备IP>:8765`、底部「跳过」
2. 手机扫码 → 自动带入配对码 → 填写/确认：
   - **HA 地址**：`http://192.168.6.103:8123`、`https://ha.example.com` 或裸 `192.168.6.103:8123`（自动探测 http/https）
   - **长期访问令牌**：HA 网页 → 左下角头像 → 安全 → 长期访问令牌 → 创建 → 复制粘贴
   - **房间名称**，以及各页实体绑定下拉（点「测试并读取实体」后可选）
3. 点「连接」→ 显示版本与实体数量
4. 点「保存」→ 设备立即保存、重连 HA，并自动从扫码页跳到配置页（房间名、实体绑定）
5. 点「跳过」→ 关闭扫码页进入主界面（未配置状态），点顶部状态条或长按圆环中心可再次打开

说明：
- 配对码每次打开设置页重新生成；网页保存接口必须带正确配对码
- 配对码填了之后，令牌可留空 = 沿用设备上已保存的令牌（手机扫码重新调绑定不用再贴令牌）
- 网页地址直接访问 `/api/info` 不返回令牌本身，只返回是否已保存、地址、绑定和 TLS 标记

连接成功后自动拉取 `/api/states`，按域自动绑定：灯 4 路、空调、窗帘、音箱、场景 3 个、温度/湿度/PM2.5/CO₂/光照 传感器；绑定不对的在配置页逐行点选修改。

### 配置页

- 已配置设备打开设置直接进配置页：实时连接状态、房间名称、实体绑定、「重新配置」「保存」。
- 「重新配置」回到扫码页（二维码 + 配对码 + 跳过），改完保存回主界面。
- 已配置后再次扫码，令牌可留空沿用设备上已保存的令牌（只改绑定）。

## HTTP / HTTPS 支持

- `http://host:port` ↔ `ws://host:port/api/websocket`（已开启 `usesCleartextTraffic`，明文 HTTP 可用）
- `https://host:port` ↔ `wss://host:port/api/websocket`
- 仓库地址不带协议时自动探测：先 http 后 https；端口为 443/8443/9443 时先 https
- HTTPS 证书：正常情况走系统信任链；遇到自签名 / 私有 CA 证书时，测试（probe）自动以宽松 TLS 客户端重试一次并标记 `insecureTls`，保存后 REST + WSS 都沿用该标记；设备端直接保存时若首连报证书错误也会自动记住并重试
- 设置的地址统一规范化为带协议形式保存（`HassClient.normalizeBase`）

## 连接与容错

- 连接顺序：`GET /api/states` 拉全量 → `ws://host:8123/api/websocket` → `auth` → `subscribe_events(state_changed)`
- 令牌无效（401 / auth_invalid）：顶部显示「令牌无效」，停止重连，避免触发 HA `ip_ban`
- 断线：1s→2s→4s→8s→16s→30s 指数退避重连，OkHttp 20s ping 保活
- 所有写操作走 `POST /api/services/<domain>/<service>`，失败弹出 HA 返回的 message
- 屏幕常亮（FLAG_KEEP_SCREEN_ON），隐藏系统栏，竖屏锁定

## 构建

```powershell
# 目录：C:\Users\wbj\WorkBuddy\2026-12-16-10-10-16\orbit-hass-android
E:\mira-build\gradle-8.2\bin\gradle.bat :app:assembleRelease --offline
# 产物：app\build\outputs\apk\release\app-release.apk
# 导出副本：release-output\Orbit-1.0.0.apk
```

- Gradle 8.2 / AGP 8.2.0 / Kotlin 1.9.20 / compileSdk 34 / minSdk 22 / targetSdk 34 / Java 17
- 依赖：appcompat 1.6.1、core-ktx 1.12.0、lifecycle-runtime-ktx 2.7.0、okhttp 4.12.0、gson 2.10.1、coroutines 1.7.3（均为本地缓存版本，offline 可编）
- 正式签名固定用 `.signing/orbit-release.jks`（alias `orbit`），以后升级必须用同一份，递增 `versionCode`

## 验证

```powershell
adb install -r release-output\Orbit-1.0.0.apk
adb shell monkey -p com.orbit.hass 1
adb shell screencap -p /sdcard/orbit.png && adb pull /sdcard/orbit.png
```

预期：启动直接进入圆屏概览页（顶部「未配置」灰色状态条），0.5s 后弹出 Orbit 设置；保存正确地址+令牌后顶部变「客厅 · 已连接」绿色，节点随 HA 实体状态点亮/熄灭，HA 里操作实体时圆屏 1 秒内同步。



## 1.2.2 首屏

- 去掉手动填写表单和「关闭」按钮；打开直接显示 `Orbit` 名字 + 二维码 + 配对码 + 地址 + 「跳过」。
- 「跳过」关闭设置浮层，进入 5 页圆屏主界面（未配置时各节点显示未绑定，顶部灰色状态条）。
- 手机网页窄屏不再溢出：配对码/地址用 grid 分栏，输入框 `min-width: 0`，配对码大字号样式只作用于 `#code`。

## 1.2.3 切换修复

- `setPage()` 先摘掉旧 Animator 再 cancel，旧动画 `onAnimationEnd` 不再把 offset 直接跳到终点；快速来回翻页不再闪回上一屏。
- 翻页动画期间箭头 / 页点 / 顶部胶囊照常响应点击（之前动画中 `hits` 被清空，快速连点会丢）。
- 圆屏视图去掉 `LAYER_TYPE_HARDWARE`（改为默认），避免 Android 5.1 上硬件层 + `saveLayerAlpha` 留下上一帧残影。

## 1.2.4 外环与页点重排

- 游标弧从 r=372 移到刻度环外沿 r=362，与刻度共用一套圆；游标扫过的 ±36° 扇区内刻度按距离渐隐，不再叠在弧线上。
- 刻度收窄为 r 340–362（主）/ 352–362（次）。
- 底部页点从 r=359.2 内移到 r=322，避开刻度环与游标弧；左右翻页箭头同步内移到 r=322.2 同一控制环。
- 径向层级：中心球 r≤150 → 场景胶囊 r=288 → 控制环（箭头/页点）r=322 → 刻度+游标环 r=340–367。

## 1.2.5 外环外移

- 刻度环 r 356–378（主）/ 368–378（次），游标弧 r=378，外沿距屏幕边约 17px。
- 控制环（箭头 / 页点）随之外移到 r=334。

## 1.2.6 外环收到实体边框内

- 实拍发现 r=378 时顶部刻度与游标弧末端被圆形边框裁掉；回收到刻度 r 350–370（主）/ 360–370（次）、游标 r=370（光晕外沿 375，距屏幕边 25px），是边框内能放到的最大半径。
- 控制环（箭头 / 页点）r=328。

## 1.2.7 外环贴到可视边缘

- 按实拍标注的红圈拟合：可视屏半径约 389（800 坐标系），此前 370/378 都偏内。
- 刻度环外沿 380（主 358→380、次 370→380），游标弧 r=380（光晕宽 9，外沿 384.5，距可视边约 4.5）。
- 控制环（箭头 / 页点）r=334。

## 1.2.8 去掉蓝色游标弧

- 删除 drawArc 及刻度避让逻辑，外圈只保留 60 格刻度环（主刻度 358→380、次刻度 370→380，共 12 条主刻度 48 条次刻度全显）。
- 页点高亮仍指示当前页。

## 1.2.9–1.2.11 联网检测、圆屏标题、圆形图标

- 扫码头无网络时提示「未连接网络」，并出现「打开 Wi-Fi 设置」按钮（`Settings.ACTION_WIFI_SETTINGS`）。
- 扫码页轮询每 600ms 同时重查本机地址；从系统设置返回时 `MainActivity.onResume` 立刻调 `SettingsOverlay.onHostResume()` 重查，连上 Wi-Fi 后无需重进页面即显示二维码。
- 设置页标题居中并下移到顶部留白 12.5%，避开 800 圆屏顶部收窄区；关闭按钮框内靠右。
- 启动图标改为圆形底盘（透明圆角），匹配本机圆形图标风格。
- 本机 Launcher3 有卸载后残留旧图标条目的问题：首次安装前需用桌面「卸载」拖走旧条目再装，否则桌面会出现两个 Orbit。

## 1.2.12–1.2.13 扫码页居中与跳过按钮

- 扫码页顶部留白 4.8%、底部 15.7%，内容在圆屏内垂直居中；配置页仍保留 12% 顶部留白给右上角关闭按钮避边。
- 「跳过」改为居中小按钮（自适应宽度、13.5sp、内边距 30/10dp），与整宽主按钮区分层级。

## 1.3.0 网页配置支持账号密码登录

- 网页配置新增「账号密码 / 长期令牌」切换，默认账号密码：填 HA 地址（可带结尾 `/`）、账号、密码 → 连接。
- 服务端 `/api/probe` 走 HA `/auth/login_flow` 两步 + `/auth/token` 换 access_token/refresh_token；返回实体列表与登录凭证，`/api/config` 保存后 `HassRepository.saveLogin()` 落盘（refresh_token 同样走 AndroidKeyStore 加密）。
- App 端 `HassRepository.freshToken()` 在 access_token 过期前 60 秒用 refresh_token 自动续期并保存；长期令牌模式不受影响。
- 两步验证（MFA）账号会提示改用长期访问令牌。

## 1.3.1 灯光页汇总可展开为灯光列表

- 灯光页中心「N 盏已开」增加「轻点展开」：点击后展开灯光列表卡片（每盏已绑定灯的完整名称、开关状态/亮度、右侧开关）。
- 列表内轻点一行切换该灯；长按一行按 25/50/75/100% 循环调亮度；右上角「收起」、点击卡片外任意处、返回键或翻页都会收起。

## 1.3.2 温控多设备（空调 / 水暖毯分组）与自适应页面

- 配置拆为「空调 1–4」「水暖毯 1–2」两组槽位；`EntityBindings` 新增 `climates`/`blankets`，旧单槽 `climate` 在首次同步状态时按实体能力自动迁移并清空；Web 配置 JSON 同步输出 `climates`/`blankets` 数组。
- 实体分类 `EntityBindings.isBlanket()`：climate 域、无 cool/fan_only/dry 模式，且 max_temp ≥ 40 或带 preset_modes 或仅 heat/off → 水暖毯；自动绑定在线优先。
- 第 2 页改为多设备温控页：中心上方出现「‹ 空调 1/3 ›」切换条（跨空调/水暖毯循环），标题显示真实设备名，胶囊显示当前类型/序号/状态。
- 空调布局保留四模式（按 `hvac_modes` 标不支持）+ 温度调节按 `target_temp_step` 步进并夹在 `min_temp..max_temp`；水暖毯自适应为 加热 / 电源 / 普通 / 除螨 四角 + 开关机 + 1℃ 调温（25–55℃），辅助显示当前温度与预设。
- 概览页右上节点聚合全部温控：单台显示状态，多台显示「N/M 运行」或「全部已关」，标题按设备类型显示 温控/空调/水暖毯；离线设备在第 2 页显示「离线」且按钮不发请求。
- 温湿度自动绑定改为同前缀成对挑选（优先名称含「温湿度」且在线的一对），已绑到离线传感器时自愈替换；设备上从「加湿器/空气净化器（离线）」换成「卧室 温湿度传感器」，概览页显示 12.9°C / 湿度 46.4%。

## 1.3.3 温控页设备切换改为圆内左右滑动

- 删除中心上方的左右箭头按钮，换成细长指示点（当前设备为高亮长条），点击指示点也可直达。
- 温控页（第 2 页）在中心圆内左右滑动切换空调/水暖毯，顶部胶囊仍显示「空调 N/M · 状态」；在圆外外环区域左右滑动仍用于翻页。

## 1.3.4 温控页中心去重

- 顶部胶囊改「温控 3/6 · 已关」（通用序号 + 状态），中心标题只留设备名，不再拼「空调 · 空调2 空调」。
- 大号数字前加小字「目标温度」，下方次要信息改为小字「当前 12.8°C · 湿度 42%」（水暖毯为「当前 xx°C · 预设 普通」），去掉与目标温度抢眼的大号「室温」行。

## 1.3.5 温控页圆内排版重做

- 垂直居中重排：顶部指示点（更小更淡）、设备名（中等字重）、88sp 细体大号温度（单位上提至上标位）、细分隔线、底部双列指标（当前值 / 湿度或预设，小标签 + 数值，中间淡竖线）。
- 去掉悬浮的「目标温度」小字与零散一行小字，离线/未绑定/无数据状态同步改用新布局。
