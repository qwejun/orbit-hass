# Orbit 1.9.32（versionCode 66）真机验收单

设备：MAGNEO C110001（圆屏 Android 5.1，800×800），序列号 `11B062483A`。
安装包：`release-output/Orbit-1.9.32.apk`（本地离线 `assembleRelease`，覆盖安装）。

## 问题

装上 1.9.31 后正常约半小时，设备直接显示「令牌无效」；HA 日志 16:51:10 仅一条 `/api/websocket` invalid authentication。

## 原因

1.9.31 只按设备时钟比较 `tokenExpiresAt` 决定是否刷新；设备时钟与真实时间有偏差时 access_token 已实际过期但 App 以为未到期。WebSocket 带过期令牌连接收到 `auth_invalid` 直接置 `AUTH_FAILED`，REST 401 也直接置 `AUTH_FAILED`，均未尝试刷新。

## 本版改动

- 新增 `HassRepository.forceRefreshToken(stale)`：不看时钟，直接用 refresh_token 调 `/auth/token` 换新令牌并持久化（10 秒内不重复刷新）。
- `openSocket` 收到 `auth_invalid`、`connectNow` / `refreshStates` 收到 401、`callService` 收到 401 时，先 `forceRefreshToken` 并重试一次；刷新或重试仍失败才置 `AUTH_FAILED`（「令牌无效」）。
- `freshToken()`：`tokenExpiresAt > now + 1860` 视为异常（时钟偏差/外部写入），按过期先刷新。

## 真机验证

| 项 | 结果 | 证据 |
| --- | --- | --- |
| 覆盖安装 1.9.32/66 | 通过 | `adb install -r` Success，versionName=1.9.32 / versionCode=66 |
| 启动恢复 13/16、不显示「令牌无效」 | 通过 | [36-home-1.9.32.png](screenshots/36-home-1.9.32.png)（设备 17:19 上线安装，原令牌 16:51 已过期，启动即自动刷新续期） |
| 点麦克风进入聆听 | 通过 | [36-voice-listening-1.9.32.png](screenshots/36-voice-listening-1.9.32.png)（「正在聆听」） |
| HA 无新认证失败 | 通过 | `api/error_log` 最后一条 invalid authentication 停在 16:59:32，17:19 之后无新增 |
| 未操作任何真实设备 | 遵守 | 仅点麦克风进入聆听，未说话、未触发任何设备动作 |
