# Orbit 1.4.1（25）圆屏开发验收

仅针对 MAGNEO C110001，800 × 800，Android 5.1。应用包名保持 com.orbit.hass。测试端只负责签名、安装、模拟 HA 和反馈，不修改应用源码。

## 在设备端签名

请用设备端既有发布密钥签署本包内的未签名 APK。不要外发密钥或口令。使用 Android SDK Build Tools 的示例命令如下，密码由本人在本机交互输入。

```text
zipalign -f 4 Orbit-1.4.1-unsigned.apk Orbit-aligned.apk
apksigner sign --ks .signing/orbit-release.jks --ks-key-alias orbit --v1-signing-enabled true --out Orbit-signed.apk Orbit-aligned.apk
apksigner verify --min-sdk-version 22 --verbose --print-certs Orbit-signed.apk
adb install -r Orbit-signed.apk
adb shell am start -n com.orbit.hass/.MainActivity
```

先核对证书与当前安装一致。调试签名不同不能直接覆盖。遇到签名冲突先报告，不要自行卸载、清数据或提交密码。仅用模拟 HA 和测试实体，结束后恢复原配置。

## 增量验收

先完成 24 版正在进行的测试并记录结果，再切换到 25 版。已通过的基础项无需全部重跑。每项结束在 [Issue #1](https://github.com/qwejun/orbit-hass/issues/1) 回复「25｜编号｜通过/失败/阻塞｜实测数字」。遇阻两分钟先回报并切换下一项。只上报合成数据。

| 编号 | 操作 | 预期 |
| --- | --- | --- |
| D4 | 在手机点模拟灯名称，输入简称并保存。重启应用后分别搜索简称、原名、ID。再清空简称并保存 | 三种搜索均命中同一实体，清空恢复原名，HA 原名与绑定不变 |
| D5 | 准备 81 个模拟传感器和 2 盏灯。手机按传感器筛选并连续显示更多。圆屏切到全部设备，再新增一种模拟设备 | 手机依次显示 40、80、81 行。圆屏能筛选新增类型，收藏页只出现收藏涉及的类型 |
| D6 | 列表滚到中段，进详情再返回。模拟开关处于关闭状态，按住打开按钮，同时从模拟 HA 推送已打开，界面更新后松手 | 原列表位置保留。目标变化后本次触摸发出 0 个服务请求。另单击一次稳定目标应发送 1 次 |

若 D6 未能触发状态变化，单独标记该步骤未覆盖。不要在真实家居设备上做竞态测试。
