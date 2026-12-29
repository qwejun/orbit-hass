# Orbit 1.9.15（versionCode 49）验收单

## 背景

- 用户反馈：圆屏已经连上网，但打印机页仍显示「未发现打印机」、设备页没有数据。要求检查设备并修复。

## 排查结论

- HA 与打印机本身正常：`sensor.x2d_20p6bj631300043_print_status` 为 `finish`，进度 100%，90/90 层，任务「微型打磨台」，用量 49g。
- 现场圆屏：首页顶部状态是「连接中」、设备卡片显示「未连接」，App 的 `states` 为空，`PrinterInfo.find()` 找不到 `sensor.*_print_status`，因此显示「未发现打印机」。
- 用圆屏 App 自带的 `/api/probe` 从设备内访问 `https://hiwbj.cn:8181` 成功（严格 TLS，`insecureTls=false`，HA 2026.12.3），说明网络、DNS、IPv6、证书、8181 反代都正常。
- 根因：App 断网恢复/网络切换后连接状态卡在「连接中」，没有自动重连；重启 App 后立即恢复「已连接」，打印机页正常。

## 改动

- `data/HassRepository.kt`：
  - 注册 `ConnectivityManager.NetworkCallback`（`NET_CAPABILITY_INTERNET`）：网络可用且当前不是「已连接/令牌无效」时，清零退避并立即重新发起连接；`stop()` 时注销。
  - `connectNow()` 增加 40 秒看门狗：状态仍停在 `CONNECTING` 时，取消当前 WebSocket 并转入重连调度；连接成功或 401 时取消看门狗。
  - `connectNow()` 的协程体加 `try/catch`：未预期异常不再让协程静默结束，而是转 `scheduleReconnect()`；`buildClient()` 返回空时落到 `NOT_CONFIGURED`，不再停在「连接中」。
  - `scheduleReconnect()` 同时清理看门狗，避免旧连接的超时任务干扰新一轮重连。
- 版本号 1.9.15 / versionCode 49。

## 真机实测（800×800，MAGNEO C110001，Android 5.1，真实 HA 2026.12.3）

- 1.9.15/49 覆盖安装成功。
- 首次启动：首页顶部「已连接」，设备卡片有状态；打印机页显示拓竹 X2D · 3DP-20P-043，已完成 100%，90/90 层，任务「微型打磨台」，用量 49g。
- 断网恢复：在系统 WLAN 设置关闭 Wi-Fi（确认 `wifi_on=0`、`wlan0` 无地址约 30 秒），再打开并重新加入 Xiao_5G。期间 App 进程未重启（始终为同一 PID 3475），回到 App 后首页自动显示「已连接」，设备状态与打印机页均恢复，无需手动重启 App。
- 未做注入声音测试；未操作任何家庭设备。

## 后续关注

- 日常使用中如再遇到 Wi-Fi 切换/断网，观察是否自动恢复「已连接」；若提示「令牌无效」则属于登录过期，需要重新配对登录，不是连接卡住。
