# Orbit 1.9.3（versionCode 37）验收单

## 背景

- 1.9.2 扫地机页上线后，用户确认加「清扫开始时自动跳到扫地机页」，并要求**只在待机界面时才跳**。
- 同时询问地图、一键程序按钮的做法，本版仅记录方案，尚未实现。

## 改动

### 扫地机清扫开始自动跳页

- `DialPagerView.onVacuumStates(states, canJump)`：记录上一次 `VacuumInfo.cleaning`，由非清扫变为清扫（或首次连上已在清扫）时触发；只有触发瞬间 `inStandby`（待机时钟标志 `standby` 为真或当前停在时钟页）并且 `canJump`（前台、有窗口焦点、设置页未开、设备库未显示、未在选择功能）且未拖动、无弹窗选择器时才跳。
- 跳转时 `standby = false` 并 `setPage(vacuumIndex, animate = true)`；已在扫地机页则只刷新。
- 非待机界面（正在使用其他页面、设置、设备库、把玩/拖动中等）清扫开始：**不跳，也不挂起待以后补跳**。
- 清扫结束 / 扫地机离线不会触发；扫地机页被删则忽略。
- `MainActivity`：每秒 ticker 与 `repo.states` 每次更新时调用 `dial.onVacuumStates(repo.states.value, canAutoJump())`（与打印机自动跳页并列，两者互不影响）。

### 版本

- `versionCode 37` / `versionName "1.9.3"`；产物 `release-output/Orbit-1.9.3.apk`。

## 真机实测（800×800，MAGNEO C110001）

- 模拟 HA（本机 18123，仅提供扫地机相关实体；设备通过手机配置页配对码切到模拟地址）：
  - 应用空闲 30 秒进入待机时钟页（14:03 待机画面）。
  - 将扫地机由 `docked` 推到 `cleaning`（进度 42%、卧室、12.5 m²、18 分、电量 86%）后约 3 秒内自动从待机时钟跳到扫地机页：青色 42% 环、`清扫中`、`卧室 · 智能档`、chip `扫地机 · 清扫中 42%`、左上「暂停」高亮。
  - 反例：非待机（主界面）状态下应用重启并观察处于 `cleaning` 的扫地机，画面停留在首页（`已连接`），**不**自动跳页。
- 测试后通过 `/api/probe`（账号密码）+ `/api/config` 恢复真实 HA（`http://hiwbj.cn:8123` / `jun`）与完整 bindings；模拟服务已停、临时文件已清，重启后应用连接真实 HA 正常。

## 未做 / 后续方案

- 地图（`image.ke_ting_p10_pro_map_0`）：见下方回复里的两步做法（`/api/image_proxy/<entity_id>` 拉 PNG → 页面内缓存位图并用圆形遮罩绘制）。
- 一键程序按钮（`button.ke_ting_p10_pro_*` 五个）：二级圆盘 / 底部可滑动作条展示并按 friendly_name 调用 `button.press`，待确认交互后再做。
