#!/usr/bin/env python3
# video_tracker_pyqt6.py - PyQt6 完整版（VLC 风格全屏交互，全局鼠标监听）

import os
import re
import sys
import argparse
import faulthandler
import traceback
import sqlite3
import subprocess
import threading
import queue
import time
from pathlib import Path
from datetime import datetime
from concurrent.futures import ThreadPoolExecutor, as_completed

from PyQt6.QtWidgets import *
from PyQt6.QtCore import *
from PyQt6.QtGui import *

import vlc

PROGRESS_SAVE_INTERVAL = 10
SUBTITLE_EXTENSIONS = {'.srt', '.ass', '.ssa', '.vtt', '.sub', '.idx'}


def find_matching_subtitles(video_path):
    """查找同目录下与视频同名（含 video.zh.srt 等语言后缀）的外挂字幕文件"""
    try:
        vf = Path(video_path)
        parent = vf.parent
        if not parent.exists():
            return []
        stem_lower = vf.stem.lower()
        exact = []
        prefixed = []
        for item in parent.iterdir():
            if not item.is_file() or item.suffix.lower() not in SUBTITLE_EXTENSIONS:
                continue
            sub_stem_lower = item.stem.lower()
            if sub_stem_lower == stem_lower:
                exact.append(item)
            elif sub_stem_lower.startswith(stem_lower + '.'):
                prefixed.append(item)
        exact.sort(key=lambda p: natural_sort_key(p.name))
        prefixed.sort(key=lambda p: natural_sort_key(p.name))
        return exact + prefixed
    except Exception:
        return []


def natural_sort_key(text):
    """自然排序键：让 1, 2, ..., 9, 10 按数字大小排序"""
    return [int(part) if part.isdigit() else part.lower() for part in re.split(r'(\d+)', str(text))]


def probe_duration_fast(video_path):
    """线程安全地使用 ffprobe 检测视频时长（秒），不触碰 VLC 或 Qt UI"""
    try:
        startupinfo = None
        if sys.platform == 'win32':
            startupinfo = subprocess.STARTUPINFO()
            startupinfo.dwFlags |= subprocess.STARTF_USESHOWWINDOW
        res = subprocess.run(
            ['ffprobe', '-v', 'error', '-show_entries', 'format=duration',
             '-of', 'default=noprint_wrappers=1:nokey=1', str(video_path)],
            capture_output=True, text=True, timeout=15, startupinfo=startupinfo
        )
        if res.returncode == 0 and res.stdout.strip():
            duration = float(res.stdout.strip())
            if duration > 0:
                return int(duration)
    except Exception:
        pass
    return 0


def run_duration_scan(videos, out_queue, cancel_event, max_workers=4):
    """纯 Python 后台线程执行 ffprobe，避免 QThread 析构触发 Qt6Core.dll abort"""
    total = len(videos)
    updates = []
    failed = []
    total_seconds = 0
    done = 0

    with ThreadPoolExecutor(max_workers=max_workers) as executor:
        future_map = {executor.submit(probe_duration_fast, v['path']): v for v in videos}
        for future in as_completed(future_map):
            if cancel_event.is_set():
                for f in future_map:
                    f.cancel()
                break
            info = future_map[future]
            dur = 0
            try:
                dur = future.result()
            except Exception:
                dur = 0
            done += 1
            if dur > 0:
                updates.append((info['path'], dur))
                total_seconds += dur
            else:
                failed.append(info['name'])
            out_queue.put(('progress', done, total, info['name']))

    out_queue.put(('done', updates, failed, total_seconds, cancel_event.is_set(), total))


