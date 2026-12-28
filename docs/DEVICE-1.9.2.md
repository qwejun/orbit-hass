# Orbit 1.9.2（versionCode 36）验收单

## 背景

- 用户问「我的扫地机界面是什么样的」，确认 1.9.1 只有通用设备条目（状态 `docked` 显示英文、四角无动作）；随后要求「先做扫地机页」。

## 改动

### 1. 扫地机数据快照 `data/VacuumInfo.kt`

- 自动发现：取 HA 中 `vacuum.*` 实体（优先非 unavailable，其次 entity_id 字典序），前缀为其 object_id（本机 `ke_ting_p10_pro`）。
- 状态：以 `vacuum` 实体状态为主，结合 `sensor.<prefix>_status` 细化：`docked` + `charging/completed` → 充电中 / 已充满；`washing_the_mop` 等 → 洗拖布中；`emptying_the_bin` → 集尘中；`cleaning` 在拖地类状态时为「拖地中」；其余 `returning` 回充中、`paused` 已暂停、`error` 故障、`unavailable` 离线、`idle` 空闲。
- 读数：`battery`（%）、`cleaning_progress`（%）、`current_room`、`cleaning_area`（m²）、`cleaning_time`（分，超过 1 小时显示 `X 时 Y 分`）、`fan_speed`（quiet/balanced/turbo/max/max_plus/off/smart_mode/custom → 安静/标准/强力/最大/超强/关闭/智能/自定义；`fan_speed_list` 用于循环）。
- 模式行：`select.<prefix>_cleaning_mode` + `select.<prefix>_mop_intensity` → 如 `清扫 智能 · 拖地 智能`。
- 告警（优先吸尘错误，再基座错误，再缺水）：`sensor.<prefix>_vacuum_error` 常见 30 种映射中文；基座实体前缀与主机不同，按 `sensor.*_dock_error` 反查（`ke_ting_p10_pro` → `p10_pro_dock`），映射 `water_empty` → 清水箱缺水、`waste_water_tank_full` → 污水箱已满等；`binary_sensor.<prefix>_water_shortage = on` → 清水箱缺水。吸尘错误 / `error` 为红色严重告警，其余为橙色提醒。
- 基座水箱：`binary_sensor.<dock>_clean_water_box / dirty_water_box / cleaning_fluid` → 清水 / 脏水 / 清洁液 指示。
- 耗材：主刷 / 边刷 / 滤网 / 传感器 / 基座滤网 `*_time_left`（小时），任一项为负视为超期，取最严重一项提示（本机边刷 −325h → `边刷需更换`）。

### 2. 扫地机页 `vacuum`（第 9 种页面，code 8）

- `DialPage.kinds` 末尾追加 `"vacuum"`（printer=7 不变），默认表盘仍 6 页；首次连上发现 `vacuum.*` 后由 `HassRepository.seedVacuumPage()` 自动插到时钟页之前，只种一次（`SettingsStore.vacuumPageSeeded()` / `vacuum_page_seeded`），之后可在网页删除或再添加。
- 布局（800 设计坐标，与打印机页同一套 HUD 视觉）：
  - 顶部：`P10 Pro · 扫地机` + 右上角电量条（电池图标 + 百分比，充电时填充变绿，≤15% 红）。
  - 四角紧凑圆钮（半径 37，不挡环）：左上 清扫/暂停/继续（`vacuum.start` / `vacuum.pause`）、右上 回坞（`vacuum.return_to_base`，已回坞/空闲时置灰）、左下 找机（`vacuum.locate`，准星图标）、右下 档位（风扇图标 + 当前档位中文，点按循环 `fan_speed_list` 并调 `vacuum.set_fan_speed`）。断线或离线时全部置灰不可点。
  - 进度环（R=142）：清扫 / 暂停 / 回充时环显示清扫进度、中心大数字为进度百分比、下方副行 `房间 · 档位`；停靠 / 空闲 / 充电时环显示电量、中心大数字为电量百分比、副行为「电量」。60 段弧形栅格 + 外圈 24 根刻度针 + 端点激光指针，约 30fps 的刻度光波、进度流光、指针呼吸（清扫中/充电中）仅本页可见时驱动。
  - 模式 / 告警行（cy+190）：优先告警（红/橙），否则模式行，离线显示「扫地机离线」。
  - 三列（cy+226/258）：房间 / 面积 / 用时。
  - 底部（cy+292）：清水 / 脏水 / 清洁液 三个水箱指示点（有则实心彩色、无则空心）+ 耗材超期提醒（橙色）。
  - 顶部胶囊：`扫地机 · 充电中 84%` / `清扫中 42%` / `已暂停 42%` / `离线` / `未发现扫地机`；点中心圆盘打开设备库该实体详情。
