package com.studytracker.app.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.studytracker.app.data.AppPrefs
import com.studytracker.app.data.CourseDb
import com.studytracker.app.data.CourseScanner
import com.studytracker.app.data.DriveDetector
import com.studytracker.app.data.DriveInfo
import com.studytracker.app.data.FilterType
import com.studytracker.app.data.ListRow
import com.studytracker.app.data.ProgressDatabase
import com.studytracker.app.data.SortType
import com.studytracker.app.data.VideoItem
import com.studytracker.app.data.WatchStatus
import com.studytracker.app.data.formatSeconds
import com.studytracker.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var adapter: VideoListAdapter

    private var currentDrive: DriveInfo? = null
    private var courses: List<CourseDb> = emptyList()
    private var selectedCourseId: String = AppPrefs.COURSE_ALL
    private var currentFilter: FilterType = FilterType.ALL
    private var currentSearch: String = ""
    private var expandedSubjects: MutableSet<String> = mutableSetOf()
    private var resumeCandidate: VideoItem? = null

    private val legacyPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionBanner()
        detectAndScan()
    }

    private val allFilesSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updatePermissionBanner()
        detectAndScan()
    }

    private val playerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // 播放器退出后重新扫描硬盘，立刻反映最新进度
        currentDrive?.let { scanDrive(it) } ?: detectAndScan()
    }

    private val mediaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_MEDIA_MOUNTED -> {
                    Toast.makeText(this@MainActivity, "检测到外接存储已连接，正在识别课程...", Toast.LENGTH_SHORT).show()
                    detectAndScan()
                }
                Intent.ACTION_MEDIA_UNMOUNTED,
                Intent.ACTION_MEDIA_REMOVED,
                Intent.ACTION_MEDIA_EJECT -> {
                    detectAndScan()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        prefs = AppPrefs(this)
        selectedCourseId = prefs.selectedCourseId
        expandedSubjects = prefs.expandedSubjects.toMutableSet()

        setupUI()
        registerMediaBroadcast()
        updatePermissionBanner()
        detectAndScan()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(mediaReceiver) }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionBanner()
    }

    private fun setupUI() {
        adapter = VideoListAdapter(
            onToggleSubject = { key ->
                if (!expandedSubjects.remove(key)) expandedSubjects.add(key)
                prefs.expandedSubjects = expandedSubjects.toSet()
                renderList()
            },
            onVideoClick = { video -> openPlayer(video) },
            onVideoMoreClick = { video, anchor -> showVideoMenu(video, anchor) }
        )
        b.recyclerVideos.layoutManager = LinearLayoutManager(this)
        b.recyclerVideos.adapter = adapter

        b.swipeRefresh.setOnRefreshListener { detectAndScan() }
        b.btnRefresh.setOnClickListener { detectAndScan() }
        b.btnEmptyRescan.setOnClickListener { detectAndScan() }
        b.btnPickDrive.setOnClickListener { showDrivePickerDialog() }
        b.btnEmptyPick.setOnClickListener { showDrivePickerDialog() }
        b.btnGrantPermission.setOnClickListener { requestStoragePermission() }

        b.cardResume.setOnClickListener {
            resumeCandidate?.let { openPlayer(it) }
        }

        // 状态筛选 Chips
        b.chipGroupFilter.removeAllViews()
        FilterType.entries.forEach { ft ->
            val chip = Chip(this).apply {
                text = ft.label
                isCheckable = true
                isChecked = ft == currentFilter
                setOnClickListener {
                    currentFilter = ft
                    renderList()
                }
            }
            b.chipGroupFilter.addView(chip)
        }

        // 排序按钮
        updateSortButtonText()
        b.btnSort.setOnClickListener { showSortDialog() }

        // 搜索框
        b.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentSearch = s?.toString()?.trim().orEmpty()
                renderList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun registerMediaBroadcast() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addDataScheme("file")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(mediaReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(mediaReceiver, filter)
        }
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun updatePermissionBanner() {
        b.cardPermission.visibility = if (hasStoragePermission()) View.GONE else View.VISIBLE
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                allFilesSettingsLauncher.launch(intent)
            }.onFailure {
                val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                allFilesSettingsLauncher.launch(intent)
            }
        } else {
            legacyPermLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    private fun detectAndScan() {
        b.swipeRefresh.isRefreshing = true
        lifecycleScope.launch {
            val drive = withContext(Dispatchers.IO) {
                DriveDetector.detectBestDrive(this@MainActivity, prefs.manualRootPath)
            }
            currentDrive = drive
            if (drive == null) {
                b.swipeRefresh.isRefreshing = false
                b.tvDriveStatus.text = "未检测到外接硬盘"
                b.emptyDriveView.visibility = View.VISIBLE
                b.contentView.visibility = View.GONE
                courses = emptyList()
                return@launch
            }
            scanDrive(drive)
        }
    }

    private fun scanDrive(drive: DriveInfo) {
        b.swipeRefresh.isRefreshing = true
        lifecycleScope.launch {
            val scanned = withContext(Dispatchers.IO) {
                CourseScanner.scanDrive(drive.rootDir)
            }
            courses = scanned
            b.swipeRefresh.isRefreshing = false

            val dbCount = scanned.size
            val tag = if (drive.isPrimaryStudyDrive) "✓ " else ""
            b.tvDriveStatus.text = "$tag${drive.label} · 识别到 $dbCount 个课程库 (${drive.rootDir.absolutePath})"

            if (scanned.isEmpty()) {
                b.emptyDriveView.visibility = View.VISIBLE
                b.contentView.visibility = View.GONE
                b.tvEmptyTitle.text = "当前目录未找到课程视频"
                b.tvEmptyDesc.text = "当前路径：${drive.rootDir.absolutePath}\n请确认硬盘已挂载且已授予“所有文件访问权限”，或点击“手动选目录”。"
                return@launch
            }

            b.emptyDriveView.visibility = View.GONE
            b.contentView.visibility = View.VISIBLE

            if (selectedCourseId != AppPrefs.COURSE_ALL && scanned.none { it.id == selectedCourseId }) {
                selectedCourseId = AppPrefs.COURSE_ALL
                prefs.selectedCourseId = selectedCourseId
            }

            renderCourseChips()
            renderResumeCard()
            renderList()
        }
    }

    private fun renderCourseChips() {
        b.chipGroupCourses.removeAllViews()
        val totalAll = courses.sumOf { it.totalCount }
        b.chipGroupCourses.addView(createCourseChip("全部 ($totalAll)", AppPrefs.COURSE_ALL))
        courses.forEach { c ->
            val label = if (c.dbExistsInitially) {
                "${c.displayName} (${c.totalCount})"
            } else {
                "${c.displayName}* (${c.totalCount})"
            }
            b.chipGroupCourses.addView(createCourseChip(label, c.id))
        }
    }

    private fun createCourseChip(label: String, id: String): Chip {
        return Chip(this).apply {
            text = label
            isCheckable = true
            isChecked = (id == selectedCourseId)
            setOnClickListener {
                selectedCourseId = id
                prefs.selectedCourseId = id
                renderResumeCard()
                renderList()
            }
        }
    }

    private fun activeCourses(): List<CourseDb> {
        return if (selectedCourseId == AppPrefs.COURSE_ALL) courses
        else courses.filter { it.id == selectedCourseId }
    }

    private fun renderResumeCard() {
        val candidate = activeCourses()
            .flatMap { it.videos }
            .filter { it.status == WatchStatus.WATCHING && it.lastUpdated.isNotBlank() }
            .maxByOrNull { it.lastUpdated }

        resumeCandidate = candidate
        if (candidate != null) {
            b.cardResume.visibility = View.VISIBLE
            b.tvResumeName.text = "${candidate.courseName} · ${candidate.name}"
            b.tvResumeTime.text = formatSeconds(candidate.progress)
        } else {
            b.cardResume.visibility = View.GONE
        }
    }

    private fun renderList() {
        val active = activeCourses()
        val allVideos = active.flatMap { it.videos }

        // 顶部统计（基于当前所选课程库）
        val total = allVideos.size
        val completed = allVideos.count { it.status == WatchStatus.COMPLETED }
        val watching = allVideos.count { it.status == WatchStatus.WATCHING }
        val pct = if (total > 0) {
            allVideos.sumOf {
                if (it.duration > 0) (it.progress.toDouble() / it.duration.toDouble()).coerceIn(0.0, 1.0)
                else 0.0
            } / total * 100.0
        } else 0.0

        b.tvStatTotal.text = "总计 $total"
        b.tvStatCompleted.text = "完成 $completed"
        b.tvStatWatching.text = "在看 $watching"
        b.tvStatPercent.text = String.format("%.1f%%", pct)
        b.pbOverall.progress = (pct * 10).toInt()

        // 过滤与排序
        val q = currentSearch.lowercase()
        val showCourseBadge = selectedCourseId == AppPrefs.COURSE_ALL && active.size > 1
        val sortType = prefs.sortType
        val sortReverse = prefs.sortReverse

        val rows = mutableListOf<ListRow>()
        for (course in active) {
            val grouped = course.videos.groupBy { it.subject }
            val sortedSubjects = grouped.keys.sortedWith { a, b -> CourseScanner.compareNatural(a, b) }

            for (subject in sortedSubjects) {
                val subjectVideosAll = grouped[subject].orEmpty()
                val filtered = subjectVideosAll.filter { v ->
                    val statusOk = when (currentFilter) {
                        FilterType.ALL -> true
                        FilterType.WATCHING -> v.status == WatchStatus.WATCHING
                        FilterType.COMPLETED -> v.status == WatchStatus.COMPLETED
                        FilterType.NOT_STARTED -> v.status == WatchStatus.NOT_STARTED
                        FilterType.UNKNOWN -> v.status == WatchStatus.UNKNOWN
                    }
                    val searchOk = q.isEmpty() ||
                        v.name.lowercase().contains(q) ||
                        v.subject.lowercase().contains(q) ||
                        v.courseName.lowercase().contains(q)
                    statusOk && searchOk
                }
                if (filtered.isEmpty()) continue

                val sortedVideos = when (sortType) {
                    SortType.NAME -> filtered.sortedWith(CourseScanner.naturalNameComparator())
                    SortType.PROGRESS -> filtered.sortedBy { it.progressRatio }
                    SortType.DURATION -> filtered.sortedBy { it.duration }
                }.let { if (sortReverse) it.reversed() else it }

                val key = "${course.id}::$subject"
                val expanded = q.isNotEmpty() || currentFilter != FilterType.ALL || expandedSubjects.contains(key)
                val subjDone = subjectVideosAll.count { it.status == WatchStatus.COMPLETED }

                rows.add(
                    ListRow.SubjectHeader(
                        key = key,
                        courseName = course.displayName,
                        subjectName = subject,
                        completedCount = subjDone,
                        totalCount = subjectVideosAll.size,
                        isExpanded = expanded,
                        showCourseBadge = showCourseBadge
                    )
                )
                if (expanded) {
                    sortedVideos.forEach { rows.add(ListRow.VideoRow(it)) }
                }
            }
        }
        adapter.submitRows(rows)
    }

    private fun openPlayer(video: VideoItem) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_VIDEO_PATH, video.file.absolutePath)
            putExtra(PlayerActivity.EXTRA_VIDEO_NAME, video.name)
            putExtra(PlayerActivity.EXTRA_DB_PATH, video.dbFile.absolutePath)
            putExtra(PlayerActivity.EXTRA_DB_KEY, video.matchedDbKey ?: video.relativePath)
            putExtra(PlayerActivity.EXTRA_INITIAL_PROGRESS, video.progress)
            putExtra(PlayerActivity.EXTRA_INITIAL_DURATION, video.duration)
        }
        playerLauncher.launch(intent)
    }

    private fun showVideoMenu(video: VideoItem, anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, "▶ 播放")
        menu.menu.add(0, 2, 1, "✅ 标记为看完")
        menu.menu.add(0, 3, 2, "↺ 重置进度")
        menu.menu.add(0, 4, 3, "📏 手动修正时长")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> openPlayer(video)
                2 -> markAsCompleted(video)
                3 -> confirmReset(video)
                4 -> showFixDurationDialog(video)
            }
            true
        }
        menu.show()
    }

    private fun markAsCompleted(video: VideoItem) {
        if (video.duration <= 0) {
            Toast.makeText(this, "请先播放一次获取时长或手动修正时长", Toast.LENGTH_SHORT).show()
            showFixDurationDialog(video)
            return
        }
        val key = video.matchedDbKey ?: video.relativePath
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                ProgressDatabase.saveProgress(video.dbFile, key, video.duration, video.duration)
            }
            if (ok) {
                Toast.makeText(this@MainActivity, "已标记看完", Toast.LENGTH_SHORT).show()
                currentDrive?.let { scanDrive(it) }
            } else {
                Toast.makeText(this@MainActivity, "写入数据库失败，请检查权限", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun confirmReset(video: VideoItem) {
        AlertDialog.Builder(this)
            .setTitle("重置进度")
            .setMessage("确定要重置《${video.name}》的学习进度吗？")
            .setPositiveButton("重置") { _, _ ->
                val key = video.matchedDbKey ?: video.relativePath
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        ProgressDatabase.resetVideo(video.dbFile, key)
                    }
                    Toast.makeText(this@MainActivity, "已重置进度", Toast.LENGTH_SHORT).show()
                    currentDrive?.let { scanDrive(it) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showFixDurationDialog(video: VideoItem) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "输入总时长（秒），例如 3600 = 1小时"
            if (video.duration > 0) setText(video.duration.toString())
        }
        AlertDialog.Builder(this)
            .setTitle("手动修正时长（秒）")
            .setMessage(video.name)
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val sec = input.text.toString().trim().toLongOrNull() ?: 0L
                if (sec > 0) {
                    val key = video.matchedDbKey ?: video.relativePath
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            ProgressDatabase.saveDuration(video.dbFile, key, sec)
                        }
                        Toast.makeText(this@MainActivity, "已更新时长为 ${formatSeconds(sec)}", Toast.LENGTH_SHORT).show()
                        currentDrive?.let { scanDrive(it) }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSortDialog() {
        val options = arrayOf("名称（正序）", "名称（倒序）", "进度（正序）", "进度（倒序）", "时长（正序）", "时长（倒序）")
        val currentIdx = when (prefs.sortType) {
            SortType.NAME -> if (prefs.sortReverse) 1 else 0
            SortType.PROGRESS -> if (prefs.sortReverse) 3 else 2
            SortType.DURATION -> if (prefs.sortReverse) 5 else 4
        }
        AlertDialog.Builder(this)
            .setTitle("排序方式")
            .setSingleChoiceItems(options, currentIdx) { dialog, which ->
                prefs.sortType = when (which / 2) {
                    0 -> SortType.NAME
                    1 -> SortType.PROGRESS
                    else -> SortType.DURATION
                }
                prefs.sortReverse = (which % 2 == 1)
                updateSortButtonText()
                renderList()
                dialog.dismiss()
            }
            .show()
    }

    private fun updateSortButtonText() {
        val arrow = if (prefs.sortReverse) "↓" else "↑"
        b.btnSort.text = "${prefs.sortType.label} $arrow"
    }

    private fun showDrivePickerDialog() {
        val drives = DriveDetector.detectAllDrives(this)
        val labels = drives.map { d ->
            val tag = if (d.isPrimaryStudyDrive) "[Study_1TB 课程盘] " else "[外接盘] "
            "$tag${d.label}\n${d.rootDir.absolutePath}"
        }.toMutableList()
        labels.add("手动输入外接盘路径...")

        AlertDialog.Builder(this)
            .setTitle(if (drives.isEmpty()) "未检测到外接硬盘" else "选择外接课程硬盘")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < drives.size) {
                    val chosen = drives[which]
                    prefs.manualRootPath = chosen.rootDir.absolutePath
                    currentDrive = chosen
                    scanDrive(chosen)
                } else {
                    showManualPathDialog()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showManualPathDialog() {
        val input = EditText(this).apply {
            hint = "/storage/XXXX-XXXX"
            setText(prefs.manualRootPath ?: currentDrive?.rootDir?.absolutePath ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("输入 Study_1TB 外接盘根目录")
            .setView(input)
            .setPositiveButton("确定") { _, _ ->
                val path = input.text.toString().trim()
                val dir = File(path)
                if (DriveDetector.isInternalStorage(dir)) {
                    Toast.makeText(this, "已禁止扫描手机内置存储，请选择外接硬盘路径", Toast.LENGTH_SHORT).show()
                } else if (dir.exists() && dir.isDirectory && dir.canRead()) {
                    prefs.manualRootPath = dir.absolutePath
                    val info = DriveInfo(dir, dir.name.ifBlank { path }, false, true)
                    currentDrive = info
                    scanDrive(info)
                } else {
                    Toast.makeText(this, "路径不存在或无读取权限", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
