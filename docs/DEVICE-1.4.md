# Orbit 1.4.0（24）圆屏开发验收

仅针对 MAGNEO C110001，800 × 800，Android 5.1。应用包名保持 com.orbit.hass。测试端只负责签名、安装、模拟 HA 和反馈，不修改应用源码。

## 在设备端签名

优先使用带原签名配置的工程执行 gradlew.bat :app:assembleRelease，或对提供的未签名 Release 包使用设备端既有发布密钥。不要外发密钥或口令。使用 Android SDK Build Tools 的示例命令如下，密码由本人在本机交互输入。

```text
zipalign -f 4 Orbit-1.4.0-unsigned.apk Orbit-aligned.apk
apksigner sign --ks .signing/orbit-release.jks --ks-key-alias orbit --v1-signing-enabled true --out Orbit-signed.apk Orbit-aligned.apk
apksigner verify --min-sdk-version 22 --verbose --print-certs Orbit-signed.apk
adb install -r Orbit-signed.apk
adb shell am start -n com.orbit.hass/.MainActivity
```

先核对证书与当前安装一致。调试签名不同不能直接覆盖。遇到签名冲突先报告，不要自行卸载、清数据或提交密码。仅用模拟 HA 和测试实体，结束后恢复原配置。

## 每项做完立即回报

在 [Issue #1](https://github.com/qwejun/orbit-hass/issues/1) 回复「24｜编号｜通过/失败/阻塞｜关键数字」。先单轮，阻塞约两分钟就先汇报并切换下一项。仅回报脱敏后的合成测试结果。

| 顺序 | 操作 | 预期 |
| --- | --- | --- |
| T2 | 有模拟灯时清空灯位 1，保存后重启应用 | 仍为空，其余位置不变 |
| T3 | 同一模拟服务器、同一长期令牌，网页仅改房名 | 5 秒内退出扫码页，房名更新 |
| T4 | 模拟播放器先 unavailable 再 unknown，每次点概览播放和媒体四键 | 总计 0 次媒体请求 |
| D1 | 点首页时钟，新增模拟开关，搜索并收藏；加第二个收藏后置顶，重启 | 顺序保留。移除收藏不删除 HA 实体，也不改灯光快捷位 |
| D2 | 以指定顺序绑定 6 个模拟温控实体，网页仅改房名，重启 | ID 与顺序完全不变。点温控中心可查看全部模式 |
| D3 | 只开关的灯和可调光灯各一个，另加未知域和离线实体 | 只有可调光灯显示亮度档，未知域和离线实体无动作 |
| T5 | 模拟 HA 确认订阅时改变灯状态，再模拟服务端断链一次 | 恢复后终态一致，单独记录是否成功触发重连 |
| T6 | 模拟温控器从 24°C 连点三次加号，步进 0.5°C | 最终 25.5°C。记录上报延迟及请求序列 |

原有灯光、温控、媒体等页是快捷面板。设备库独立显示 HA 实体，不限制为四盏灯或六台温控。一个物理设备可有多个实体。未支持的类型可读，但没有通用写入命令。手机搜索每次显示前 40 个匹配项，可输入更完整的 ID。
