# Orbit 1.9.29（versionCode 63）全屋「停稳弹出快捷开关卡」验收单

## 背景

- 1.9.28 之后用户问：「比如说我转到水暖毯，能直接弹出来对应的开关吗」；讨论后定方案：环转到设备停稳约 0.3 秒后，在中心弹出这台设备的毛玻璃快捷开关卡，点一下就能开关，不用再进控制页。
- 原型 `docs/home-quick-card-demo.html`（commit `a8cdafa`）先用真机 768 环比例在浏览器里做过：自动转到水暖毯 → 弹出大开关 → 点击开/关 → 拖动卡片收起 → 停在离线筒灯弹离线卡 → 点空白回 13，全部实测通过；用户确认「可以」后做到真机。

## 改动

### `ui/DialPagerView.kt`（全屋环页）

- **弹出时机**：旋转/吸附动画结束（或点圆点转正到位）后 `homeSettleAt = now + 270ms`；到点后卡片以 `easeOutBack`（300ms）从 0.84 弹到 1；开始拖动环、点圆点转正、翻页/待机时立刻 `hideHomeCardNow()`；自动收起用 150ms 内收。
- **卡片状态机**：`homeCardAnim / homeCardTarget / homeCardT0 / homeCardFrom / homeSettleAt / homeCardAutoHidden / homeLastAct`；卡片弹出后 9 秒（`HOME_CARD_AUTO_HIDE`）无操作自动收起成原来的状态胶囊形态；收起后轻触状态胶囊重新弹出；点卡片或任一控件都会重置 9 秒计时。
- **按设备类型出卡**（`homeCardLayout`）：
  - 开关类（switch / input_boolean / fan / humidifier / 非调光 light）：`开关` 或 `灯光` + 大拨钮（track 108×58，knob 23，拨钮带 16/s 缓动）。
  - 可调光灯（`light` 且 `DeviceCatalog.dimmable` 或有 `brightness` 属性）：开关行 + 下方亮度滑条（太阳图标、轨道 210、填充渐变、百分比；按住/拖动滑条实时调光，拖动中按 110ms 节流发 `light.turn_on {"brightness_pct": pct}`，松手补发最终值；灯关着时点/拖滑条也会点亮）。本机 HA 现有灯均为 onoff，此卡型未在真机出现。
  - 温控/空调（climate）：开关行 + 温度 − / +（读 `temperature / min_temp / max_temp / target_temp_step` 做量程与步进对齐后 `climate.set_temperature`）；名称含「空调」标「空调」，其余（如水暖毯）标「温控」。
  - 窗帘（cover）：`打开` / `关闭` 两个按钮，当前状态高亮，发 `cover.open_cover / close_cover`。
  - 扫地机 / 打印机 / 媒体 / 其他域：状态文字（待机/正在清扫、空闲/打印中、播放状态…）+「查看」按钮（`onHomeCellTap`）。
  - 离线设备：开关置灰 +「已离线」+「设备离线 · 无法控制」，点卡片不做任何动作。
- **乐观状态**（点下去立刻变，等 HA 状态回来对齐，过期自动失效）：开关/窗帘 `homePowerId/homePowerOn/homePowerAt`（1.8s）、亮度 `homeBrightId/homeBrightPct/homeBrightAt`（2.6s）、温度 `homeTempId/homeTempVal/homeTempAt`（3.0s）；亮度覆盖期间同时把灯按「已开」画 1.5s。
- **中心布局联动**：卡片弹出时图标 278→246、78→66，设备名中心 374→310、字号 ×0.88；状态胶囊淡出；卡片位于 y=354（`hcy - 46`），宽 344；卡片下方提示改为「轻触名称进入控制页」；未选中中心提示改为「旋转圆环选择设备」；去掉「点状态胶囊 · 弹出开关」提示。
- **热区与命中优先级**：`hitPriority`（0 具体控件 / 1 卡片整块 `homeCardBlank` / 2 背景 `hub/backdrop/homeBg`），`ACTION_DOWN` 先按优先级再按离中心距离取命中。卡片内：`homeCardPower / homeCardSlider / homeCardMinus / homeCardPlus / homeCardOpen / homeCardClose / homeCardView / homeCardBlank`；卡片上方图标/名称为 `homeCardDetail`（进原控制页/设备库）；收起态 `homeCardPill` 重弹卡片 + `homeCardDetail`；环内其余空白（半径 262 内）为 `homeBg`（取消选中，最低优先级）。
- **滑条手势**：`homeSliderActive` 在 `ACTION_DOWN` 命中 `homeCardSlider` 时接管（取消 `DialDrag` 与长按），`ACTION_MOVE` 实时改亮度并重绘，`ACTION_UP` 补发最终值；`ACTION_CANCEL` / 翻页 / 待机 / 卸载时清理。
- **修复真机发现的两个问题**：
  1. 首次选中设备卡片不弹：`homeLastAct` 初始为 0，自动收起判断 `now - homeLastAct > 9000` 在卡片首次打开时立即命中，直接置 `homeCardAutoHidden = true`。现在自动收起仅在卡片已展开（`homeCardTarget == 1`）后判断；`spinHomeRing` 的 `dist < 0.01` 分支也重置 `homeCardAutoHidden = false`（重复点同一圆点可重新弹卡）。
  2. 文案去掉口语化：「点状态胶囊 · 弹出开关」删除；「点上方名称 · 进完整控制」改为「轻触名称进入控制页」；「转一下圆环选设备」改为「旋转圆环选择设备」；水暖毯（climate）标签由「空调」改为「温控」；名称上移、卡片下移 6，避免文字贴卡片边。
