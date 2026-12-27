# Orbit 1.5.1（27）圆屏开发验收

仅针对 MAGNEO C110001，800 × 800，Android 5.1。应用包名保持 com.orbit.hass。测试端只负责签名、安装、模拟 HA 和反馈，不修改应用源码。

## 在设备端签名

请用设备端既有发布密钥签署本包内的未签名 APK。不要外发密钥或口令。使用 Android SDK Build Tools 的示例命令如下，密码由本人在本机交互输入。

```text
zipalign -f 4 Orbit-1.5.1-unsigned.apk Orbit-aligned.apk
apksigner sign --ks .signing/orbit-release.jks --ks-key-alias orbit --v1-signing-enabled true --out Orbit-signed.apk Orbit-aligned.apk
apksigner verify --min-sdk-version 22 --verbose --print-certs Orbit-signed.apk
adb install -r Orbit-signed.apk
adb shell am start -n com.orbit.hass/.MainActivity
```

先核对证书与当前安装一致。调试签名不同不能直接覆盖。遇到签名冲突先报告，不要自行卸载、清数据或提交密码。仅用模拟 HA 和测试实体，结束后恢复原配置。

## 27 版增量验收

以本包替代 26 版。记录当前项即可直接覆盖到 27，不需安装中间版本，不重跑已通过的 24 版 T2、T3、T4、D1。仅用模拟 HA，测试端不改应用代码。每项结束直接回复 [Issue #1](https://github.com/qwejun/orbit-hass/issues/1)「27｜编号｜通过/失败/阻塞｜关键数字」。单项阻塞两分钟先报再跳过。不要上传真实设备、账号、配对码、地址、完整日志或密钥。

| 顺序 | 操作 | 预期 |
| --- | --- | --- |
| H1 | 把模拟灯和风扇放在收藏前两位，轻点首页灯开、关各一次，再长按 1 次 | 中心大时钟，四角为圆形按钮。灯开时暖黄光晕、、实心灯泡带光芒、文字「已开」，关时深色和空心灯泡。恰好两次服务请求。长按只进详情。检查四角和长名称截断 |
| H2 | 点顶部状态再扫码，在网页把右下角改为模拟温控，清空左下，改灯简称，保存并重启 | 扫码页退出、四位置和简称保留。空位只打开扫码页。网页恢复跟随收藏后按收藏顺序显示 |
| H3 | 模拟 HA 让开关继承客厅，风扇覆盖到书房，另有无房间实体。改区域名称并推送更新，另试拒绝读取 | 圆屏按房间和类型交叉过滤，网页重新扫码可见房间。拒绝后仍有全部设备。模拟 HA 未实现注册表可报未覆盖 |
| H4 | 模拟开灯状态下断开 WS，重连前切到关，再恢复 | 断网显示未连接、取消亮色，离线点击零请求，重连后为关 |
| H5 | 设备库滚动进详情再返回，模拟状态在按下和抬起之间变化 | 位置恢复。目标变更时无误操作 |

可仅附完全合成的首页开、关截图，避开扫码页。24 版仍未测的温控顺序、权限和订阅恢复项在本轮有空时补，勿混用版本号。

## 本地回归

在工程根目录运行 `./tests/check.ps1`。使用 JDK 17、Gradle 8.2、Node.js 和首次构建后的 Gradle 依赖缓存。可设置 JAVA_HOME、GRADLE_HOME 和 GRADLE_USER_HOME。测试服务只监听回环地址，使用内存配置及模拟数据，不能替代 Android 持久化、扫码和触控验收。
