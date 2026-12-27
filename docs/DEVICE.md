> 当前快捷设置与语音版本见 [1.7.0 验收单](DEVICE-1.7.0.md)。

 > 1.4.0 开发版已取消自动回填和按设备名称分类，快捷位与收藏请看 [新版说明](DEVICE-1.4.md)。以下为 1.3.5 设备记录。

# 设备与部署说明

本文记录 Orbit 运行的硬件环境、屏幕参数、Home Assistant 侧要求、安装升级步骤和已知限制。

## 1. 硬件与系统

| 项目 | 参数 |
|---|---|
| 设备 | MAGNEO C110001 圆形触摸屏终端 |
| 屏幕 | 800 × 800 px 圆形触摸屏，实拍拟合可视半径约 389 px（800 坐标系） |
| 系统 | Android 5.1（API 22） |
| 应用 | Orbit，包名 `com.orbit.hass` |
| 构建 | minSdk 22 / targetSdk 34 / compileSdk 34，Kotlin 1.9.20，AGP 8.2.0，Gradle 8.2 |
| 方向 | 竖屏锁定、全屏沉浸、屏幕常亮（`FLAG_KEEP_SCREEN_ON`） |
| 当前版本 | **1.3.5（versionCode 23）** |
| 签名 | `.signing/orbit-release.jks`（alias `orbit`，SHA-256 指纹 `2d83ccc6…28088`） |

### 圆屏绘制基准

- 所有坐标以 800×800 为基准，实际绘制按 `u = min(width, height) / 800` 等比缩放；圆心固定为 `(cx, cy)`（800 下即 `(400, 400)`）。
- 径向层级（800 坐标系）：

| 区域 | 半径 |
|---|---|
| 中心球（Hub） | r = 144 |
| 顶部连接/摘要胶囊 | y = cy − 308.8 |
| 场景 / 快捷胶囊 | r = 288 |
| 控制环（左右翻页箭头、底部页点） | r = 334 |
| 刻度环 | 主刻度 358 → 380，次刻度 370 → 380，共 60 格（12 主 + 48 次） |
| 可视边缘 | 约 r = 389 |

- 实体节点四角坐标：`(cx ± 167.2, cy ± 167.2)`。
- 圆屏避让：
  - 设置页内容顶部留白 12.5%，标题居中，右上角关闭按钮避开顶部收窄区。
  - 扫码页顶部留白 4.8%、底部 15.7%，标题与二维码垂直居中，底部「跳过」为小按钮。
  - 1.6.0 翻页取消半透明页面叠加，每帧按整数像素分隔两个页面。实测方法见 [验收单](DEVICE-1.6.0.md)。

## 2. 网络与局域网配置服务

- 设备需连接 2.4G/5G Wi-Fi；首次配置时若未联网，扫码页显示「未连接网络」并提供「打开 Wi-Fi 设置」按钮（跳转系统 `WLAN` 设置），从系统设置返回时立即重查网络并刷新二维码。
- 部分路由器/系统需在 WLAN 列表点选「加入」后才会真正上线。
- 配置 HTTP 服务：`WebConfigServer`，端口 **8765–8785**（默认从 8765 起试），仅在扫码页打开期间启动；访问地址 `http://<设备IP>:8765`。
- 每个设置页会话会重新生成 4 位配对码；`/api/config` 必须携带正确配对码。
- `/api/info` 只返回连接状态、地址、绑定、TLS 标记、是否有令牌等，不返回令牌明文。
- 设备与 HA 支持：`http://host:8123` ↔ `ws://host:8123/api/websocket`（已开启 `usesCleartextTraffic`）；`https://` ↔ `wss://`；裸地址自动探测（端口 443/8443/9443 优先 https）；自签名/私有 CA 证书在 probe 阶段自动以宽松 TLS 重试并记住 `insecureTls`。

## 3. Home Assistant 侧要求

- 实测版本：Home Assistant 2026.12.3。
- 登录方式：
  - **账号密码**（默认）：网页配置走 `/auth/login_flow` 两步 + `/auth/token`，拿到 `access_token` + `refresh_token`；Access Token 过期前 60 秒自动续期并持久化。
  - **长期访问令牌**：HA 网页左下角头像 → 安全 → 长期访问令牌 → 创建。
  - 开启两步验证（MFA）的账号请使用长期访问令牌。
- 令牌持久化：`SettingsStore` 使用 AndroidKeyStore AES-GCM 加密保存 `token` / `refreshToken`。
- 实体域与槽位：

| 页面 | 槽位 | 实体域 / 能力 |
|---|---|---|
| 灯光 | 4 路（第 1 路为概览主灯） | `light.*` |
| 温控 | 空调最多 4 台 + 水暖毯最多 2 张 | `climate.*`，按能力自动分类：无 `cool/fan_only/dry` 且 `max_temp ≥ 40` 或带 `preset_modes`、或仅 `heat/off` → 水暖毯；其余为空调 |
| 概览 | 窗帘 1 路 | `cover.*` |
| 媒体 | 音箱 1 路 | `media_player.*` |
| 场景 | 3 个胶囊 | `scene.*`（无实体时占位隐藏/空） |
| 环境 | 温度、湿度、PM2.5、CO₂、光照 | `sensor.*`，温湿度按同前缀成对绑定（优先名称含「温湿度」且在线的一对） |