- `DeviceCatalog`：补充 `cleaning/returning/docked/error` 状态中文、vacuum 的 `paused` 显示「已暂停」；`actions()` 新增 vacuum 分支（开始清扫、暂停、回坞、找机、各档位），设备库详情中可直接调用。
- 手机网页：新增 `vacuum` 图标、模板名「扫地机」、`vacuumSummary()`、预览四块（状态 / 电量 / 清扫进度 / 房间）、侧栏摘要与 `labelState` 映射。

## 真机实测（800×800，MAGNEO C110001）

- 36 版 Release 用原发布证书签名（SHA-256 `2d83ccc6…28088`）覆盖安装到真机；打开后自动在 printer 与 clock 之间种出扫地机页（页面顺序 home, lights, climate, media, environment, printer, vacuum, clock）。
- 真实 HA（`hiwbj.cn:8123`，704 实体，`vacuum.ke_ting_p10_pro` = `docked` / status `charging`）：显示「充电中」绿色 79%→84% 环（电量随充电上涨）、chip `扫地机 · 充电中 84%`、电量条 84%、四角 清扫/回坞(灰)/找机/档位 智能、橙色 `清水箱缺水`、`客厅 / 49 m² / 54 分`、`清水` 实心 + `脏水/清洁液` 空心、`边刷需更换`。
- 模拟 HA（704 真实实体）逐场景验证：
  - `cleaning` + 进度 42% + 房间卧室 + 面积 12.5 + 用时 18.4 + 电量 86：蓝色环 42%、`清扫中`、副行 `卧室 · 智能档`、左上变「暂停」并高亮、chip `扫地机 · 清扫中 42%`、`清扫 智能 · 拖地 智能`、`卧室 / 12.5 m² / 18 分`。
  - `paused`：琥珀色环 42%、`已暂停`、左上变「继续」。
  - `error` + `vacuum_error=main_brush_jammed`：红色环与红色数字、`故障`、模式行位置红字 `主刷缠绕`。
  - 点按四角按钮实测服务调用（模拟服务记录）：`vacuum.set_fan_speed {fan_speed:'custom'}`、`vacuum.return_to_base`、`vacuum.locate`、`vacuum.pause` 参数与实体正确。
- 回归：`tests/webconfig.test.cjs` 6 组 PASS（含 vacuumSummary、电量、清扫进度、模板存在）；`CatalogCheck` 新增「vacuum snapshot, battery, progress, room/area/time, fan, dock tanks, warning, consumable, offline」PASS。
- 测试后已通过 `/api/config` 恢复真实 HA（`http://hiwbj.cn:8123`，账号 jun）与真实令牌，应用重启后已连接；模拟服务已停、临时文件已清。

## 未变 / 说明

- 打印相关页、待机布局、环境页、语音设置等均未改。
- 本版**未**加「清扫开始时自动跳到扫地机页」（仅打印有自动跳转）；扫地机页可在网页增删、改名。
- 未加地图/摄像头画面与一键程序按钮（HA 中 `button.*_sao_di` 五个程序未接入页面）。
- 版本号 `1.9.2` / `36`；产物 `release-output/Orbit-1.9.2.apk`。
