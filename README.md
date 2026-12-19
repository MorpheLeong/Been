<p align="right">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>

# Been

**一款本地优先的 Android 生活轨迹应用，附带 AI Passport 实体打卡联动。**

Been 源于我记录个人动向的习惯。最初它是一个基于 AI Passport 的纯手动打卡工具；后来朋友提起早年的 **Moves**，让我决定把它升级为一款能全天自动记录“停留与出行”的生活轨迹应用——而 AI Passport 硬件端的手动打卡，则保留为随时按一下就能留痕的轻量甜点。

## 功能介绍

### 生活轨迹与「轨迹」主界面（核心）

- **全天自动记录**：开启生活轨迹模式后，在后台低功耗采集位置与活动状态，自动切分每日的**停留**与**出行**（步行、跑步、骑行、乘车），并支持跨日停留自动衔接。
- **Moves 风格时间轴**：扁平化每日时间线，配合莫兰迪分色与按时长非线性缩放的旅程线，一眼分辨行程节奏；底层原始事实与展示层语义组合分离，自动合并短时漂移碎片与微缝出行，并支持就地修正出行方式或忽略噪点段。
- **地图链接识别补全**：支持粘贴或接收主流地图 App 的分享链接，自动解析并补全停留或打卡的地点名称。
- **地点库（自动记忆 + 主动收藏）**：包含两套相互隔离的能力——自动记忆库会在后台记住你命名过的停留地点，下次到访同址时自动补全名称（支持超距同名提醒与保守阻尼坐标收敛）；主动收藏库则承接 1–3 级星标场所，用于沉淀常去和喜爱的地点。
- **配套功能**：提供行程清单、二维码管理，也可随时切换回纯手动打卡模式。

### AI Passport 硬件端（甜点功能）

- 通过已配对的 BLE 链路一键触发手机快速打卡，并在实体小屏上离线查看最近轨迹、清单与二维码。所有编辑以手机端为主，按需手动同步到硬件。

## 技术路线

- **Android（主端）**：Kotlin + Jetpack Compose + Material 3（统一 `PassportTokens` 设计体系）+ 本地 SQLite。
- **采集与推导架构**：前台服务 + `WorkManager` + Google Play Services（Fused Location / Activity Recognition）+ 系统 Doze/低功耗自适应调度；底层不可变事实表（`location_sample` / `activity_observation` / `journey_segment`）与纯展示层组合严格解耦，支持历史回放验证。
- **辅助能力**：分享链接解析（jsoup）、设备端 Google ML Kit 中文 OCR、二维码生成与清单导入。
- **硬件端（可选伴侣）**：面向 ESP32-C3 版 AI Passport，基于 ESP-IDF 5.5.3 与 LVGL 构建，通过本地 BLE 协议通信。

## 目前的局限

- **仅支持 Android**：暂无 iOS 版本；自动记录依赖 Google Play Services（定位与活动识别）。
- **系统后台限制**：部分定制 Android 系统（如 ColorOS、MIUI 等）的激进省电策略仍可能影响长时间静默采样，建议为应用开启“允许后台高耗电/自启动”；地铁、室内深处或飞行途中会出现信号空白。
- **室内漂移与地点识别**：弱 GPS 环境下仍可能出现短时定位漂移；项目未接入商业在线 POI 搜索，地名依赖系统 `Geocoder`、地图分享链接解析或用户首次命名后的本地自动记忆。
- **地图视图与健康关联暂未完善**：地图视图目前已搁置，尚未围绕“生活轨迹”进行路线展示优化；Android Health Connect 本地活动数据关联尚未实现。
- **纯本地无云同步**：不提供云端账号与多端自动同步，换机或留档需使用手动 ZIP 导出/导入。

## 隐私

Been 没有项目方运营的服务器、账号体系，也未集成广告、统计分析或崩溃上报 SDK：

- **本地存储**：所有轨迹、原始采样、地点库、清单、二维码与设置均保存在应用私有目录，且已关闭 Android 系统云备份。手动导出的 ZIP 备份写入你选择的目录，Been 不会额外加密（若存至网盘则受对应服务商规则约束）。
- **定位与活动识别**：仅在你主动授权并开启“生活轨迹”模式时，应用才会低功耗采集位置与活动数据（可随时暂停或切回纯手动打卡）。地理编码调用系统 `Geocoder`，坐标可能发送至设备配置的地理编码服务商；位置与活动识别依赖系统及 Google Play Services。
- **地图与外部服务**：若打开应用内地图页，会向 [OpenFreeMap](https://openfreemap.org/) 请求样式与瓦片，按其[隐私政策](https://openfreemap.org/privacy/)暴露请求区域与常规网络信息。图片文字识别使用打包在本地的 Google ML Kit 模型，图片与结果不上传，但 SDK 可能按其[条款](https://developers.google.com/ml-kit/terms)上报运行指标。
- **硬件同步与外部跳转**：与 AI Passport 通过本地已配对 BLE 直连，不经过云端；仅在你主动打开外部地图、分享或导出时，相应数据才会交给目标应用。

## 参考项目与开源协议

### 灵感参考

- **Moves**（ProtoGeo，2013–2018）：Been 升级为自动生活轨迹应用的直接灵感来源，彩色非线性旅程线与“停留 + 移动”扁平时间线均受其启发（纯产品与交互灵感致敬，无代码复用）。

### 上游与直接依赖

- [FoloToy AI Passport](https://github.com/FoloToy/ai-passport)：上游硬件平台与板级支持基础（MIT License）。Been 为独立衍生项目，并非 FoloToy 官方发行版。
- [AndroidX、Jetpack Compose、Material 3 与 WorkManager](https://developer.android.com/jetpack/androidx)（Apache License 2.0）。
- [Google Play Services Location](https://developers.google.com/android/guides/overview) 与 [Google ML Kit Text Recognition](https://developers.google.com/ml-kit/vision/text-recognition/v2/android)（受各自 Google 条款约束）。
- [MapLibre Native](https://github.com/maplibre/maplibre-native)（BSD 2-Clause License）；[OpenFreeMap](https://openfreemap.org/) 地图样式与瓦片（受其[服务条款](https://openfreemap.org/tos/)约束）；底层 [OpenStreetMap](https://www.openstreetmap.org/copyright) 数据（ODbL 1.0，保留署名）。
- [ESP-IDF](https://github.com/espressif/esp-idf)（主要为 Apache License 2.0）与 [LVGL](https://github.com/lvgl/lvgl)（MIT License）。
- [Apache POI](https://poi.apache.org/)、[ZXing](https://github.com/zxing/zxing)、[Reorderable](https://github.com/Calvin-LL/Reorderable)（Apache License 2.0）；[jsoup](https://jsoup.org/)（MIT License）。

### 开源协议

本仓库保留上游 [MIT License](LICENSE) 及版权声明，适用于 Been 自有及改编的项目代码；上述第三方软件、在线服务、地图数据与模型仍分别受各自许可证与服务条款约束。
