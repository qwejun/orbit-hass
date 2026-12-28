# Orbit 1.8.1（versionCode 31）增量验收单

在 1.8.0 基础上，待机天气支持主/备两个天气实体：主实体（如彩云天气）缺失或状态为 `unavailable`/`unknown` 时，自动切到备用实体（如 tianqi 中国天气网）；两者都不可用时整行隐藏。沿用 1.7.0 的签名与安装方式，覆盖安装保留原配置。只读实体状态，不调用 HA 服务。

## 准备

- HA 里同时装好彩云天气（`fineemb/Colorfulclouds-weather`）和 tianqi（`hasscc/tianqi`），生成两个 `weather.*` 实体。
- 测试用模拟 HA 提供 `weather.caiyun`（partlycloudy 26.2°）与 `weather.tianqi`（rainy 19.4°）。

## 网页端（手机）

1. 「时钟待机显示」区域在天气主实体下拉框下方新增「备用天气实体」下拉框，首项为「自动（其他可用天气实体）」，其余列出 HA 的天气实体及当前状况/温度。
2. 主实体选彩云、备用选 tianqi 保存；`/api/info` 的 `savedBindings` 同时保存 `weatherEntity` 与 `weatherBackupEntity`。
3. 清空备用（选自动）保存后 `weatherBackupEntity` 为 null，主实体不变。
4. 网页时钟预览与圆屏同逻辑：主实体不可用时显示备用文字；显式备用也不可用时隐藏；两者皆不可用隐藏。
5. 旧 `expectedPages` 冲突校验不受影响。

## 圆屏端（待机时钟页）

1. 主实体彩云可用：显示「26° 多云」；把彩云置为 `unavailable`，2 秒内切换为 tianqi 的「19° 雨」+ 雨天图标。
2. 两者都置为 `unavailable`：天气行整行隐藏，时间与日期正常；恢复后重新出现。
3. 备用选「自动」且彩云不可用：自动切到 tianqi；显式指定备用但备用也不可用：隐藏，不再跳到其他天气。
4. 强制停止重启后主/备配置保留：彩云不可用时仍切到 tianqi。
5. 待机期间主备切换、推送刷新全程 0 次服务调用；唤醒首触回首页仍 0 请求。
