# Orbit 1.6.0（28）圆屏开发验收

仅针对 MAGNEO C110001，800 × 800，Android 5.1。应用包名保持 com.orbit.hass。测试端只负责签名、安装、模拟 HA 和反馈，不修改应用源码。

## 在设备端签名

请用设备端既有发布密钥签署本包内的未签名 APK。不要外发密钥或口令。使用 Android SDK Build Tools 的示例命令如下，密码由本人在本机交互输入。

```text
zipalign -f 4 Orbit-1.6.0-unsigned.apk Orbit-aligned.apk
apksigner sign --ks .signing/orbit-release.jks --ks-key-alias orbit --v1-signing-enabled true --out Orbit-signed.apk Orbit-aligned.apk
apksigner verify --min-sdk-version 22 --verbose --print-certs Orbit-signed.apk
adb install -r Orbit-signed.apk
adb shell am start -n com.orbit.hass/.MainActivity
```

先核对证书与当前安装一致。调试签名不同不能直接覆盖。遇到签名冲突先报告，不要自行卸载、清数据或提交密码。仅用模拟 HA 和测试实体，结束后恢复原配置。

## 28 版增量验收

直接覆盖 27，先测 S1，单项结束即回 [Issue #1](https://github.com/qwejun/orbit-hass/issues/1)。只用模拟 HA，暂时关闭自动待机以免打断 S1。不要上传真实设备名、地址、日志、配对码、凭据或签名材料。格式用「28｜S1｜结果｜关键数字」。阻塞两分钟就回报并继续下一项，不重跑 H1–H5。

### S1　左右滑残影优先

确认版本号 28，已在应用前台且没有弹窗。准备两张标题不同且醒目的测试设备表盘 A、B。用手机拍屏或系统录屏对照，观察手指拖着时、松手约 0.4 秒及 1 秒后。手工慢拖到中间停住，反向拖回，再测快速来回 10 轮、首尾循环、进出时钟页和中途取消。期望两页沿同一边界分开，松手仅留目标页，0 次服务请求。记录残影出现在哪个阶段、有几次、是整页还是个别圆钮。

下列命令从模拟表盘开始，左右各拖一次。坐标按 800×800，运行前先确认测试设备和应用前台。截图只在本地看，先核对模拟数据，禁止公开隐私内容。

```text
adb shell dumpsys package com.orbit.hass
adb shell input swipe 680 400 120 400 1200
adb shell "sleep 1; screencap -p /sdcard/orbit28-left.png"
adb pull /sdcard/orbit28-left.png
adb shell input swipe 120 400 680 400 1200
adb shell "sleep 1; screencap -p /sdcard/orbit28-right.png"
adb pull /sdcard/orbit28-right.png
```

若故障仍在，比较同一时刻的系统截图和外拍。两者都出现则报告位置、页面和持续时间。只有外拍出现则单列，先排除相机曝光拖影和面板响应。

### S2　同一台设备换功能

模拟空调 A 提供电源、模式、温度、风速、摆风和预设。另放空调 B 同房间，设备 ID 不同。网页添加 A，拖到第一位保存。圆屏长按右下约 0.5 秒，将风速换成摆风。列表中不应出现 B 的功能。改为已经占用的功能应交换两个圆。选择、取消、换位均应 0 次服务请求。退出应用、强制停止后重启，再扫码核对布局，不能清数据。轻点摆风选一项，核对仅一次请求及目标 ID。另测只有电源的开关，其他三个位置应留空。

### S3　网页排版及待机

添加两个设备、拖动排序、交换圆钮、改名、删除和撤销，保存后逐页核对。只留一个非时钟页时阻止删除。若网页仍开着时圆屏已改过布局，旧配置提交应提示刷新。先选 30 秒，测试最后一次松手约 30–31 秒进入时钟，按住、配对时不打断，唤醒首触只回首页。移除手动时钟页仍可自动待机，设为关闭后不再跳转。

### S4　调光

已开且支持调光的模拟灯，从电源或亮度圆钮上下拖，移动期间只预览，松手只发送一次。横移取消、手势中断线、灯被他人关闭均不发送。仅开关的灯和已关灯上下拖必须为 0 次请求。
