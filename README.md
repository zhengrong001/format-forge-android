# Format Forge · 安卓万能格式转换器

手机上直接用的 APK：**WebM → MP4** 只是其中一种，实际支持视频 / 音频 / 图片共 32 种输出格式互相转换。转码引擎是打包进 APK 的 **FFmpeg 6.0 LTS（ffmpeg-kit full-gpl）**，全程离线，文件不上传任何服务器，也不需要任何权限。

## 安装与使用

1. 安装 `app-debug.apk`（Android 7.0 / API 24 及以上，arm64-v8a 或 armeabi-v7a）
2. 打开 App → 点顶部虚线框「选择文件」，可多选；也可以从相册、文件管理器、播放器里把视频「分享」到 Format Forge
3. 拖入 WebM 会**自动推荐 MP4（H.264 + AAC）**
4. 选目标格式（视频 / 音频 / 图片分组，支持搜索）、输出质量 → 点「开始转换」
5. 实时进度条 → 完成后点结果卡片里的「**保存到手机**」，选个位置（如下载目录）即可导出，其他 App 就能访问了

> 转换结果先保存在 App 私有目录，用「保存到手机」通过系统文件选择器导出到任意位置。这是 Android 分区存储下的标准做法，因此 App 不需要存储权限。

## 支持的格式

| 类别 | 输出格式 |
|---|---|
| 视频 | MP4、M4V、MOV、WebM、MKV、AVI、FLV、WMV、MPG、TS、OGV、GIF 动图 |
| 音频 | MP3、WAV、FLAC、AAC、M4A、OGG、Opus、WMA、AC3、AIFF、AMR |
| 图片 | PNG、JPG、JPEG、WebP、BMP、TIFF、TGA、GIF、PPM |

输入侧由 FFmpeg 解码，覆盖更广（MKV/AVI/MOV/FLV/TS/RMVB、FLAC/APE/Opus、WebP/TIFF/HEIC 等）。

**跨类型转换**：视频提取音轨（MP4→MP3）、视频抽封面帧（MP4→PNG）、图片互转（WebP→PNG）、图片生成 5 秒静止视频。音频→视频/图片、图片→音频等无意义组合会直接给出中文提示。

**编码器自动映射**：

| 目标 | 视频 | 音频 |
|---|---|---|
| MP4 / MOV / M4V / MKV / FLV / TS | H.264 (libx264) | AAC |
| WebM | VP9 (libvpx-vp9) | Opus |
| AVI | MPEG-4 | MP3 |
| WMV | WMV2 | WMAv2 |
| MPG | MPEG-2 Video | MP2 |
| OGV | Theora | Vorbis |
| GIF | 调色板优化动图 | — |

MP4 输出带 `+faststart` 和 `yuv420p`，兼容性最好。4 档质量：极速（`-c copy` 不重编码）/ 高质量 CRF 18 / 均衡 CRF 23 / 小体积 CRF 28。若「极速」的目标容器不兼容源编码（例如 MP4→WebM），App 会自动降级为「均衡」重编码，不会出现必失败的任务。

## 技术架构

```
┌─────────────────────────────────────┐
│  WebView（assets/web/index.html）     │  萌系马卡龙界面、格式表、命令构造
│  ↕ JavascriptInterface "Android"     │
├─────────────────────────────────────┤
│  MainActivity.java（纯 Android SDK）  │  SAF 文件选择、文件头识别 + 元数据探测
│                                       │  串行任务队列、日志诊断、导出到手机
│  ↕ FFmpegKit.executeWithArgumentsAsync│
├─────────────────────────────────────┤
│  ffmpeg-kit-full-gpl 6.0.LTS (AAR)   │  内置 FFmpeg + ffprobe + 全部编码器
└─────────────────────────────────────┘
```

- 前端通过 `@INPUT@` / `@OUTPUT@` 占位符传命令数组，原生层替换为真实路径后交给 ffmpeg-kit，**不经 shell 解析**，中文/空格文件名与含 `;` `[` 的滤镜表达式都安全
- 进度来自 ffmpeg-kit 的 `StatisticsCallback`（原生层做 180ms 节流），成功与否用 `ReturnCode.isSuccess()` + 输出文件校验双重判断
- `FFmpegKit.cancel()` 支持随时停止；同名输出自动追加 `_1`、`_2`
- 文件通过 `ACTION_OPEN_DOCUMENT` 读取并复制到 App 私有目录，通过 `ACTION_CREATE_DOCUMENT` 导出，**零危险权限**
- 支持 `ACTION_SEND` / `SEND_MULTIPLE` / `ACTION_VIEW`，可从任意 App 分享媒体文件直接导入

