# Orbit 1.9.1（versionCode 35）验收单

## 背景

- 反馈一：左右两侧的小箭头（控制环 r=334 上的两个圆形按钮）不想要了。
- 反馈二：打印开始时会自动跳到打印机页吗？——1.9.0 不会，1.9.1 加上。

## 改动

### 1. 去掉左右翻页箭头

- 删除 `drawArrows()`（`DialPagerView.kt`）及其在 `drawOverlays()` 的调用，两个圆形箭头按钮和它们的热区（`prev`/`next` 命中）一并移除。
- 底部页点、顶部状态胶囊不变；翻页仍可用左右滑动或点底部页点。

### 2. 打印开始自动跳到打印机页

- `DialPagerView.onPrinterStates(states, canJump)`：记录上一次观察到的 `PrinterInfo.running`；由「非打印中」变为「打印中」（`running`/`prepare`/`slicing`）时置待跳转 `printerJumpPending`；首次连上时已在打印同样视为待跳转。
- 主界面空闲时才真正翻页（`setPage(printerIndex, animate = true)`）：待机时钟页、正在拖动、有弹窗选择器（`picker`）时不抢手势，挂起等待。
- `MainActivity` 在 `repo.states` 每次更新时以及每秒 ticker 中调用 `onPrinterStates(repo.states.value, canAutoJump())`；`canAutoJump()` = 应用在前台且有窗口焦点、设置页未打开、设备库未显示、未在选设备功能。因此弹层关闭/唤醒/退出待机后，挂起的跳转会在 1 秒内执行。
- 打印机页被用户从页面里删掉时，待跳转直接清除，不报错。

## 真机实测（800×800，MAGNEO C110001）

- 35 版 Release 用原发布证书签名（SHA-256 `2d83ccc6…28088`）覆盖安装；首页和其他页面左右两侧不再有箭头圆钮（与 1.9.0 截图比对，r=334 位置已空，仅剩底部页点）。
- 模拟 HA（704 个真实实体，`_print_status` 初始 `idle`）：
  - 启动后 7 秒：停在首页，未跳转（空闲不跳）。
  - 模拟服务在 WebSocket 上推送 `state_changed`（`print_status` → `running`）后：主界面自动翻到打印机页，显示「打印中」、chip「打印机 · 打印中」。
  - 待机时钟页期间推送打印开始：画面仍停在时钟（不强制唤醒）；轻点唤醒后 1 秒内自动落到打印机页。
- 测试后已通过 `/api/config` 恢复真实 HA（`http://hiwbj.cn:8123`，账号 jun）与真实令牌，应用重启后显示已连接、原 7 页布局（含 printer），模拟服务已停、临时文件已清。

## 未变

- 打印机页 HUD 进度环与页内动效、AMS 料盘、温度列、仓灯、seed 逻辑均与 1.9.0 一致。
- 待机三组布局、流星拖尾、1.9.0 的回退（静态外围刻度）均未改。
- `webconfig` 页面与测试未改；版本号 `1.9.1` / `35`。
