# SnapFlow (`轻截`)

[English](README.md) | 简体中文

[![Build](https://github.com/DDG667/SnapFlow/actions/workflows/build.yml/badge.svg)](https://github.com/DDG667/SnapFlow/actions/workflows/build.yml)
[![Latest Release](https://img.shields.io/github/v/release/DDG667/SnapFlow)](https://github.com/DDG667/SnapFlow/releases/latest)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
![Android 11+](https://img.shields.io/badge/Android-11%2B%20(API%2030%2B)-3DDC84.svg)

一款基于 Android 11+（API 30+）打造的 **Material 3 + Monet** 全功能截图套件，支持**无障碍**、**Shizuku** 与 **Root（`su`）** 三种权限后端——无需反复弹出 `MediaProjection` 录屏授权确认框，即可提供流畅的流水线长截图、区域截图、延时截图、多图拼接、四边裁剪、丰富标注、离线 OCR / 二维码识别、渐变圆角美化相框与历史记录管理。

## 界面预览

| 悬浮选择器 | 区域截图 | 裁剪与标注 | 美化相框 |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/capture-chooser.png" width="200" alt="悬浮选择器" /> | <img src="docs/screenshots/region-capture.png" width="200" alt="区域截图" /> | <img src="docs/screenshots/editor-annotate.png" width="200" alt="裁剪与标注编辑器" /> | <img src="docs/screenshots/editor-beautify.png" width="200" alt="Monet 美化相框" /> |

## 下载安装

前往 [**GitHub Releases**](https://github.com/DDG667/SnapFlow/releases/latest) 下载最新签名版 APK：

- **Full 版**（内置 ML Kit 中英文离线 OCR + ZXing 二维码识别）：
  - `app-full-arm64-v8a-release.apk` — 绝大多数现代 Android 手机推荐（体积最小）
  - `app-full-armeabi-v7a-release.apk` — 适用于旧款 32 位 ARM 设备
  - `app-full-universal-release.apk` — 全架构通用安装包
- **FOSS 版**（100% 纯开源，面向 F-Droid，仅包含 ZXing 二维码/条码识别，不含闭源依赖）：
  - `app-foss-release.apk`

## 核心特性

- **灵活的多权限后端（`自动` / `无障碍` / `Shizuku` / `Root`）**：
  - 支持完全不开启无障碍权限，直接通过 **Shizuku**（`PrivilegedCaptureUserService` AIDL + 零拷贝管道 `/system/bin/screencap`）或 **Root**（`su` + `PrivilegedRootMain` 持久化 `app_process`）运行，内置 60 Hz 无惯性 `TouchInjector` 滑动注入、自动授予 `SYSTEM_ALERT_WINDOW` 悬浮窗权限、可点击实时状态胶囊及自动优先级切换。
- **快捷设置磁贴与悬浮选择器**：
  - **主磁贴（`LongScreenshotTileService`）**：支持在设置中自定义**单击默认行为**（**全屏 / 长截 / 局部 / 菜单**，进行中时单击直接结束当前长截图）；长按（`QS_TILE_PREFERENCES`）始终打开悬浮**截图选择器**（`CaptureChooserActivity`），可切换长截图、全屏、区域截图、自动/手动滚动模式及**延时（`0s / 3s / 5s`）**，磁贴副标题会随当前单击动作实时更新。
  - **区域磁贴（`RegionScreenshotTileService`）**：立即进入交互式自由选区或固定比例（`Free`、`1:1`、`4:3`、`16:9`、`Full`）区域裁剪。
- **流畅滚动长截图（`StitchEngine` + `ScrollStitcher` + `AutoTouchGuard`）**：
  - **自动与手动模式**：无惯性连续平滑滚动（`Slow`、`Balanced`、`Fast`）配合流水线滚动中采样；用户触碰屏幕的瞬间立即切换为手动模式（`FLAG_WATCH_OUTSIDE_TOUCH`），并支持**触底自动结束**开关。
  - **高鲁棒性对齐**：128 列 RGB 特征签名配合 85% 截尾误差计算，自动跳过固定顶栏、底栏与悬浮按钮；等待 SystemUI 控制中心收起，并在动画未稳定时自动重基准第 1 帧。
  - **分屏与超长画布支持**：自动裁剪当前分屏/自由窗口边界，干净裁去状态栏与手势导航条，并将条带溢出缓存到磁盘（`ARGB_8888` 最高支持 `36000 × 1440`）。
- **四边编辑器、丰富标注、相框美化与离线 OCR / QR（`PreviewActivity` + `LongCropView`）**：
  - **双指缩放与平移（`1x–3x`）**：所有编辑模式均采用 `<= 1800px` GPU 安全瓦片渲染。
  - **四边与四角裁剪**：支持拖拽上下左右手柄（带跟随视口且避让系统侧滑返回手势区的侧边胶囊）。
  - **马赛克打码**：自由**画笔**模式（`1–20` 粗细）+ **框选**模式，支持 `1–10` 强度调节与实时像素化预览。
  - **统一标注页**：**画笔、箭头、直线、矩形、椭圆、序号角标（`①②③`）、文字便签、聚光灯高亮**，内置 9 种预设色板、**2D HSV/RGB 调色盘**、线宽调节与**撤销 / 重做**。
  - **美化相框**：6 款圆角阴影相框（`Monet`、`Ocean`、`Sunset`、`Forest`、`Slate`、`Light`）。
  - **可视化自定义分割线与分页编辑**：点击 `Split` 可交互式添加、删除或拖动裁切线；长图自动切分为多页编辑器（`Prev / Next`、`Delete page`、`Save 1`、`Save all (N)`）。
  - **离线文字与二维码提取（`TextQrRecognizer`）**：内置 ML Kit 中英文离线 OCR 与 ZXing 二维码/条形码识别。
- **多图拼接、历史浏览与导出（`PhotoStitchActivity`、`HistoryActivity`、`ImageSaver`）**：
  - **多图拼接**：选取 2–12 张相册图片进行纵向或横向拼接，可自定义间距与圆角半径。
  - **截图历史**：支持搜索与筛选的网格浏览器，支持多选分享与批量删除。
  - **灵活保存**：支持 PNG / WebP / JPEG 导出（可调画质 `60–100%`）至自定义 `Pictures/<folder>` 目录、复制（`FileProvider`）、分享或通过 `BigPictureStyle` 通知快捷操作（分享 / 复制 / 删除）。
- **延时倒计时与系统截图辅助**：
  - `3s` / `5s` 悬浮倒计时胶囊（`CountdownOverlayController`），方便截取菜单与瞬态界面；可选开启 `ScreenshotObserver` + `AssistOverlayController`，在系统截图后弹出快捷操作浮窗。
- **Material 3 Monet 与多语言**：支持壁纸动态取色、DayNight 边到边界面、简体中文与英文（`values` + `values-zh`）、Android 13+ `localeConfig` 及应用内切换语言。

## 构建与测试

需要 JDK 17–21 与 Android SDK（`compileSdk 36`、`minSdk 30`）：

```bash
./gradlew :app:testFullDebugUnitTest :app:testFossDebugUnitTest :app:assembleFullDebug :app:assembleFullRelease :app:assembleFossRelease
# 可选按 ABI 分包构建 full 版 Release APK（arm64-v8a + armeabi-v7a + universal）：
./gradlew :app:assembleFullRelease -PsplitApks=true
adb install -r app/build/outputs/apk/full/debug/app-full-debug.apk
```

如需构建正式签名包，请在项目根目录提供 `keystore.properties`（包含 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`），或配置环境变量 `KEYSTORE_FILE` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD`；未提供正式签名配置时，Release 构建会按 F-Droid 规范输出未签名 APK。

## 项目架构

| 文件 | 职责 |
|---|---|
| `AppPrefs.kt` / `ScrollCaptureApp.kt` | 集中式偏好管理（滚动模式、速度、系统栏裁剪、触底结束、导出格式、保存子目录、延时等）与过期缓存清理 |
| `CaptureAction.kt` | `CaptureAction` 枚举与纯 Kotlin 几何计算 `CaptureGeometryMath`（`CaptureGeometryMathTest.kt`） |
| `CaptureEngine.kt` / `CaptureBackend.kt` | 与权限后端解耦的截屏与长截图状态机、控制中心等待、流水线自动滚动与触摸接管 |
| `ScrollCaptureService.kt` / `AutoTouchGuard.kt` | 无障碍后端实现、`ScreenshotObserver` 截图助手、分段无惯性 `dispatchGesture()` 与触摸防护（`AutoTouchGuardTest.kt`） |
| `ShizukuCaptureBackend.kt` / `RootCaptureBackend.kt` / `TouchInjector.kt` | Shizuku（`PrivilegedCaptureUserService`）与 Root（`PrivilegedRootMain`）特权后端、60 Hz 触控注入与 `WindowStateParser.kt` 窗口解析 |
| `ScreencapDecoder.kt` | `/system/bin/screencap` 流式零拷贝 RGBA_8888 / PNG 解码器（`ScreencapDecoderTest.kt`） |
| `CaptureOverlayController.kt` / `CountdownOverlayController.kt` / `AssistOverlayController.kt` | 可拖拽 Monet 控制胶囊、延时倒计时浮标与系统截图辅助浮窗 |
| `StitchEngine.kt` / `ScrollStitcher.kt` / `NativeStitchBridge.kt` | 帧对齐（`StitchEngineTest.kt`）、零拷贝 JNI 调度至 Rust（`rust/snapflow-native/`）、首帧自动重基准、条带磁盘溢出与可导出诊断日志（`StitchDiagnostics.kt`） |
| `rust/snapflow-native/` | 原生 Rust `libsnapflow_native.so`（`engine.rs`、`pixels.rs`、`lib.rs`：`AndroidBitmap_lockPixels` 零拷贝 RGBA 分片写入、RGB 特征与亮度提取、NEON 友好 `row_diff` 及 O(n) 截尾 L1 匹配，并支持自动回退至 Kotlin 实现） |
| `RegionSelectionView.kt` / `RegionCaptureActivity.kt` | 交互式自由/固定比例区域截图流程 |
| `PreviewActivity.kt` / `LongCropView.kt` / `ImageEditor.kt` | 瓦片浏览、四边裁剪、马赛克/标注工具、撤销重做、双指缩放平移、相框美化、可视化分割线与分页编辑 |
| `TextQrRecognizer.kt` / `OcrEngine.kt` | 离线 ZXing 二维码/条码识别与分风味 OCR 隔离（`full` 含 ML Kit 中英文 OCR，`foss` 为纯开源存根） |
| `PhotoStitchActivity.kt` / `HistoryActivity.kt` / `RecentCapturesStore.kt` | 多图拼接器与可搜索批量历史浏览器 |
| `ImageSaver.kt` / `ScreenshotActionReceiver.kt` | 自定义目录 PNG/WebP/JPEG 导出、分页保存、剪贴板复制与 `BigPictureStyle` 通知快捷操作 |
| `MainActivity.kt` / `ScrollTestActivity.kt` | Material 3 主控制台、快捷入口、最近截图栏、设置与专用长截图测试列表 |
| `LongScreenshotTileService.kt` / `RegionScreenshotTileService.kt` / `CaptureActivity.kt` / `CaptureChooserActivity.kt` | 带副标题的快捷设置磁贴、长按悬浮选择器（`QS_TILE_PREFERENCES`）与下拉栏收起衔接 |
| `ColorWheelView.kt` / `RgbColorPickerDialog.kt` | 交互式 2D HSV 色轮与同步 R/G/B 滑块调色弹窗 |

## 开源协议

本项目基于 GNU General Public License v3.0（GPL-3.0）开源——详见 [LICENSE](LICENSE)。衍生部分的原 MIT 声明保留在 [NOTICE](NOTICE)。
