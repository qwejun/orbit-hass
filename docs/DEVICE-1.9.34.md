# Orbit 1.9.34（versionCode 68）真机验收单

设备：MAGNEO C110001（圆屏 Android 5.1，800×800），序列号 `11B062483A`。
安装包：`release-output/Orbit-1.9.34.apk`（本地离线 `assembleRelease`，覆盖安装）。

## 本版改动

- 全屋旋转环顶部不再绘制青色焦点弧（外柔光 + 4.4 亮弧 + 1.8 内侧细弧）与朝上指向选中圆点的小三角；顶部只保留设备圆点本身。
- 原型 `docs/home-ring-demo.html`、`docs/home-quick-card-demo.html` 同步删除焦点弧与三角。

## 真机验证

| 项 | 结果 | 证据 |
| --- | --- | --- |
| 覆盖安装 1.9.34/68 | 通过 | `adb install -r` Success |
| 全屋页 13/16，顶部无青条与小箭头 | 通过 | [39-home-no-focus-arc.png](screenshots/39-home-no-focus-arc.png) |
| 未操作任何真实设备 | 遵守 | 仅启动截屏 |
