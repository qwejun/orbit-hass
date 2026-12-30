# Orbit 1.9.28（versionCode 62）全屋「全屏环收尾：麦克风入环 · 环径 768 · 点中心修复」验收单

## 背景

- 1.9.27/61 全屏环真机装机后，用户提出：把麦克风挪进圆内（「可以把麦克风放到圆的中间」）、圆再放大（「圆可以在放大了」）；同时要求把设备桌面上的多个 Orbit 图标只留一个。
- 真机复测还发现：点中心会被同心的「点空白取消选中」热区抢走，打不开控制页。

## 改动

### `ui/DialPagerView.kt`
- **环再放大**：`homeRMid` 304 → 330、`homeBandW` 100 → 108、`homeHcy` 由 `cy-6` 改为 `cy`（居中）；外径 354 → **384（直径 768 ≈ 96% 屏宽）**，已贴圆屏可视半径（约 389）内侧，底缘 784 不再需要给麦克风让位；圆点基准半径 36 → 38、点按命中 48 → 50；速度流光弧从 `rOut+4` 移到外缘内侧 `rOut-3`，避免贴边被圆屏裁掉。
- **页点 / 胶囊位置微调（仅全屋页）**：页点 `hcy + rIn - 74`（y≈602），顶部「全屋 · 已连接」胶囊 `hcy - rIn + 52`（y≈176）。
- **修复点中心被打不开**：`homeBg`（取消选中，圆心 `cy`，半径 400）与 `homeCenter`（圆心 `hcy`）同心后，`ACTION_DOWN` 选命中时 `homeBg` 距离更近被选中。现在把 `homeBg` 与 `hub`/`backdrop` 一样降为最低优先级（`Float.MAX_VALUE`），让位给 `homeCenter` 与设备圆点。
- **取消选中的手势**：环放大到贴边后，环外空白基本没有了；改为**点环内空白**（中心详情 164 半径之外、环内区域）取消选中（仍由 `homeBg` 接住）。`homeMicInside` 属性暴露给上层：`!standby && page == 0`。

### `ui/VoiceView.kt` + `MainActivity.kt`
- 麦克风收进全屋环内底部居中：新增 `micInner = RectF(375, 620, 425, 660)`（中心 400,640）与 `setMicInside(v)`，图标与触控区共用 `mic` 属性；默认 6 点位置（375,752–425,792）保留给其它页与待机时钟。
- `MainActivity.syncVoice()` 每次同步时把 `dial.homeMicInside` 传给 `voiceView.setMicInside(...)`（每秒 ticker、触屏抬起、焦点变化都会触发），`voiceView` 提为 Activity 字段。

## 真机验证（1.9.28 / 62，序列号 11B062483A）

- 启动首页：768 全屏环（直径 96% 屏宽）贴圆屏边缘，无外围 60 刻度、无环上细刻度；中心 13 / 在线 · 共 16 台 / 转一下圆环选设备；麦克风在环内底部居中、页点在其上方；顶部胶囊在环内顶部（`docs/screenshots/23-home-fullscreen.png`）。
- 点底部「窗帘」圆点（275,706）：整环转到窗帘对准顶部并选中，中心放大版图标 / 白色粗体「窗帘」/ 紫色发光「已打开」胶囊，麦克风仍在环内底部（`docs/screenshots/24-home-fullscreen-selected.png`）。
- 沿环带拖动（730,400 → 680,630）：跟手旋转、松手吸附到「空调2 · 已关闭」（`docs/screenshots/25-home-fullscreen-drag.png`）。
- 选中后点中心 (400,420)：打开设备控制页（62 首版 708 环时点窗帘打开窗帘控制页；768 环版点中心打开当前选中设备「客厅空调」控制页，模式/设定列表），**未执行任何开关**。
- 点中心空白 (560,500，半径约 189)：取消选中回到 13，环角度保留。
- 中心左滑：翻到客厅房间页（其它页保持屏幕顶部胶囊、底部页点、外围 60 刻度、麦克风回到屏幕底部 6 点）；右滑：回全屋 768 环，不闪、选中态为未选中 13。
- 等待进入待机时钟页正常（6 点麦克风）；点一下唤醒回全屏环。
- 未实测：点环内麦克风图标（避免启动语音）、长按圆点快捷开关（避免真的开关设备）。

## 设备侧整理（不涉代码）：桌面重复 Orbit 图标只留一个

- 现象：设备桌面有 3 个 Orbit 图标（第一页右列上下 2 个 + 第二页左上 1 个），系统里实际只有 `com.orbit.hass` 一个包（1.9.26 → 1.9.28），无其它 Orbit 包。
- 原因：HelyLauncher（`com.android.launcher3`，`debuggable=true`，APK `HelyLauncher.apk`）数据库 `/data/data/com.android.launcher3/databases/parent_launcher.db` 的 `favorites` 表有 4 条 `title='Orbit'` 的应用条目：`_id 103`（首页右上）、`104`（首页右下）、`105`（第二页左上）、`106`（第二页中上），桌面显示 3 个。
- 处理（保留 app 数据，不卸载 Orbit）：`adb shell run-as com.android.launcher3` 拉出 `parent_launcher.db` 备份 → 本地 SQLite `DELETE FROM favorites WHERE title='Orbit' AND _id IN (104,105,106)`（只留 `_id 103` 首页右上）→ force-stop launcher → 清掉 `-journal` 后把修改后的 db 推回 `databases/parent_launcher.db` → HOME 重启桌面。
- 结果：桌面第一页 = 设置 / 音乐 / 图库 / **Orbit**，第二页 = CatScreen / Mira Monitor / 文件管理；Orbit 只剩 1 个（`docs/screenshots/26-launcher-orbit-single.png`）。原 db 备份保留在本地临时目录（`pl_backup.db`）。
- 备注：该设备 `adb root` 后 shell 仍为 uid 2000、无 `su`、`sendevent` 注入触摸无效，最终走 `run-as`（launcher 可调试）+ 直接改数据库。

## 待确认 / 可继续调

- 环已贴到圆屏可视边（半径 384 / 可视约 389），若还想更贴或略收，改 `homeRMid` / `homeBandW` 即可。
- 全屋页点中心空白取消选中，是否顺手；是否需要在选中态加一句小提示。
- 麦克风在环内底部（中心 400,640）与页点（602）的间距、麦克风触碰语音是否会被环内点击干扰（未实测语音）。