class VideoTrackerApp(QMainWindow):
    def __init__(self, target_folder=None):
        super().__init__()

        # ---------- 路径 ----------
        if target_folder:
            base_dir = Path(target_folder)
        elif getattr(sys, 'frozen', False):
            base_dir = Path(sys.executable).parent
        else:
            base_dir = Path(__file__).parent
        self.video_folder = base_dir.resolve()
        self.db_path = self.video_folder / 'video_progress.db'
        self.setWindowTitle(f"视频学习进度追踪器 - [{self.video_folder.name}]")
        self.setGeometry(100, 100, 1400, 850)
        print(f"视频根目录: {self.video_folder}")

        # ---------- 数据库 ----------
        self.init_database()

        # ---------- VLC ----------
        self.vlc_instance = vlc.Instance('--quiet', '--no-video-title-show')
        self.player = self.vlc_instance.media_player_new()
        self.current_video_path = None
        self.current_video_duration = 0
        self.is_playing = False
        self.playback_speed = 1.0
        self.is_fullscreen = False
        self.current_progress = 0
        self.current_subtitle_files = []
        self._sub_auto_loaded = False

        # ---------- 数据 ----------
        self.video_items = {}
        self.expanded_subjects = set()
        self.normal_geometry = None
        self.scan_thread = None
        self.scan_queue = None
        self.scan_cancel_event = None
        self.scan_timer = QTimer(self)
        self.scan_timer.timeout.connect(self._poll_scan_queue)
        self.scan_dialog = None

        # ---------- UI ----------
        self.setup_ui()
        self.setup_menu()
        self.setup_shortcuts()
        self.load_videos()

        # 定时保存
        self.save_timer = QTimer()
        self.save_timer.timeout.connect(self.auto_save_progress)
        self.save_timer.start(PROGRESS_SAVE_INTERVAL * 1000)

        # 全屏控制栏自动隐藏
        self.control_bar_visible = True
        self.control_hide_timer = QTimer()
        self.control_hide_timer.setSingleShot(True)
        self.control_hide_timer.timeout.connect(self.hide_control_bar)

        # 使用 QTimer 更新进度
        self.progress_timer = QTimer()
        self.progress_timer.timeout.connect(self.update_progress)
        self.progress_timer.start(500)

        # ✅ 关键修复：安装全局事件过滤器（监听所有鼠标事件）
        QApplication.instance().installEventFilter(self)

        self.show()

    # ===================== 数据库 =====================
    def init_database(self):
        conn = sqlite3.connect(self.db_path)
        c = conn.cursor()
        c.execute('''
            CREATE TABLE IF NOT EXISTS video_progress (
                video_path TEXT PRIMARY KEY,
                progress INTEGER DEFAULT 0,
                duration INTEGER DEFAULT 0,
                last_updated TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
        ''')
        conn.commit()
        conn.close()

    def get_relative_path(self, absolute_path):
        try:
            return str(Path(absolute_path).relative_to(self.video_folder))
        except ValueError:
            return absolute_path

    def save_progress(self, video_path, progress):
        rel_path = self.get_relative_path(video_path)
        conn = sqlite3.connect(self.db_path)
        c = conn.cursor()
        c.execute('''
            UPDATE video_progress SET progress = ?, last_updated = ?
            WHERE video_path = ?
        ''', (int(progress), datetime.now(), rel_path))
        if c.rowcount == 0:
            c.execute('''
                INSERT INTO video_progress (video_path, progress) VALUES (?, ?)
            ''', (rel_path, int(progress)))
        conn.commit()
        conn.close()

    def save_duration(self, video_path, duration):
        rel_path = self.get_relative_path(video_path)
        conn = sqlite3.connect(self.db_path)
        c = conn.cursor()
        c.execute('''
            UPDATE video_progress SET duration = ? WHERE video_path = ?
        ''', (duration, rel_path))
        if c.rowcount == 0:
            c.execute('''
                INSERT INTO video_progress (video_path, duration) VALUES (?, ?)
            ''', (rel_path, duration))
        conn.commit()
        conn.close()

    # ===================== UI 构建 =====================
    def setup_ui(self):
        central = QWidget()
        self.setCentralWidget(central)
        self.main_layout = QHBoxLayout(central)
        self.main_layout.setContentsMargins(0, 0, 0, 0)

        # ---- 左侧播放器 ----
        self.left_panel = QWidget()
        left_layout = QVBoxLayout(self.left_panel)
        left_layout.setContentsMargins(10, 10, 5, 10)

        # 视频画面
        self.video_frame = QFrame()
        self.video_frame.setStyleSheet("background-color: black;")
        self.video_frame.setMinimumHeight(400)
        left_layout.addWidget(self.video_frame, stretch=1)

        # ---- 控制栏 ----
        self.control_widget = QWidget()
        control_layout = QVBoxLayout(self.control_widget)
        control_layout.setContentsMargins(0, 0, 0, 0)
        control_layout.setSpacing(5)

        # 进度条
        progress_layout = QHBoxLayout()
        self.current_time_label = QLabel("0:00:00")
        self.current_time_label.setFixedWidth(70)
        progress_layout.addWidget(self.current_time_label)

        self.progress_slider = QSlider(Qt.Orientation.Horizontal)
        self.progress_slider.setRange(0, 1000)
        self.progress_slider.sliderMoved.connect(self.seek)
        progress_layout.addWidget(self.progress_slider, stretch=1)

        self.total_time_label = QLabel("0:00:00")
        self.total_time_label.setFixedWidth(70)
        progress_layout.addWidget(self.total_time_label)
        control_layout.addLayout(progress_layout)

        # 控制按钮
        btn_layout = QHBoxLayout()

        self.play_btn = QPushButton("▶ 播放")
        self.play_btn.clicked.connect(self.toggle_play)
        btn_layout.addWidget(self.play_btn)

        self.stop_btn = QPushButton("⏹ 停止")
        self.stop_btn.clicked.connect(self.stop)
        btn_layout.addWidget(self.stop_btn)

        self.fullscreen_btn = QPushButton("⛶ 全屏")
        self.fullscreen_btn.clicked.connect(self.toggle_fullscreen)
        btn_layout.addWidget(self.fullscreen_btn)

        btn_layout.addSpacing(20)

        speed_group = QGroupBox("倍速")
        speed_layout = QHBoxLayout(speed_group)
        self.speed_label = QLabel("1.0x")
        speed_layout.addWidget(self.speed_label)

        btn_speed_down = QPushButton("减速")
        btn_speed_down.clicked.connect(self.speed_down)
        speed_layout.addWidget(btn_speed_down)

        btn_speed_reset = QPushButton("还原")
        btn_speed_reset.clicked.connect(self.speed_reset)
        speed_layout.addWidget(btn_speed_reset)

        btn_speed_up = QPushButton("加速")
        btn_speed_up.clicked.connect(self.speed_up)
        speed_layout.addWidget(btn_speed_up)

        btn_layout.addWidget(speed_group)
        btn_layout.addStretch()

        self.subtitle_btn = QPushButton("💬 字幕")
        self.subtitle_btn.clicked.connect(self.show_subtitle_menu)
        btn_layout.addWidget(self.subtitle_btn)

        open_btn = QPushButton("📂 打开")
        open_btn.clicked.connect(self.open_file_dialog)
        btn_layout.addWidget(open_btn)

        control_layout.addLayout(btn_layout)

        # 信息栏
        info_layout = QHBoxLayout()
        self.current_video_label = QLabel("未选择视频")
        info_layout.addWidget(self.current_video_label)
        info_layout.addStretch()
        self.save_status_label = QLabel("💾 自动保存")
        self.save_status_label.setStyleSheet("color: green;")
        info_layout.addWidget(self.save_status_label)
        control_layout.addLayout(info_layout)

        left_layout.addWidget(self.control_widget)

        # ---- 右侧列表 ----
        self.right_panel = QWidget()
        right_layout = QVBoxLayout(self.right_panel)
        right_layout.setContentsMargins(5, 10, 10, 10)

        # 统计
        stats_layout = QHBoxLayout()
        self.total_label = QLabel("总视频: 0")
        self.total_label.setStyleSheet("font-weight: bold;")
        stats_layout.addWidget(self.total_label)
        self.completed_label = QLabel("已完成: 0")
        self.completed_label.setStyleSheet("color: green; font-weight: bold;")
        stats_layout.addWidget(self.completed_label)
        self.watching_label = QLabel("观看中: 0")
        self.watching_label.setStyleSheet("color: orange; font-weight: bold;")
        stats_layout.addWidget(self.watching_label)
        self.progress_label = QLabel("总进度: 0%")
        self.progress_label.setStyleSheet("color: blue; font-weight: bold;")
        stats_layout.addWidget(self.progress_label)
        stats_layout.addStretch()
        right_layout.addLayout(stats_layout)

        # 搜索 + 筛选
        filter_layout1 = QHBoxLayout()
        filter_layout1.addWidget(QLabel("🔍 搜索:"))
        self.search_input = QLineEdit()
        self.search_input.textChanged.connect(self.filter_videos)
        filter_layout1.addWidget(self.search_input)

        filter_layout1.addWidget(QLabel("📊 筛选:"))
        self.filter_combo = QComboBox()
        self.filter_combo.addItem("全部", "all")
        self.filter_combo.addItem("观看中", "watching")
        self.filter_combo.addItem("已完成", "completed")
        self.filter_combo.addItem("未开始", "not_started")
        self.filter_combo.currentIndexChanged.connect(self.filter_videos)
        filter_layout1.addWidget(self.filter_combo)
        right_layout.addLayout(filter_layout1)

        # 排序
        filter_layout2 = QHBoxLayout()
        filter_layout2.addWidget(QLabel("📌 排序:"))
        self.sort_combo = QComboBox()
        self.sort_combo.addItems(["名称", "进度", "时长"])
        self.sort_combo.currentIndexChanged.connect(self.apply_sort)
        filter_layout2.addWidget(self.sort_combo)

        self.reverse_check = QCheckBox("倒序")
        self.reverse_check.stateChanged.connect(self.apply_sort)
        filter_layout2.addWidget(self.reverse_check)

        refresh_btn = QPushButton("🔄 刷新")
        refresh_btn.clicked.connect(self.load_videos)
        filter_layout2.addWidget(refresh_btn)
        filter_layout2.addStretch()
        right_layout.addLayout(filter_layout2)

        # 视频树
        self.video_tree = QTreeWidget()
        self.video_tree.setHeaderLabels(["视频名称", "进度", "时长", "状态"])
        self.video_tree.setSelectionMode(QAbstractItemView.SelectionMode.ExtendedSelection)
        self.video_tree.setColumnWidth(0, 300)
        self.video_tree.setColumnWidth(1, 150)
        self.video_tree.setColumnWidth(2, 100)
        self.video_tree.setColumnWidth(3, 80)
        self.video_tree.itemDoubleClicked.connect(self.play_selected_video)
        right_layout.addWidget(self.video_tree, stretch=1)

        # 操作按钮
        action_layout = QHBoxLayout()
        for text, callback in [
            ("▶ 播放选中", self.play_selected_video),
            ("✅ 标记看完", self.mark_as_completed),
            ("↺ 重置进度", self.reset_selected_video),
            ("📏 检测时长", self.fix_duration),
            ("📂 打开文件夹", self.open_video_folder),
        ]:
            btn = QPushButton(text)
            btn.clicked.connect(callback)
            action_layout.addWidget(btn)
        action_layout.addStretch()
        right_layout.addLayout(action_layout)

        self.main_layout.addWidget(self.left_panel, stretch=2)
        self.main_layout.addWidget(self.right_panel, stretch=1)

        QTimer.singleShot(300, self.set_vlc_window)

    def setup_menu(self):
        menubar = self.menuBar()
        file_menu = menubar.addMenu("文件")
        open_action = QAction("打开视频", self)
        open_action.triggered.connect(self.open_file_dialog)
        file_menu.addAction(open_action)

        view_menu = menubar.addMenu("视图")
        fullscreen_action = QAction("全屏", self)
        fullscreen_action.triggered.connect(self.toggle_fullscreen)
        view_menu.addAction(fullscreen_action)

        subtitle_action = QAction("加载外挂字幕...", self)
        subtitle_action.triggered.connect(self.load_subtitle_dialog)
        view_menu.addAction(subtitle_action)

    def setup_shortcuts(self):
        shortcuts = [
            (QKeySequence("Space"), self.toggle_play),
            (QKeySequence("A"), self.speed_down),
            (QKeySequence("S"), self.speed_reset),
            (QKeySequence("D"), self.speed_up),
            (QKeySequence("Left"), self.seek_backward),
            (QKeySequence("Right"), self.seek_forward),
            (QKeySequence("F"), self.toggle_fullscreen),
            (QKeySequence("C"), self.cycle_subtitle),
            (QKeySequence("Escape"), self.exit_fullscreen),
        ]
        for key, callback in shortcuts:
            shortcut = QShortcut(key, self)
            shortcut.activated.connect(callback)

    # ===================== VLC 嵌入 =====================
    def set_vlc_window(self):
        try:
            if sys.platform.startswith('linux'):
                self.player.set_xwindow(int(self.video_frame.winId()))
            else:
                self.player.set_hwnd(int(self.video_frame.winId()))
        except Exception as e:
            print(f"VLC 窗口嵌入失败: {e}")

    # ===================== 全局事件过滤器（核心修复） =====================
    def eventFilter(self, obj, event):
        """全局事件过滤器：捕获所有鼠标移动事件"""
        if event.type() == QEvent.Type.MouseMove:
            if self.is_fullscreen:
                # 只有在全屏模式下才触发控制栏显示
                # 检查鼠标是否在屏幕范围内（全屏时总是有效）
                if not self.control_bar_visible:
                    self.control_widget.show()
                    self.control_bar_visible = True
                # 重置计时器：每次鼠标移动都重新计时
                self.control_hide_timer.stop()
                self.control_hide_timer.start(2500)
        return super().eventFilter(obj, event)

    # ===================== 全屏控制 =====================
    def toggle_fullscreen(self):
        if self.is_fullscreen:
            self.exit_fullscreen()
        else:
            self.enter_fullscreen()

    def enter_fullscreen(self):
        self.normal_geometry = self.geometry()
        self.is_fullscreen = True
        self.right_panel.hide()
        self.menuBar().hide()
        self.showFullScreen()
        # 进入全屏时显示控制栏
        self.control_widget.show()
        self.control_bar_visible = True
        self.control_hide_timer.start(2500)
        QTimer.singleShot(200, self.set_vlc_window)

    def exit_fullscreen(self):
        self.is_fullscreen = False
        self.right_panel.show()
        self.menuBar().show()
        self.showNormal()
        if self.normal_geometry:
            self.setGeometry(self.normal_geometry)
        self.control_widget.show()
        self.control_bar_visible = True
        self.control_hide_timer.stop()
        QTimer.singleShot(200, self.set_vlc_window)

    def hide_control_bar(self):
        if self.is_fullscreen and self.control_bar_visible:
            self.control_widget.hide()
            self.control_bar_visible = False

    # ===================== 播放控制 =====================
    def open_file_dialog(self):
        file_path, _ = QFileDialog.getOpenFileName(
            self, "选择视频文件", str(self.video_folder),
            "视频文件 (*.mp4 *.avi *.mkv *.mov *.flv *.wmv *.webm);;所有文件 (*)"
        )
        if file_path:
            self.play_video(file_path)

    def play_video(self, video_path):
        try:
            self.stop()

            rel_path = self.get_relative_path(video_path)
            conn = sqlite3.connect(self.db_path)
            c = conn.cursor()
            c.execute('SELECT progress, duration FROM video_progress WHERE video_path = ?', (rel_path,))
            result = c.fetchone()
            conn.close()

            progress = result[0] if result and result[0] else 0
            duration = result[1] if result and result[1] > 0 else self.get_real_duration(video_path)

            if duration <= 0:
                duration = 3600
                self.save_duration(video_path, duration)

            self.current_video_path = video_path
            self.current_video_duration = duration
            self.current_progress = progress
            self.current_subtitle_files = [str(p) for p in find_matching_subtitles(video_path)]
            self._sub_auto_loaded = False

            media = self.vlc_instance.media_new(str(video_path))
            self.player.set_media(media)
            self.player.set_rate(self.playback_speed)
            self.player.play()

            if progress > 0 and progress < duration - 5:
                QTimer.singleShot(500, lambda: self.player.set_time(int(progress * 1000)))

            if self.current_subtitle_files:
                first_sub = self.current_subtitle_files[0]
                QTimer.singleShot(600, lambda p=first_sub: self._auto_attach_subtitle(p))
            self._update_subtitle_button()

            self.is_playing = True
            self.play_btn.setText("⏸ 暂停")
            self.current_video_label.setText(f"正在播放: {Path(video_path).name}")
            self.total_time_label.setText(self.format_time(duration))
            self.progress_slider.setValue(int(progress / duration * 1000) if duration > 0 else 0)
            self.current_time_label.setText(self.format_time(progress))

            self.set_vlc_window()

        except Exception as e:
            QMessageBox.critical(self, "错误", f"无法播放视频: {e}")

    def get_real_duration(self, video_path):
        # 优先使用线程安全的 ffprobe（速度更快、批量检测更稳定）
        duration = probe_duration_fast(video_path)
        if duration > 0:
            return duration

        # 仅在单文件兜底时回退到 VLC 解析
        try:
            media = self.vlc_instance.media_new(str(video_path))
            media.parse()
            for _ in range(30):
                if media.is_parsed():
                    break
                time.sleep(0.1)
            duration = media.get_duration() / 1000
            media.release()
            if duration > 0:
                return int(duration)
        except Exception:
            pass
        return 0

    def toggle_play(self):
        if self.is_playing:
            self.pause()
        else:
            self.resume()

    def pause(self):
        if self.player:
            self.player.pause()
            self.is_playing = False
            self.play_btn.setText("▶ 播放")
            self.save_progress(self.current_video_path, self.current_progress)

    def resume(self):
        if self.player:
            self.player.play()
            self.is_playing = True
            self.play_btn.setText("⏸ 暂停")

    def stop(self):
        if self.player:
            self.player.stop()
            self.is_playing = False
            self.play_btn.setText("▶ 播放")
            if self.current_video_path and self.current_progress > 0:
                self.save_progress(self.current_video_path, self.current_progress)

    def seek(self, value):
        if self.player and self.current_video_duration > 0:
            seek_time = int(value / 1000 * self.current_video_duration)
            self.player.set_time(seek_time * 1000)
            self.current_progress = seek_time

    def seek_forward(self):
        if self.player:
            current = self.player.get_time() / 1000
            new_time = min(self.current_video_duration, current + 5)
            self.player.set_time(int(new_time * 1000))
            self.current_progress = new_time

    def seek_backward(self):
        if self.player:
            current = self.player.get_time() / 1000
            new_time = max(0, current - 5)
            self.player.set_time(int(new_time * 1000))
            self.current_progress = new_time

    def speed_up(self):
        self.playback_speed = round(self.playback_speed + 0.1, 1)
        if self.player:
            self.player.set_rate(self.playback_speed)
        self.speed_label.setText(f"{self.playback_speed:.1f}x")

    def speed_down(self):
        self.playback_speed = max(0.1, round(self.playback_speed - 0.1, 1))
        if self.player:
            self.player.set_rate(self.playback_speed)
        self.speed_label.setText(f"{self.playback_speed:.1f}x")

    def speed_reset(self):
        self.playback_speed = 1.0
        if self.player:
            self.player.set_rate(self.playback_speed)
        self.speed_label.setText(f"{self.playback_speed:.1f}x")

    # ===================== 外挂字幕控制 =====================
    def _update_subtitle_button(self):
        if not hasattr(self, 'subtitle_btn'):
            return
        count = len(self.current_subtitle_files)
        if count > 0:
            self.subtitle_btn.setText(f"💬 字幕 ({count})")
        else:
            self.subtitle_btn.setText("💬 字幕")

    def _auto_attach_subtitle(self, sub_path):
        if self._sub_auto_loaded or not self.player or not self.current_video_path:
            return
        self._sub_auto_loaded = True
        try:
            # 若 VLC 已自动挂上字幕轨则不重复挂载
            current_spu = self.player.video_get_spu()
            if current_spu is not None and current_spu > 0:
                return
        except Exception:
            pass
        self._attach_subtitle(sub_path, select=True, notify=False)

    def _attach_subtitle(self, sub_path, select=True, notify=True):
        if not self.player or not sub_path:
            return False
        try:
            resolved = Path(sub_path).resolve()
            if not resolved.exists():
                if notify:
                    QMessageBox.warning(self, "提示", f"字幕文件不存在:\n{resolved}")
                return False
            uri = resolved.as_uri()
            ok = False
            try:
                res = self.player.add_slave(vlc.MediaSlaveType.subtitle, uri, bool(select))
                ok = (res == 0)
            except Exception:
                ok = False
            if not ok:
                try:
                    res = self.player.video_set_subtitle_file(str(resolved))
                    ok = bool(res)
                except Exception:
                    ok = False
            if ok:
                if str(resolved) not in self.current_subtitle_files:
                    self.current_subtitle_files.append(str(resolved))
                self._update_subtitle_button()
                if notify:
                    self.save_status_label.setText(f"💬 已加载: {resolved.name}")
                    QTimer.singleShot(2500, lambda: self.save_status_label.setText("💾 自动保存"))
            elif notify:
                QMessageBox.warning(self, "提示", f"字幕加载失败:\n{resolved.name}")
            return ok
        except Exception as e:
            if notify:
                QMessageBox.warning(self, "提示", f"加载字幕出错: {e}")
            return False

    def _decode_spu_name(self, raw_name):
        if isinstance(raw_name, bytes):
            try:
                return raw_name.decode('utf-8', errors='replace')
            except Exception:
                return str(raw_name)
        return str(raw_name)

    def load_subtitle_dialog(self):
        if not self.current_video_path:
            QMessageBox.information(self, "提示", "请先打开或播放一个视频，再加载外挂字幕。")
            return
        start_dir = str(Path(self.current_video_path).parent)
        file_path, _ = QFileDialog.getOpenFileName(
            self, "选择外挂字幕文件", start_dir,
            "字幕文件 (*.srt *.ass *.ssa *.vtt *.sub *.idx);;所有文件 (*)"
        )
        if file_path:
            self._attach_subtitle(file_path, select=True, notify=True)

    def _adjust_subtitle_delay(self, delta_ms):
        if not self.player:
            return
        try:
            cur = self.player.video_get_spu_delay() or 0
            new_val = 0 if delta_ms is None else cur + int(delta_ms * 1000)
            self.player.video_set_spu_delay(new_val)
            sec = new_val / 1_000_000.0
            self.save_status_label.setText(f"💬 字幕延迟: {sec:+.1f}s")
            QTimer.singleShot(2000, lambda: self.save_status_label.setText("💾 自动保存"))
        except Exception:
            pass

    def cycle_subtitle(self):
        if not self.player or not self.current_video_path:
            return
        try:
            descs = self.player.video_get_spu_description() or []
            track_ids = [t[0] for t in descs]
            if not track_ids:
                return
            current = self.player.video_get_spu()
            if current in track_ids:
                idx = track_ids.index(current)
                next_id = track_ids[(idx + 1) % len(track_ids)]
            else:
                next_id = track_ids[0]
            self.player.video_set_spu(next_id)
            label = dict((t[0], self._decode_spu_name(t[1])) for t in descs).get(next_id, "未知")
            self.save_status_label.setText(f"💬 字幕: {label}")
            QTimer.singleShot(2000, lambda: self.save_status_label.setText("💾 自动保存"))
        except Exception:
            pass

    def show_subtitle_menu(self):
        menu = QMenu(self)

        load_action = menu.addAction("📂 加载外部字幕文件...")
        load_action.triggered.connect(self.load_subtitle_dialog)

        if self.current_subtitle_files:
            menu.addSeparator()
            for sp in self.current_subtitle_files:
                name = Path(sp).name
                act = menu.addAction(f"📄 挂载: {name}")
                act.triggered.connect(lambda checked=False, p=sp: self._attach_subtitle(p, select=True, notify=True))

        if self.player and self.current_video_path:
            menu.addSeparator()
            try:
                current_spu = self.player.video_get_spu()
                descs = self.player.video_get_spu_description() or []
            except Exception:
                current_spu = -1
                descs = []

            off_action = menu.addAction("关闭字幕")
            off_action.setCheckable(True)
            off_action.setChecked(current_spu == -1)
            off_action.triggered.connect(lambda: self.player.video_set_spu(-1))

            for tid, raw_name in descs:
                if tid == -1:
                    continue
                tname = self._decode_spu_name(raw_name)
                act = menu.addAction(tname)
                act.setCheckable(True)
                act.setChecked(tid == current_spu)
                act.triggered.connect(lambda checked=False, track_id=tid: self.player.video_set_spu(track_id))

            menu.addSeparator()
            try:
                cur_delay_s = (self.player.video_get_spu_delay() or 0) / 1_000_000.0
            except Exception:
                cur_delay_s = 0.0
            delay_menu = menu.addMenu(f"⏱ 字幕延迟 ({cur_delay_s:+.1f}s)")
            delay_menu.addAction("提前 0.5 秒 (-0.5s)").triggered.connect(lambda: self._adjust_subtitle_delay(-500))
            delay_menu.addAction("推迟 0.5 秒 (+0.5s)").triggered.connect(lambda: self._adjust_subtitle_delay(500))
            delay_menu.addAction("重置为 0 秒").triggered.connect(lambda: self._adjust_subtitle_delay(None))

        if hasattr(self, 'subtitle_btn'):
            menu.exec(self.subtitle_btn.mapToGlobal(self.subtitle_btn.rect().bottomLeft()))
        else:
            menu.exec(QCursor.pos())

    # ===================== 进度更新（QTimer 主线程） =====================
    def update_progress(self):
        if self.player and self.current_video_duration > 0:
            try:
                if not self.player.is_playing():
                    if self.is_playing:
                        self.is_playing = False
                        self.play_btn.setText("▶ 播放")
                    return

                current = self.player.get_time() / 1000
                if current > 0:
                    self.current_progress = current
                    percent = int(current / self.current_video_duration * 1000)
                    self.progress_slider.setValue(percent)
                    self.current_time_label.setText(self.format_time(current))

                    if int(time.time()) % PROGRESS_SAVE_INTERVAL == 0:
                        self.save_progress(self.current_video_path, current)
                        self.save_status_label.setText("✅ 已保存")
                        QTimer.singleShot(2000, lambda: self.save_status_label.setText("💾 自动保存"))

                    if current >= self.current_video_duration - 2:
                        self.save_progress(self.current_video_path, self.current_video_duration)
                        self.stop()
                        QMessageBox.information(self, "完成", "视频播放完成！")
            except Exception as e:
                print("更新进度异常:", e)

    def auto_save_progress(self):
        if self.current_video_path and self.current_progress > 0:
            self.save_progress(self.current_video_path, self.current_progress)

    # ===================== 视频列表 =====================
    def get_video_files(self):
        video_extensions = {'.mp4', '.avi', '.mkv', '.mov', '.wmv', '.flv', '.m4v', '.mpg', '.mpeg', '.webm'}
        videos_by_folder = {}
        for ext in video_extensions:
            for video_file in self.video_folder.rglob(f'*{ext}'):
                try:
                    rel_path = video_file.relative_to(self.video_folder)
                    subject = rel_path.parts[0] if rel_path.parts else "未分类"
                    videos_by_folder.setdefault(subject, []).append(video_file)
                except:
                    continue
        return videos_by_folder

    def format_time(self, seconds):
        if not seconds or seconds < 0:
            return "0:00:00"
        hours = int(seconds // 3600)
        minutes = int((seconds % 3600) // 60)
        secs = int(seconds % 60)
        return f"{hours}:{minutes:02d}:{secs:02d}" if hours > 0 else f"{minutes}:{secs:02d}"

    def load_videos(self):
        self.expanded_subjects.clear()
        for i in range(self.video_tree.topLevelItemCount()):
            item = self.video_tree.topLevelItem(i)
            if item and item.isExpanded():
                text = item.text(0)
                if text.startswith("📁 "):
                    name_part = text[2:]
                    if '(' in name_part:
                        self.expanded_subjects.add(name_part[:name_part.rfind('(')].strip())
                    else:
                        self.expanded_subjects.add(name_part)

        self.video_tree.clear()
        self.video_items.clear()

        videos_by_folder = self.get_video_files()

        conn = sqlite3.connect(self.db_path)
        c = conn.cursor()
        c.execute('SELECT video_path, progress, duration FROM video_progress')
        db_records = {row[0]: (row[1], row[2]) for row in c.fetchall()}
        conn.close()

        total_videos = 0
        completed_videos = 0
        watching_videos = 0
        total_progress_sum = 0

        sort_mode = self.sort_combo.currentText() if hasattr(self, 'sort_combo') else "名称"
        reverse_order = self.reverse_check.isChecked() if hasattr(self, 'reverse_check') else False

        def video_sort_key(vf):
            rel = self.get_relative_path(str(vf))
            prog, dur = db_records.get(rel, (0, 0))
            if sort_mode == "进度":
                ratio = (prog / dur) if dur > 0 else -1
                return (ratio, natural_sort_key(vf.name))
            elif sort_mode == "时长":
                return (dur if dur > 0 else -1, natural_sort_key(vf.name))
            return natural_sort_key(vf.name)

        for subject in sorted(videos_by_folder.keys(), key=natural_sort_key):
            videos = sorted(videos_by_folder[subject], key=video_sort_key, reverse=reverse_order)
            subject_item = QTreeWidgetItem(self.video_tree)

            total_count = len(videos)
            completed_count = 0
            for video_file in videos:
                rel_path = self.get_relative_path(str(video_file))
                progress, duration = db_records.get(rel_path, (0, 0))
                if duration > 0 and progress >= duration - 5:
                    completed_count += 1

            subject_item.setText(0, f"📁 {subject} ({completed_count}/{total_count})")

            should_expand = subject in self.expanded_subjects
            subject_item.setExpanded(should_expand)

            for video_file in videos:
                rel_path = self.get_relative_path(str(video_file))
                progress, duration = db_records.get(rel_path, (0, 0))

                if duration > 0:
                    if progress >= duration - 5:
                        status = "✅ 已完成"
                        status_value = "completed"
                        completed_videos += 1
                    elif progress > 0:
                        status = "🔄 观看中"
                        status_value = "watching"
                        watching_videos += 1
                    else:
                        status = "⭕ 未开始"
                        status_value = "not_started"
                else:
                    status = "❓ 未知"
                    status_value = "unknown"

                video_info = {
                    'path': str(video_file),
                    'name': video_file.name,
                    'subject': subject,
                    'progress': progress,
                    'duration': duration,
                    'status': status_value,
                    'status_text': status,
                    'item': None
                }

                item = QTreeWidgetItem(subject_item)
                item.setText(0, video_file.name)
                item.setText(1, f"{self.format_time(progress)} / {self.format_time(duration)}" if duration > 0 else "未知 / 未知")
                item.setText(2, self.format_time(duration) if duration > 0 else "未知")
                item.setText(3, status)

                if status_value == 'completed':
                    item.setForeground(0, QColor("green"))
                    item.setForeground(3, QColor("green"))
                elif status_value == 'watching':
                    item.setForeground(0, QColor("orange"))
                    item.setForeground(3, QColor("orange"))

                video_info['item'] = item
                self.video_items[video_info['path']] = video_info
                total_videos += 1
                if duration > 0:
                    total_progress_sum += (progress / duration)

        self.total_label.setText(f"总视频: {total_videos}")
        self.completed_label.setText(f"已完成: {completed_videos}")
        self.watching_label.setText(f"观看中: {watching_videos}")
        if total_videos > 0:
            self.progress_label.setText(f"总进度: {total_progress_sum / total_videos * 100:.1f}%")
        self.filter_videos()

    def filter_videos(self):
        filter_type = self.filter_combo.currentData()
        search_text = self.search_input.text().lower()

        for video_info in self.video_items.values():
            item = video_info['item']
            show = True
            if filter_type != "all" and video_info['status'] != filter_type:
                show = False
            if search_text and search_text not in video_info['name'].lower():
                show = False
            item.setHidden(not show)

    def apply_sort(self):
        self.load_videos()

    def play_selected_video(self):
        selected = self.video_tree.currentItem()
        if selected:
            for video_info in self.video_items.values():
                if video_info['item'] == selected:
                    self.play_video(video_info['path'])
                    return

    def mark_as_completed(self):
        selected_videos = self.get_selected_videos()
        if not selected_videos:
            QMessageBox.warning(self, "提示", "请先选择一个或多个视频（也可以直接选中文件夹）")
            return

        to_mark = [(v['path'], v['duration']) for v in selected_videos if v['duration'] > 0]
        skipped = len(selected_videos) - len(to_mark)
        if not to_mark:
            QMessageBox.warning(self, "提示", "选中的视频时长均为未知，请先点击「📏 检测时长」")
            return

        conn = sqlite3.connect(self.db_path)
        c = conn.cursor()
        now = datetime.now()
        for video_path, duration in to_mark:
            rel_path = self.get_relative_path(video_path)
            c.execute('''
                UPDATE video_progress SET progress = ?, last_updated = ?
                WHERE video_path = ?
            ''', (int(duration), now, rel_path))
            if c.rowcount == 0:
                c.execute('''
                    INSERT INTO video_progress (video_path, progress, duration, last_updated)
                    VALUES (?, ?, ?, ?)
                ''', (rel_path, int(duration), int(duration), now))
        conn.commit()
        conn.close()

        self.load_videos()
        msg = f"已标记 {len(to_mark)} 个视频为看完"
        if skipped > 0:
            msg += f"（另有 {skipped} 个因时长未知已跳过，可先检测时长）"
        QMessageBox.information(self, "成功", msg)

    def reset_selected_video(self):
        selected_videos = self.get_selected_videos()
        if not selected_videos:
            QMessageBox.warning(self, "提示", "请先选择一个或多个视频（也可以直接选中文件夹）")
            return

        prompt = (f"确定要重置选中的 {len(selected_videos)} 个视频的进度吗？"
                  if len(selected_videos) > 1
                  else f"确定要重置这个视频的进度吗？\n\n{selected_videos[0]['name']}")
        if QMessageBox.question(self, "确认", prompt,
                                QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No) != QMessageBox.StandardButton.Yes:
            return

        conn = sqlite3.connect(self.db_path)
        c = conn.cursor()
        for video_info in selected_videos:
            rel_path = self.get_relative_path(video_info['path'])
            c.execute('DELETE FROM video_progress WHERE video_path = ?', (rel_path,))
        conn.commit()
        conn.close()
        self.load_videos()

    def get_selected_videos(self):
        """收集多选的视频项（支持 Ctrl/Shift 多选，也支持直接选中文件夹展开其下全部视频）"""
        selected_items = self.video_tree.selectedItems()
        if not selected_items:
            current = self.video_tree.currentItem()
            if current:
                selected_items = [current]

        item_to_info = {id(info['item']): info for info in self.video_items.values()}
        result = []
        seen_paths = set()

        def collect(node):
            node_id = id(node)
            if node_id in item_to_info:
                info = item_to_info[node_id]
                if info['path'] not in seen_paths:
                    seen_paths.add(info['path'])
                    result.append(info)
            for idx in range(node.childCount()):
                collect(node.child(idx))

        for item in selected_items:
            collect(item)
        return result

    def save_durations_batch(self, items):
        """批量写入多个视频时长: items = [(video_path, duration), ...]"""
        if not items:
            return
        conn = sqlite3.connect(self.db_path)
        c = conn.cursor()
        for video_path, duration in items:
            rel_path = self.get_relative_path(video_path)
            c.execute('''
                UPDATE video_progress SET duration = ? WHERE video_path = ?
            ''', (int(duration), rel_path))
            if c.rowcount == 0:
                c.execute('''
                    INSERT INTO video_progress (video_path, duration) VALUES (?, ?)
                ''', (rel_path, int(duration)))
        conn.commit()
        conn.close()

    def fix_duration(self):
        selected_videos = self.get_selected_videos()
        if not selected_videos:
            QMessageBox.warning(self, "提示", "请先选择一个或多个视频（也可以直接选中文件夹）")
            return

        # 单个视频：保持原有的便捷手动修正回退
        if len(selected_videos) == 1:
            video_info = selected_videos[0]
            new_duration = self.get_real_duration(video_info['path'])
            if new_duration > 0:
                self.save_duration(video_info['path'], new_duration)
                self.load_videos()
                QMessageBox.information(self, "成功", f"视频时长已更新为: {self.format_time(new_duration)}")
            else:
                duration_str, ok = QInputDialog.getText(
                    self, "手动修正时长",
                    f"请输入视频的实际时长（秒）:\n\n视频: {video_info['name']}\n\n1小时=3600秒"
                )
                if ok and duration_str.isdigit():
                    new_duration = int(duration_str)
                    if new_duration > 0:
                        self.save_duration(video_info['path'], new_duration)
                        self.load_videos()
                        QMessageBox.information(self, "成功", f"已更新时长为: {self.format_time(new_duration)}")
            return

        # 多个视频/文件夹：使用纯 Python 后台线程 + Queue + 主线程 QTimer 轮询
        if self.scan_thread and self.scan_thread.is_alive():
            QMessageBox.information(self, "提示", "当前已有正在进行的时长检测任务，请稍候。")
            return

        total = len(selected_videos)
        self.scan_queue = queue.Queue()
        self.scan_cancel_event = threading.Event()
        self.scan_dialog = QProgressDialog("正在后台检测视频时长...", "取消", 0, total, self)
        self.scan_dialog.setWindowTitle("批量检测视频时长")
        self.scan_dialog.setWindowModality(Qt.WindowModality.WindowModal)
        self.scan_dialog.setMinimumDuration(0)
        self.scan_dialog.setAutoClose(False)
        self.scan_dialog.setAutoReset(False)
        self.scan_dialog.setValue(0)
        self.scan_dialog.canceled.connect(self.scan_cancel_event.set)
        self.scan_dialog.show()

        self.scan_thread = threading.Thread(
            target=run_duration_scan,
            args=(selected_videos, self.scan_queue, self.scan_cancel_event, 4),
            daemon=True,
        )
        self.scan_thread.start()
        self.scan_timer.start(80)

    def _poll_scan_queue(self):
        if not self.scan_queue:
            self.scan_timer.stop()
            return

        finished_payload = None
        latest_progress = None
        while True:
            try:
                msg = self.scan_queue.get_nowait()
            except queue.Empty:
                break
            if msg[0] == 'progress':
                latest_progress = msg[1:]
            elif msg[0] == 'done':
                finished_payload = msg[1:]

        if latest_progress and self.scan_dialog:
            done, total, name = latest_progress
            self.scan_dialog.setValue(done)
            self.scan_dialog.setLabelText(f"({done}/{total}) 已完成: {name}")

        if finished_payload is not None:
            self.scan_timer.stop()
            updates, failed, total_seconds, cancelled, total = finished_payload
            self._on_scan_finished(updates, failed, total_seconds, cancelled, total)

    def _on_scan_finished(self, updates, failed, total_seconds, cancelled, total):
        dlg = self.scan_dialog
        self.scan_dialog = None
        if dlg:
            try:
                dlg.canceled.disconnect()
            except Exception:
                pass
            dlg.hide()
            dlg.deleteLater()
        self.scan_thread = None
        self.scan_queue = None
        self.scan_cancel_event = None

        if updates:
            self.save_durations_batch(updates)
            self.load_videos()

        title = "检测已取消" if cancelled else "检测结果汇总"
        summary = [
            "已取消检测，已完成的结果已保存！" if cancelled else "已检测完成！",
            f"• 成功更新: {len(updates)} / {total} 个视频",
            f"• 选中总时长: {self.format_time(total_seconds)}",
        ]
        if failed:
            preview = "\n".join(f"  - {name}" for name in failed[:8])
            more = f"\n  ... 等共 {len(failed)} 个" if len(failed) > 8 else ""
            summary.append(f"• 检测失败 ({len(failed)} 个):\n{preview}{more}")
        QMessageBox.information(self, title, "\n".join(summary))

    def open_video_folder(self):
        folder = str(self.video_folder)
        if sys.platform == 'win32':
            os.startfile(folder)
        elif sys.platform == 'darwin':
            subprocess.run(['open', folder])
        else:
            subprocess.run(['xdg-open', folder])

    # ===================== 关闭 =====================
    def closeEvent(self, event):
        self.scan_timer.stop()
        if self.scan_cancel_event:
            self.scan_cancel_event.set()
        if self.scan_thread and self.scan_thread.is_alive():
            self.scan_thread.join(timeout=2)
        self.save_timer.stop()
        self.control_hide_timer.stop()
        self.progress_timer.stop()
        if self.current_video_path and self.current_progress > 0:
            self.save_progress(self.current_video_path, self.current_progress)
        if self.player:
            self.player.stop()
        event.accept()


def main():
    core_dir = Path(__file__).resolve().parent
    log_path = core_dir / 'tracker.log'
    try:
        log_file = open(log_path, 'a', encoding='utf-8')
        faulthandler.enable(file=log_file)
    except Exception:
        log_file = None

    def _log_exception(exc_type, exc_value, exc_tb):
        ts = datetime.now().strftime('%Y-%m-%d %H:%M:%S')
        text = f"\n[{ts}] UNHANDLED EXCEPTION:\n" + ''.join(traceback.format_exception(exc_type, exc_value, exc_tb))
        try:
            with open(log_path, 'a', encoding='utf-8') as f:
                f.write(text)
        except Exception:
            pass
        sys.__excepthook__(exc_type, exc_value, exc_tb)

    sys.excepthook = _log_exception

    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument('--folder', default=None)
    args, qt_args = parser.parse_known_args()

    app = QApplication([sys.argv[0]] + qt_args)
    app.setApplicationName("视频学习进度追踪器")
    window = VideoTrackerApp(target_folder=args.folder)
    sys.exit(app.exec())


if __name__ == '__main__':
    main()