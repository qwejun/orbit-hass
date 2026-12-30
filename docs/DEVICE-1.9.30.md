# Orbit 1.9.30（versionCode 64）真机验收单

设备：MAGNEO C110001（圆屏 Android 5.1，800×800），序列号 `11B062483A`。
安装包：`release-output/Orbit-1.9.30.apk`（本地离线 `assembleRelease`，覆盖安装）。

## 本版改动

- 全屋环顶部焦点弧下方的小三角方向修正：原先 `tipY = hcy - rIn + dm(20f)`、`baseY = hcy - rIn + dm(6f)`，尖角朝下指向圆心（方向反了）；现对调为 `tipY = hcy - rIn + dm(4f)`、`baseY = hcy - rIn + dm(18f)`，尖角朝上指向顶部选中的圆点。
- `docs/home-ring-demo.html`、`docs/home-quick-card-demo.html` 原型同步翻转。
- 选中时的顶部光束收短：`bTop` 由 `hcy - rIn - 8` 改为 `hcy - rIn + 2`、`bBot` 由 `hcy - 88` 改为 `hcy - 172`，宽度 112→48 收为 92→40，渐变端点同步，并裁剪到环内侧圆（半径 `rIn`），光束只铺到图标上方、不压环带。
- 其它逻辑、版本号之外的界面不变。

## 真机验证

| 项 | 结果 | 证据 |
| --- | --- | --- |
| 覆盖安装 1.9.30/64 | 通过 | `adb install -r` Success |
| 未选中：全屋环 13/16，顶部三角朝上 | 通过 | `docs/screenshots/33-home-focus-arrow.png` |
| 选中顶部客厅空调：三角朝上指向选中圆点，快捷卡正常弹出 | 通过 | 真机截图（未保存入库，与 33 同帧可见） |
| 选中顶部客厅空调：顶部光束收短到图标上方、不压环带 | 通过 | `docs/screenshots/34-home-focus-beam.png` |
| 未操作任何真实设备 | 遵守 | 全程只点圆点选中，未点开关/温度/窗帘按钮 |

## 备注

- 本版仅改绘制方向，其余 1.9.29 已验证项（快捷卡、9 秒收起、胶囊重弹、翻页、待机）不受影响。
