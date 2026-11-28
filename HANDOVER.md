# 轻截 SnapFlow (`dev.cplusdroid.screenshot`) 交接文档

日期：2026-11-28  
项目：`dev.cplusdroid.screenshot`  
设备：realme RMX3852 / Android 16 / crDroid（LineageOS 系）/ KernelSU root  
源码：`~/code/scrollcapture`  
Debug APK：`~/code/scrollcapture/app/build/outputs/apk/debug/app-debug.apk`  
Release APK（R8 混淆压缩）：`~/code/scrollcapture/app/build/outputs/apk/release/app-release.apk`  
JDK：`~/.local/share/jdk21`（Temurin 21.0.13）

---

## 0. 功能与架构总览

- **三大截图模式与磁贴长按浮窗**：
  1. **滚动长截图**（快捷设置磁贴 `LongScreenshotTileService` / 桌面快捷方式 / 应用内）：支持手动 / 自动（慢速 / 均衡 / 快速三档），控制中心收起等待 + 首帧过渡自愈，分屏窗口自动识别裁切，磁盘流式分块溢出缓存（上限 `36000×1440` `ARGB_8888`），控制条支持上下拖动停靠顶部或底部并附带触觉反馈与高度进度条；自动模式下通过 `FLAG_WATCH_OUTSIDE_TOUCH` + `AutoTouchGuard` 在触摸屏幕瞬间立即切回手动并中断后续自动滑动。
  2. **局部区域截图**（快捷设置磁贴 `RegionScreenshotTileService` / 桌面快捷方式 / 应用内）：基于冻结全屏帧的自由框选与比例锁定（自由 / `1:1` / `4:3` / `16:9` / 全屏），一键保存、复制到剪贴板或转入编辑器打码。
  3. **全屏截图**：支持自动识别分屏应用窗口并可选裁掉顶部状态栏与底部小白条。
  4. **快捷顶栏单击默认全屏 & 长按选择浮窗**：单击主磁贴默认执行「全屏截图」（滚动进行中点击则停止滚动）；长按任意磁贴弹出 `CaptureChooserActivity`（响应 `QS_TILE_PREFERENCES`），可选长截图 / 全屏截图 / 局部截图、手动/自动快速切换与完整设置入口。
- **可选系统截屏联动**：`ScreenshotObserver` + `AssistOverlayController`（需用户开启并授予相册权限），捕获系统新截屏（忽略自身保存文件）后在底部短暂弹出 `长截图 / 局部 / 编辑` 悬浮气泡。
- **编辑与导出闭环**：
  - `LongCropView` + `ImageEditor`：支持**上 / 下 / 左 / 右四边及四角裁切**（长图两侧胶囊手柄跟随当前可视视口居中）、全模式双指捏合平移缩放（`1x–3x`）、**马赛克打码（画笔涂抹 + 矩形框选双模式、1–10 级马赛克颗粒强度、1–20 级画笔粗细及实时预览）**、统一归拢在 **「标注」** 下的**画笔 / 箭头 / 直线 / 方框 / 椭圆 / 步骤序号 ①②③ / 文字批注 / 局部聚光灯**（9 种预设色 + **2D 色盘与 RGB 滑块取色器** + **1–20 级笔触粗细**）、**撤销 / 重做**、以及 **6 套套壳美化背景**；点击「分页保存」先进入可视化拖拽分割线模式，未编辑时确认即拆分并逐页编辑（支持删页、单页保存、全部保存/分享）。
  - `TextQrRecognizer` + `PhotoStitchActivity` + `HistoryActivity` + `CountdownOverlayController`：内置离线中英 OCR 文字提取与二维码识别、2–12 张相册图片纵/横拼图、可搜索多选的历史记录管理、3s/5s 延时截屏、自动滚到底完成开关、自定义保存子目录及过期缓存自清理。
  - `ImageSaver` + `ScreenshotActionReceiver`：支持 PNG / WebP / JPEG 与质量调节（60–100%）、超长图均衡分页保存（`Preview` 中的「分页保存」）、剪贴板图片复制（`FileProvider`），以及带大图预览的「分享 / 复制 / 删除」通知快捷操作。
- **UI 与本地化**：Material 3 + Monet 动态取色（DayNight Edge-to-Edge），跟随系统语言、Android 13+ 分应用语言，并在首页与设置页提供「跟随系统 / English / 简体中文」应用内切换；首页仅保留快捷入口、最近截图与设置，原 6 张测试卡片迁至独立 `ScrollTestActivity`。