- 原有：环上拖动旋转/惯性吸附、点圆点转正、长按圆点快捷开关、左右翻页、返回键先取消选中均保留。

### 原型与版本

- `docs/home-quick-card-demo.html`：停稳弹卡交互原型（真机 768 环换算到 800 画布，`#pick=N` 可看各类型卡片：9 水暖毯、7 吸顶灯、0 客厅空调、8 窗帘、14 扫地机、3 离线大灯），提示文案已与真机同步。
- `app/build.gradle.kts`：1.9.28 / 62 → **1.9.29 / 63**。

## 构建与验证

- 本地离线编译 `gradle --offline :app:assembleRelease` 通过，APK：`release-output/Orbit-1.9.29.apk`。
- **真机 1.9.29/63 验证通过**（MAGNEO C110001，11B062483A）：
  - [x] 启动首页 13 / 在线 · 共 16 台，无卡片；未选中提示「旋转圆环选择设备」。
  - [x] 点「水暖毯」圆点 → 停稳弹出「温控 / 40°C − +」卡（水暖毯在 HA 为 climate 实体，量程 25–55、步进 1），圆点与中心同步高亮；截图 `27-home-quick-card-blanket.png`。
  - [x] 点「浴霸灯」→「灯光」开关卡；截图 `28-home-quick-card-light.png`。
  - [x] 点「客厅空调」→「空调 / 25°C − +」卡；点「空调2」→「空调 / 26°C − +」卡；截图 `29-home-quick-card-ac.png`。
  - [x] 点「窗帘」→「打开 / 关闭」卡，当前「打开」高亮；截图 `30-home-quick-card-cover.png`。
  - [x] 点「筒灯」→「已离线」置灰卡 +「设备离线 · 无法控制」；截图 `31-home-quick-card-offline.png`。
  - [x] 点「P10 Pro」→「待机 + 查看」状态卡；截图 `32-home-quick-card-vacuum.png`。
  - [x] 沿环拖动（水暖毯 → 浴霸灯）卡片立即收起，停稳后为新设备重新弹出卡片。
  - [x] 点卡片外环内空白 (500,560) → 取消选中回 13（点更外侧 560,620 不取消，属环带区域）。
  - [x] 轻触上方名称（浴霸灯）→ 打开原设备控制页（只查看，未执行开关）。
  - [x] 9 秒无操作 → 卡片收起成状态胶囊（无额外提示文字）；轻触状态胶囊 → 重新弹出卡片。
  - [x] 左滑到客厅房间页、右滑回全屋不闪；卡片/控件/滑条未触发任何真实设备控制（遵守「不要控制我的设备」）。
  - [ ] 亮度滑条卡：本机 HA 灯均为 onoff，无真机样本；交互逻辑与原型一致，待有可调光灯时再验证。
- 说明：装机时 Orbit 显示「全屋 · 令牌无效」，HA 侧登录与 `/api/states` 正常（738 个状态），为设备上保存的 HA 登录令牌失效；用设备本机网页配置接口 `/api/config` 以同一 HA 账号 `jun` 重新登录写回 access/refresh token，原有 7 页表盘与绑定不变，连接恢复 13 / 16。未改动任何设备实体状态。

## 待确认 / 可继续调

- 卡片位置/大小/高度（当前宽 344、顶部 y=354、开关卡高 116、温控/灯光滑条 188、窗帘 128、状态/离线 122）是否合适；
- 9 秒自动收起时长是否合适；弹出延迟 270ms；
- 灯亮度滑条拖动时按 110ms 节流发服务，若 HA 响应慢是否调大间隔；
- 「轻触名称进入控制页」提示文案是否保留。
