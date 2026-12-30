# Orbit 1.9.31（versionCode 65）真机验收单

设备：MAGNEO C110001（圆屏 Android 5.1，800×800），序列号 `11B062483A`。
安装包：`release-output/Orbit-1.9.31.apk`（本地离线 `assembleRelease`，覆盖安装）。

## 问题：点麦克风提示「语音认证失败」

- 文案来自 `AssistSession`：HA WebSocket 对语音连接返回 `auth_invalid`（App 用保存的 access_token 认证被拒）。
- 实际原因：设备上 access_token 已过 30 分钟有效期；App 用 refresh_token 刷新时 HA 返回 400（refresh_token 绑定的 client_id 与 App 的 `http://orbit.local/` 不一致），`freshToken()` 刷新失败后静默沿用旧令牌。已连上的状态 WebSocket 不会重新认证，所以全屋页仍显示 13/16、天气室温正常；语音每次新开 WebSocket 才会暴露认证失败。

## 本版改动

- `HassRepository.freshToken()`：刷新被 HA 拒绝（`r.code == 401`）时立即置连接状态为 `AUTH_FAILED`（「令牌无效」），提示重新登录，不再静默保留旧令牌。
- `VoiceController`：收到「语音认证失败」时调用 `repo.refreshStates()` 用 REST 复核令牌，失效即切「令牌无效」。
- 现场用 App 相同的 `client_id = http://orbit.local/` 重新登录 HA，经设备本机配置接口（配对码 9525）写回 access/refresh token，7 页表盘与绑定不变。

## 真机验证

| 项 | 结果 | 证据 |
| --- | --- | --- |
| 覆盖安装 1.9.31/65 | 通过 | `adb install -r` Success |
| 启动后全屋 13/16、麦克风图标恢复青色 | 通过 | 真机截图 |
| 点麦克风进入「正在聆听」 | 通过 | `docs/screenshots/35-voice-listening.png` |
| 未操作任何真实设备 | 遵守 | 仅点麦克风进入聆听，未说话、未触发任何设备动作 |