---

## 1. 构建、单元测试与安装

```bash
cd ~/code/scrollcapture
JAVA_HOME=~/.local/share/jdk21 ANDROID_HOME=/home/CPlus/Android/Sdk \
  ./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease

adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant dev.cplusdroid.screenshot android.permission.POST_NOTIFICATIONS
```

覆盖安装后如需重绑无障碍（**必须保留** `AppManager` / `RecorderX`）：

```bash
CUR=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
BASE=$(echo "$CUR" | tr ':' '\n' | grep -v 'dev.cplusdroid.screenshot' | paste -sd ':' -)
OUR='dev.cplusdroid.screenshot/dev.cplusdroid.screenshot.ScrollCaptureService'
adb shell settings put secure enabled_accessibility_services "$BASE"
sleep 1
adb shell settings put secure enabled_accessibility_services "$BASE:$OUR"
adb shell settings put secure accessibility_enabled 1
```

---

## 2. 模块职责

| 文件 | 作用 |
|---|---|
| `AppPrefs.kt` | 集中偏好存储（模式、速度档、裁状态栏、导出格式与画质、系统截屏联动、诊断日志、悬浮条停靠位置） |
| `CaptureAction.kt` | 截图动作枚举与纯 Kotlin 几何计算 `CaptureGeometryMath`（`CaptureGeometryMathTest.kt` 覆盖） |
| `ScrollCaptureApp.kt` / `EdgeToEdge.kt` | 启用 `DynamicColors` 与统一 Edge-to-Edge 系统栏外观适配 |
| `StitchEngine.kt` / `ScrollStitcher.kt` / `NativeStitchBridge.kt` | 滚动帧匹配与特征提取（优先走 Rust JNI 原生加速 `libsnapflow_native.so`，含 Kotlin 纯实现兜底；`StitchEngineTest.kt` + `cargo test` 双重覆盖） |
| `rust/snapflow-native/` | Rust 原生计算库（`AndroidBitmap_lockPixels` 零拷贝特征提取 + 向量化 `row_diff` + O(n) 截断误差选择） |
| `CaptureOverlayController.kt` | 可上下拖动停靠的 Material 3 Monet 悬浮控制胶囊 |
| `ScreenshotObserver.kt` / `AssistOverlayController.kt` | MediaStore 系统截屏监听与快捷辅助浮窗 |
| `ScrollCaptureService.kt` | 无障碍长截图流水线、单帧抓拍、分屏边界查找与手势注入 |
| `RegionSelectionView.kt` / `RegionCaptureActivity.kt` | 局部截图框选、比例锁定与保存/复制/转编辑 |
| `PreviewActivity.kt` / `LongCropView.kt` / `ImageEditor.kt` | 分块长图四边裁切、全工具缩放、富标注（画笔/箭头/直线/方框/椭圆/序号/文字/聚光灯）、重做、套壳美化、自定义分割线与逐页编辑 |
| `TextQrRecognizer.kt` / `CountdownOverlayController.kt` | 离线 ML Kit 中英 OCR + ZXing 二维码识别；延时截屏悬浮倒计时 |
| `PhotoStitchActivity.kt` / `HistoryActivity.kt` | 相册多图纵/横拼接、支持搜索筛选批量分享与删除的截图历史页 |
| `ImageSaver.kt` / `ScreenshotActionReceiver.kt` | 自定义子目录 PNG/WebP/JPEG 写库、自定义切点分页导出、`FileProvider` 剪贴板复制、带操作按钮的通知栏管理 |
| `MainActivity.kt` / `ScrollTestActivity.kt` / `RecentCapturesStore.kt` | 首页控制中心、最近截图快捷缩略条、独立多屏测试页与诊断报告导出 |
| `LongScreenshotTileService.kt` / `RegionScreenshotTileService.kt` / `CaptureActivity.kt` / `CaptureChooserActivity.kt` | 双快捷设置磁贴、长按选择浮窗与状态栏收起中转 |
| `ColorWheelView.kt` / `RgbColorPickerDialog.kt` / `AutoTouchGuard.kt` | 2D HSV 色盘 + RGB 滑块取色弹窗、自动长截图外部触摸接管判断（`AutoTouchGuardTest.kt` 覆盖） |