## 云端构建 APK（无需本机 JDK / Android SDK）

仓库已包含 `.github/workflows/build-android.yml`。推送到 `main` 自动触发，也可在 GitHub 仓库 **Actions → Build Android APK → Run workflow** 手动触发。

云端依次配置 JDK 17、Android SDK 34，`./gradlew assembleDebug`，把 APK 上传为 Artifact `format-forge-apk`（保留 30 天）。

> 本机没有 JDK / Android SDK 也能出 APK —— 真正编译的是 GitHub 的云服务器。

## 本地构建（有 Android 环境时）

```bash
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

要求 JDK 17、Android SDK Platform 34、Build Tools 34.0.0、Gradle 8.2.1（wrapper 自动下载）。

## 目录结构

```
format-forge-android/
├─ .github/workflows/build-android.yml   云端构建
├─ app/
│  ├─ build.gradle                       AGP 8.2.1 + ffmpeg-kit 依赖
│  └─ src/main/
│     ├─ AndroidManifest.xml
│     ├─ java/com/workbuddy/formatforge/MainActivity.java
│     ├─ assets/web/index.html           单页界面（内联 CSS/JS）
│     └─ res/                           图标与主题
├─ build.gradle / settings.gradle / gradle.properties
└─ gradlew / gradle/wrapper/
```

## 排障与 v1.1 修复

真机反馈转换报 `Cannot determine format of input stream 0:0 after EOF` / `Error marking filters as finished` 后，做了以下加固：

- **所有输出显式 `-map` 指定流**（音频 `-map 0:a:0`、视频 `-map 0:v:0 -map 0:a:0?`），并加 `-vn/-an/-sn/-dn`。旧版遇到带内嵌封面（attached_pic）的 MP3 时，FFmpeg 会把封面图当成主视频流送进滤镜图，从而触发该报错
- **类型判定改用文件头 magic + 扩展名**，`MediaMetadataRetriever` 只补充时长/分辨率，不再改写 `kind`（旧版会把带封面的音频误判为 video，走错命令分支）
- 导入文件重命名为纯 ASCII 内部名（`in_<id>.<ext>`），显示名仍保留原文件名；校验 0 字节并在导入阶段拒绝加密音乐格式（ncm / qmc / kgm）
- 加大 `-probesize` / `-analyzeduration`，移除视频抽帧的 `-ss 1`（短视频会抽不到帧），去掉 `libmp3lame` 的 `-q:a` 与 `-b:a` 冲突，AMR 补 `-ar 8000 -ac 1`
- 日志级别提升到 `warning`；失败时把 FFmpeg 原始 `Log{...}` 解析成纯文本、附中文诊断建议，并在「运行日志」里显示完整命令行与输入文件信息（失败会自动展开日志面板）

**转换失败时请展开「运行日志」**：里面有完整 FFmpeg 命令、输入文件大小和引擎原始输出，把日志截图即可定位。常见原因与提示 App 内已直接给出。

## v1.2 界面萌化与体验修复

- **视觉**：整体换成柔和马卡龙配色（奶油白 / 樱花粉 / 薄荷绿 / 香芋紫 / 黄油黄），加入云朵、星星、爱心等**内置 SVG 贴纸**（无外部图片、完全离线），空队列和任务卡片都有小云朵吉祥物；选中态、按钮、进度条都改成圆润可爱的样式
- **分类切换**：切到「音频」或「图片」标签时会自动切到该分类的有效格式（MP3 / PNG），避免仍按 MP4 转换
- **运行中保护**：转换期间禁止清空队列、移除文件和清空结果，防止后续任务读不到输入或结果被误删
- **进度**：无时长信息的文件（如图片生成视频）不再卡在 0%，改用流动进度条并显示已编码秒数；速度值做了 NaN/Infinity 兜底
- **结果提示**：有任务失败时不再误报「全部完成」，会明确提示失败数量；每个任务的目标格式在启动时锁定，运行中改界面格式不会打乱标签
- **原生层**：`MediaMetadataRetriever` 不再给视频误标音轨；保存对话框取消后清理悬挂状态；超长文件名截断修正；状态栏/导航栏配色同步

## 注意

- 只打包 `arm64-v8a` 与 `armeabi-v7a` 两种 ABI 以控制体积；极少数 x86 设备 / 模拟器不在支持范围
- `full-gpl` 包含 GPL 编码器（x264 等），仅供个人使用与学习；再分发需遵守相应许可证
- 「极速」模式用 `-c copy` 直接复制流，最快但要求目标容器支持原编码；WebM → MP4 建议用默认「均衡」重编码为 H.264