- 调用的 HA 服务：
  - `light.turn_on`（长按调亮度时带 `brightness_pct`）/ `light.turn_off`
  - `climate.set_hvac_mode` / `climate.set_temperature` / `climate.turn_on` / `climate.turn_off` / `climate.set_preset_mode`
  - `cover.open_cover` / `cover.close_cover`（按当前开合状态切换）
  - `media_player.media_play_pause` / `media_next_track` / `media_previous_track` / `volume_down`
  - `scene.turn_on`
- 状态同步：连接后先 `GET /api/states` 拉全量 → `ws://…/api/websocket` → `auth` → `subscribe_events(state_changed)`；断线按 1s→2s→4s→8s→16s→30s 指数退避重连，OkHttp 20s ping 保活。
- 令牌无效（401 / `auth_invalid`）：顶部显示「令牌无效」并停止重连，避免触发 HA `ip_ban`。

## 4. 安装与升级

```powershell
# 目录：C:\Users\wbj\WorkBuddy\2026-12-16-10-10-16\orbit-hass-android
# 1) 构建（离线可用）
$env:JAVA_HOME = "C:\Users\wbj\Tools\jdk-21.0.12.1"
E:\mira-build\gradle-8.2\bin\gradle.bat :app:assembleRelease --offline
# 产物：app\build\outputs\apk\release\app-release.apk

# 2) 安装 / 覆盖升级
E:\mira-build\sdk\platform-tools\adb.exe -s <设备序列号> install -r app\build\outputs\apk\release\app-release.apk

# 3) 启动
E:\mira-build\sdk\platform-tools\adb.exe -s <设备序列号> shell am start -n com.orbit.hass/.MainActivity
```

- **升级必须使用同一签名**（`.signing/orbit-release.jks`）并递增 `app/build.gradle.kts` 中的 `versionCode`；签名不一致只能先卸载（会清空本机配置，需要重新扫码配置）。
- 本机 Launcher3 存在卸载后残留图标条目的问题：若桌面出现两个 Orbit 图标，先在桌面把旧图标拖拽卸载，再重新安装即恢复为一个圆形图标。
- 版本号规则：`versionName` 1.3.5，`versionCode` 23。

## 5. 首次配置步骤

1. 设备打开 Orbit，首次启动直接进入扫码页：`Orbit` 标题、二维码、4 位配对码、`http://<设备IP>:8765`、底部「跳过」。
2. 手机扫码（自动带入配对码）或用浏览器打开该地址，网页默认「账号密码」模式：
   - 填 HA 地址（如 `http://hiwbj.cn:8123`，末尾带 `/` 会自动规范化）
   - 填 HA 账号 / 密码（或切到「长期令牌」粘贴令牌）
   - 点「连接」→ 探测成功后显示实体列表
   - 设置房间名称、各页实体绑定，点「保存」
3. 设备检测到配置保存后自动跳到配置页；关闭设置即进入主界面，顶部胶囊变为「客厅 · 已连接」，节点随 HA 状态更新。
4. 再次进入配置：点顶部状态胶囊或长按圆环中心；配置页可改房间名与各槽位实体，点「重新配置」回到扫码页重新扫码/换账号。

## 6. 界面与手势速查

| 页面 | 内容 | 交互 |
|---|---|---|
| 设备表盘 | 一台设备及最多四个功能 | 短按执行或选择参数，长按更换并记住，点中心打开设备详情 |
| 时钟 | 显示时间、日期和环形秒针 | 轻触回首个非时钟页 |
| 常用总览 | 房间名、设备库及四个快捷入口 | 轻点开关，长按看详情 |
| 灯光 | 已开盏数、平均亮度、4 路灯光 | 点中心「N 盏已开」展开/收起灯光列表卡片；卡片内轻点一行切换、长按一行按 25/50/75/100% 循环亮度；底部全部打开/全部关闭 |
| 温控 | 设备指示点、设备名、大号目标温度、分隔线、双列指标（当前/湿度 或 当前/预设）；四角模式/预设；底部 －/开关机/＋ | 圆内左右滑动切换设备、点指示点直达；圆外滑动翻页；空调四角为制冷/制热/除湿/送风（不支持的模式置灰并标「不支持」），水暖毯四角为 加热/电源/普通/除螨；温度按 `target_temp_step` 步进并夹在 `min_temp..max_temp` |
| 媒体 | 设备名、歌名/歌手/进度/状态；上一首/播放暂停/音量/下一首 | 对应 `media_player` 服务；离线显示不可用 |
| 环境 | 温度大字、更新时间与空气质量、湿度/PM2.5/CO₂/光照 | 只读 |

通用：
- 圆屏外环区域左右滑动或点两侧箭头翻页；点底部页点直达；顶部弧段随页面移动。
- 返回键：先收起灯光列表 → 再关设置 → 再回概览页。
- 未绑定节点点一下直接进设置。

## 7. 已知限制

- 只适配 800×800 圆屏（MAGNEO C110001），其他分辨率/矩形屏未做专门适配。
- 使用原生 View 自绘，无 Compose（受 Android 5.1 / API 22 限制）。
- 开启 MFA 的 HA 账号不能用账号密码登录，需使用长期访问令牌。
- 离线实体的按钮不发请求：温控页显示「离线」+ `--` 占位；媒体页显示「不可用」。
- `scene` 域没有实体时场景区为空，不会伪造。
- 配置页实体选择器目前一次列出同域全部实体，实体很多（如 `switch` 101 个）时滚动较长。
- 温湿度自动绑定的「同前缀成对」是启发式规则，不对时可在配置页手动改选。
