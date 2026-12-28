# Orbit 1.9.7（versionCode 41）验收单

## 背景

- 圆屏是 Android 5.1（API 22），系统证书库 162 个 CA 中没有 Let's Encrypt 的 ISRG Root X1。
- 用户自建反向代理 `https://hiwbj.cn:8181 → http://192.168.6.103:8123`，证书链为 `hiwbj.cn ← Let's Encrypt YR1 ← ISRG Root YR ← ISRG Root X1`；App 严格 TLS 校验失败，且 `VoiceEndpoint` 拒绝公网 HTTP，语音无法走公网。
- 用户选择方案 1：App 内置 ISRG Root X1 根证书（而不是换证书或改用内网 HTTP）。

## 改动

- 新增 `app/src/main/java/com/orbit/hass/data/OrbitTrust.kt`：
  - 内置 ISRG Root X1 PEM（`letsencrypt.org/certs/isrgrootx1.pem`，SHA-256 `96:BC:EC:06:…:08:C6`，2015-06-04 至 2035-06-04）。
  - 组合信任管理器：先走系统 CA 库（`TrustManagerFactory` 默认），失败再走仅含 ISRG Root X1 的信任库；`SSLContext("TLS")` 提供 `SSLSocketFactory`。
  - 主机名校验、证书链校验规则不变，只是多信任这一个根证书。
- `HassClient.strictHttp`（REST / WebSocket / 语音 WSS 共用）与 `VoiceAudio.http`（TTS 音频下载）改用 `OrbitTrust` 的 SSLSocketFactory 与 TrustManager。
- `insecureHttp`（探测时的自签名回退）与 `VoiceEndpoint` 规则不变：`https://` 且 `insecureTls=false` 才允许语音。
- 版本号 1.9.7 / versionCode 41。

## 真机实测（800×800，MAGNEO C110001，Android 5.1，真实 HA 2026.12.3）

- `Orbit-1.9.7.apk` 覆盖安装成功（versionCode 41 / 1.9.7），原数据与绑定保留。
- 圆屏 `/api/probe` 探测 `https://hiwbj.cn:8181`（账号密码登录）：`ok=true`、`insecureTls=false`、`Home Assistant 2026.12.3`、713 个实体 → **严格 TLS 校验通过，未走 insecure 回退**。
- 通过 `/api/config` 把圆屏地址从 `http://hiwbj.cn:8123` 切到 `https://hiwbj.cn:8181`：`resolvedUrl=https://hiwbj.cn:8181`、`insecureTls=false`，绑定配置逐字段一致（8 个页面）；保存后自动重连，主界面显示「已连接」，REST 与 WebSocket 正常。
- 快捷设置开启「免触唤醒」→ 确认框显示主机 `hiwbj.cn` → 主界面状态胶囊显示「🎤 xiao zhi」，说明 WSS 语音会话经 8181 建立并进入等待唤醒；真人喊“小智”的唤醒灵敏度待现场验证。
- 意外记录：验证过程中一次点击误触了 X2D 仓灯（由关变开），已立即点回关闭并截图确认「已关」，之后未再操作任何设备。

## 说明

- 只新增一个根证书信任锚，不跳过主机名或链校验；后续反代若换成 ZeroSSL 等证书，系统 CA 库仍在信任列表内，无需再改 App。
- Let's Encrypt 证书链里的中间证书由服务端下发，App 只需补根证书。
