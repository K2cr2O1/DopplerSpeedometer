# 多普勒测速仪

一个 Android 原生测速与巡航记录 App。核心是**卫星多普勒速度**优先、位置回归与 IMU 航位推算兜底，
用二维卡尔曼滤波把它们揉成一个平滑速度——过隧道、进电梯、坐高铁时不会突然归零。

- 包名 `dev.doppler.speed`，minSdk 26（Android 8.0），targetSdk 36（Android 16）
- Kotlin + 原生 Canvas 表盘，无 Google Play Services
- 采集跑在 `location` 类型前台服务，熄屏、后台、锁屏继续工作
- Android 16 支持实时动态（Live Update），状态栏标签直接显示实时速度

## 功能速览

| 模块 | 做了什么 |
|---|---|
| 多普勒测速 | `Location.speed` + `speedAccuracy`，σ ≤ 1.2 m/s 优先采信 |
| 位置回归 | 6 s（高铁档 12 s）加权最小二乘 + Huber 重加权，高铁档沿航向一维投影 |
| IMU 航位推算 | `ROTATION_VECTOR` 学设备轴偏置，ZUPT 静止钳零 |
| 出行模式 | 自动 / 汽车 / 普速火车 / 高铁 / 飞机，手动优先于自动 |
| 定位级别 | 高精度 / 标准 / 省电 / 仅基站，逐级降级，最低也能推粗略速度 |
| 记录导出 | 10 Hz CSV、标准 GPX 1.1、探针 JSONL |
| 巡航报告 | 距离、均速、极速、卫星可用率、速度分档占比 |
| 超速提醒 | 超过阈值震动一次，回落 5 km/h 重新生效 |
| 悬浮速度条 | 长按「地图」开关，跨 App 覆盖显示 |
| 底图 | 高德 3D 地图 SDK，WGS84→GCJ-02 纠偏 |
| 模拟测试 | 内置高铁/普速/飞机/连续隧道合成轨迹，没上车也能压测算法 |

## 算法要点

### 速度融合

状态向量 x=[v,b]，v 是地速、b 是加速度计零偏。

- 预测：50 Hz IMU 沿航向积分；
- 更新：GNSS 多普勒（σ 来自芯片）与位置回归择优；
- 新息超过阈值时直接对齐，避免滤波器被野值拖死；
- 静止 2.5 s 触发 ZUPT 钳零，高铁档自动关掉。

### 高铁模式

定位点被车体多径和隧道口重捕拉成几十米跳点，问题不是没数据而是数据在跳。
12 s 窗口 + 沿航向投影 + Huber 降权 + Q_ACC 放大 + 判丢宽容 10 s。
≥120 km/h 持续 15 s 进档，≤90 km/h 持续 30 s 退档。

### 定位级别（四级降级）

| 级别 | 数据源 | 速度来源 |
|---|---|---|
| 高精度 | 卫星 | 多普勒 / 回归 |
| 标准 | 卫星 + 网络 | 同上，差精度时接位移差分 |
| 省电 | 不开卫星 | WiFi/基站位移差分 |
| 仅基站 | 只蜂窝 | 相邻基站定位点位移 |

纯基站解算需要一点数据网络去查基站库；WiFi 蜂窝全断时只能退到系统缓存位置，
标注「缓存 Nmin」，这种状态下没有可推的速度。

## 构建

需要 JDK 17、Android SDK 36、AGP 8.5.2 / Gradle 8.9。

```bash
./gradlew assembleRelease
```

高德 Key 不写入仓库。任选一种方式注入：

```properties
# gradle.properties（本机，不要提交）
amap.api.key=你的Key
```

或 `export AMAP_API_KEY=你的Key` 再构建。

Key 需绑定包名 `dev.doppler.speed` 与本机签名 SHA1
（`apksigner verify --print-certs` 可提取）。
仓库不带任何证书，发布签名请使用自己的 keystore。

## 隐私

- 除高德地图 SDK 自己需要的网络请求外，应用不上传任何数据。
- 轨迹、CSV、GPX、探针日志只写本地 `Android/data/dev.doppler.speed/files/logs`，
  由用户手动分享才会离开设备。
- 探针 JSONL 每行一个定位点，字段 `t, lat, lon, hacc, speed, sigma, sats, cn0, src, mode`，
  可用于离线比对，分享前请自行确认不含敏感位置。

## 许可

本项目以 **GNU Affero General Public License v3.0** 发布，全文见 [LICENSE](LICENSE)。

按 AGPL，如果你修改后通过网络提供服务（不只是分发 APK），也需要公开对应源码。

## 免责声明

测速结果仅供个人记录与工程调试，不作为执法、事故认定或任何法律用途的依据。
