# StudyTracker

跨端本地网课视频学习进度追踪器（**Windows 桌面端 + Android 手机/平板端**），两端通过外接移动硬盘（exFAT）上的 `video_progress.db`（SQLite）实现无缝双向进度互通，基于 **VLC / LibVLC** 内核，原生支持 `.mp4` / `.flv` / `.mkv` / `.avi` / `.mov` / `.wmv` / `.webm` 等全格式播放与外挂字幕。

## 开源许可

本项目采用 **GNU AGPL-3.0** 协议开源，详见 [LICENSE](LICENSE)。

> 本仓库仅包含播放器与进度追踪源代码，不包含任何课程视频、音频或用户学习记录数据库。

## 目录结构

```text
study-tracker/
├── desktop/                # Windows 桌面端（PyQt6 + python-vlc）
│   ├── app.py              # 中心主程序（支持 --folder 指定课程根目录）
│   ├── launcher.cs         # 轻量 C# 启动壳（支持热加载中心主程序）
│   └── requirements.txt    # Python 依赖
├── android/                # Android 手机/平板端（Kotlin + LibVLC）
│   ├── app/                # Gradle 模块与源码
│   └── build_apk.bat       # 一键构建 Debug APK 脚本
└── LICENSE                 # GNU AGPL-3.0
```

## 核心特性

### 1. 跨端互通的 SQLite 协议
- 数据库文件名：`video_progress.db`（位于各课程根目录）。
- 表结构：
  ```sql
  CREATE TABLE IF NOT EXISTS video_progress (
      video_path TEXT PRIMARY KEY,
      progress INTEGER DEFAULT 0,
      duration INTEGER DEFAULT 0,
      last_updated TIMESTAMP DEFAULT CURRENT_TIMESTAMP
  );
  ```
- Android 端强制使用 `PRAGMA journal_mode=DELETE` 与 `PRAGMA synchronous=FULL`，避免生成 `-wal/-shm`，更适合 exFAT 移动硬盘安全插拔。
- 读取时兼容 `/`、`\` 分隔符及裸文件名，更新时原地保留原 `video_path` key。

### 2. 外挂字幕支持（PC + Android）
- 支持格式：`.srt`、`.ass`、`.ssa`、`.vtt`、`.sub`、`.idx`。
- 自动检测并挂载同目录下同名（含 `video.zh.srt`、`video.chs.ass` 等 `.` 语言后缀）的外挂字幕。
- 支持手动选择外部字幕文件、切换/关闭字幕轨、字幕延迟微调（`-0.5s` / `+0.5s` / 重置）。
- 电脑端快捷键 `C` 一键循环切换字幕轨/关闭字幕。
- Android 端通过 SAF 选取字幕后自动复制到应用缓存目录再交给 LibVLC，避免 `content://` 权限问题。

### 3. Windows 桌面端（`desktop/`）
- **中心主程序 + 轻量启动器**架构：只需维护一份 `desktop/app.py`，各课程文件夹放一个轻量启动器即可共享并热加载更新。
- PyQt6 + `python-vlc` 播放内核，全屏自动隐藏控制栏。
- 后台纯 Python 线程调用 `ffprobe` 批量检测视频时长，支持搜索、筛选、自然排序、多选批量标记完成或重置进度。
- 快捷键：`Space` 播放/暂停、`A/S/D` 减/还/加速、`←/→` 快退快进、`F` 全屏、`C` 切换字幕、`Esc` 退出全屏。

### 4. Android 手机/平板端（`android/`）
- 自动探测可移动外接存储（OTG 移动硬盘），排除内置存储；支持手动选择挂载目录。
- 自动扫描多课程 `video_progress.db`，并自动发现尚无数据库的视频目录（首次播放时原地建库）。
- `LibVLC` 全格式播放（含 `.flv`）、自动续播、每 10 秒自动保存 + 暂停/退出立即保存、倍速 `0.5x ~ 4.0x`、锁屏防误触、横竖屏全屏。

## 快速开始

### Windows 桌面端
1. 安装 VLC 媒体播放器（与 Python 位数一致，通常为 64 位）及 `ffprobe`（可选，用于批量检测时长）。
2. 安装 Python 依赖：
   ```bash
   pip install -r desktop/requirements.txt
   ```
3. 运行：
   ```bash
   python desktop/app.py --folder "D:\YourCourseFolder"
   ```
4. 可选：将 `desktop/app.py` 放在盘符根目录 `_video_tracker_core\app.py`，并用 `csc` 编译 `desktop/launcher.cs` 放到各个课程目录中实现双击无黑框启动（可通过环境变量 `STUDY_TRACKER_CORE`、`STUDY_TRACKER_PYTHONW` 自定义路径）。

### Android 端
1. 配置 JDK 17、Android SDK 与 Gradle（或直接用 Android Studio 打开 `android/` 目录）。
2. 构建 Debug APK：
   ```bash
   cd android
   build_apk.bat
   ```
3. 安装生成的 `app/build/outputs/apk/debug/app-debug.apk`，首次打开按提示授予“所有文件访问权限”即可读取外接硬盘课程与进度。
   > 注：如果你希望按自己的移动硬盘卷标或课程目录名自动锁定默认盘，可修改 `android/app/src/main/java/com/studytracker/app/data/DriveDetector.kt` 中的 `TARGET_LABEL` 与 `SIGNATURE_DIRS`。
