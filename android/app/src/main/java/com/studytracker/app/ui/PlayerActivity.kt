package com.studytracker.app.ui

import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.studytracker.app.data.AppPrefs
import com.studytracker.app.data.ProgressDatabase
import com.studytracker.app.data.formatSeconds
import com.studytracker.app.databinding.ActivityPlayerBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PlayerActivity : AppCompatActivity() {

    private lateinit var b: ActivityPlayerBinding
    private lateinit var prefs: AppPrefs

    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null

    private lateinit var videoFile: File
    private lateinit var dbFile: File
    private lateinit var dbKey: String
    private var videoName: String = ""

    private var initialProgressSec: Long = 0L
    private var durationSec: Long = 0L
    private var currentProgressSec: Long = 0L
    private var seekRestored = false
    private var lastAutoSaveMs = 0L
    private var isDraggingSeek = false
    private var isFullscreen = false
    private var isLocked = false
    private var controlsVisible = true
    private var playbackSpeed = 1.0f
    private var detectedSubtitles: List<File> = emptyList()
    private val loadedSubtitleFiles = mutableListOf<File>()
    private var subtitleAutoLoaded = false

    private val subtitlePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            lifecycleScope.launch(Dispatchers.IO) {
                val localFile = copyUriToCache(uri)
                withContext(Dispatchers.Main) {
                    if (localFile != null) {
                        attachSubtitleFile(localFile, notify = true)
                    } else {
                        Toast.makeText(this@PlayerActivity, "无法读取所选字幕文件", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable { setControlsVisible(false) }
    private val pollRunnable = object : Runnable {
        override fun run() {
            updatePlaybackState()
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = AppPrefs(this)
        playbackSpeed = prefs.playbackSpeed

        val videoPath = intent.getStringExtra(EXTRA_VIDEO_PATH)
        val dbPath = intent.getStringExtra(EXTRA_DB_PATH)
        dbKey = intent.getStringExtra(EXTRA_DB_KEY).orEmpty()
        videoName = intent.getStringExtra(EXTRA_VIDEO_NAME).orEmpty()
        initialProgressSec = intent.getLongExtra(EXTRA_INITIAL_PROGRESS, 0L)
        durationSec = intent.getLongExtra(EXTRA_INITIAL_DURATION, 0L)

        if (videoPath.isNullOrBlank() || dbPath.isNullOrBlank() || dbKey.isBlank()) {
            Toast.makeText(this, "参数错误，无法播放", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        videoFile = File(videoPath)
        dbFile = File(dbPath)
        if (!videoFile.exists()) {
            Toast.makeText(this, "视频文件不存在（可能硬盘已断开）", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        b.tvTitle.text = videoName
        b.btnSpeed.text = formatSpeed(playbackSpeed)
        b.tvTotalTime.text = formatSeconds(durationSec)
        b.tvCurrentTime.text = formatSeconds(initialProgressSec)

        setupControls()
        enterImmersive()
        initVlcAndPlay()
    }

    private fun setupControls() {
        b.playerRoot.setOnClickListener {
            if (isLocked) {
                b.btnUnlock.visibility = View.VISIBLE
                handler.removeCallbacks(hideUnlockRunnable)
                handler.postDelayed(hideUnlockRunnable, 3000L)
            } else {
                setControlsVisible(!controlsVisible)
            }
        }

        b.btnBack.setOnClickListener {
            saveProgressNow(async = false)
            finish()
        }

        b.btnPlayPause.setOnClickListener {
            val mp = mediaPlayer ?: return@setOnClickListener
            if (mp.isPlaying) {
                mp.pause()
                b.btnPlayPause.text = "▶ 播放"
                saveProgressNow(async = true)
            } else {
                mp.play()
                b.btnPlayPause.text = "⏸ 暂停"
            }
            scheduleHideControls()
        }

        b.btnRewind.setOnClickListener { seekBySeconds(-10L) }
        b.btnForward.setOnClickListener { seekBySeconds(10L) }

        b.btnSpeed.setOnClickListener { showSpeedDialog() }

        b.btnSubtitle.setOnClickListener {
            showSubtitleDialog()
            scheduleHideControls()
        }

        b.btnMarkDone.setOnClickListener {
            val targetDur = if (durationSec > 0) durationSec else currentProgressSec
            if (targetDur > 0) {
                currentProgressSec = targetDur
                durationSec = targetDur
                saveProgressNow(async = false)
                Toast.makeText(this, "已标记为看完！", Toast.LENGTH_SHORT).show()
                finish()
            } else {
                Toast.makeText(this, "尚未获取视频时长", Toast.LENGTH_SHORT).show()
            }
        }

        b.btnFullscreen.setOnClickListener {
            toggleOrientation()
            scheduleHideControls()
        }

        b.btnLock.setOnClickListener {
            isLocked = true
            setControlsVisible(false)
            b.btnUnlock.visibility = View.VISIBLE
            handler.postDelayed(hideUnlockRunnable, 2500L)
            showHint("已锁定触控")
        }

        b.btnUnlock.setOnClickListener {
            isLocked = false
            b.btnUnlock.visibility = View.GONE
            setControlsVisible(true)
            showHint("已解锁")
        }

        b.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && durationSec > 0) {
                    val sec = (progress / 1000.0 * durationSec).toLong()
                    b.tvCurrentTime.text = formatSeconds(sec)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isDraggingSeek = true
                handler.removeCallbacks(hideControlsRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isDraggingSeek = false
                if (durationSec > 0) {
                    val targetSec = ((seekBar?.progress ?: 0) / 1000.0 * durationSec).toLong()
                    mediaPlayer?.time = targetSec * 1000L
                    currentProgressSec = targetSec
                    showHint(formatSeconds(targetSec))
                }
                scheduleHideControls()
            }
        })
    }

    private val hideUnlockRunnable = Runnable {
        b.btnUnlock.visibility = View.GONE
    }

    private fun initVlcAndPlay() {
        val options = arrayListOf(
            "--no-drop-late-frames",
            "--no-skip-frames",
            "--rtsp-tcp",
            "-vvv"
        )
        val vlc = LibVLC(this, options)
        val mp = MediaPlayer(vlc)
        libVlc = vlc
        mediaPlayer = mp

        mp.attachViews(b.vlcVideoLayout, null, false, false)

        mp.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Playing -> {
                    runOnUiThread {
                        b.btnPlayPause.text = "⏸ 暂停"
                        mp.rate = playbackSpeed
                        if (!seekRestored && initialProgressSec > 0) {
                            val totalMs = mp.length
                            val effectiveDur = if (totalMs > 0) totalMs / 1000L else durationSec
                            if (effectiveDur <= 0 || initialProgressSec < effectiveDur - 5) {
                                mp.time = initialProgressSec * 1000L
                                showHint("已续播至 ${formatSeconds(initialProgressSec)}")
                            }
                            seekRestored = true
                        }
                        if (!subtitleAutoLoaded && detectedSubtitles.isNotEmpty()) {
                            subtitleAutoLoaded = true
                            val currentSpu = mp.spuTrack
                            if (currentSpu <= 0) {
                                attachSubtitleFile(detectedSubtitles.first(), notify = false)
                            }
                        }
                    }
                }
                MediaPlayer.Event.Paused -> {
                    runOnUiThread { b.btnPlayPause.text = "▶ 播放" }
                }
                MediaPlayer.Event.LengthChanged -> {
                    val lenSec = event.lengthChanged / 1000L
                    if (lenSec > 0) {
                        val shouldSaveDur = (durationSec <= 0 || kotlin.math.abs(durationSec - lenSec) > 3)
                        durationSec = lenSec
                        runOnUiThread { b.tvTotalTime.text = formatSeconds(durationSec) }
                        if (shouldSaveDur) {
                            lifecycleScope.launch(Dispatchers.IO) {
                                ProgressDatabase.saveDuration(dbFile, dbKey, lenSec)
                            }
                        }
                    }
                }
                MediaPlayer.Event.EndReached -> {
                    runOnUiThread {
                        if (durationSec > 0) currentProgressSec = durationSec
                        saveProgressNow(async = false)
                        Toast.makeText(this, "视频播放完成！", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
                MediaPlayer.Event.EncounteredError -> {
                    runOnUiThread {
                        Toast.makeText(this, "播放出错，请检查硬盘连接或文件是否完整", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        detectedSubtitles = findMatchingSubtitles(videoFile)
        subtitleAutoLoaded = false
        updateSubtitleButton()

        val media = Media(vlc, Uri.fromFile(videoFile))
        media.setHWDecoderEnabled(true, false)
        mp.media = media
        media.release()

        mp.rate = playbackSpeed
        mp.play()

        lastAutoSaveMs = System.currentTimeMillis()
        handler.post(pollRunnable)
        scheduleHideControls()
    }

    private fun updatePlaybackState() {
        val mp = mediaPlayer ?: return
        if (!mp.isPlaying) return

        val lenMs = mp.length
        if (lenMs > 0 && durationSec <= 0) {
            durationSec = lenMs / 1000L
            b.tvTotalTime.text = formatSeconds(durationSec)
        }

        val curMs = mp.time
        if (curMs > 0) {
            currentProgressSec = curMs / 1000L
            if (!isDraggingSeek) {
                b.tvCurrentTime.text = formatSeconds(currentProgressSec)
                if (durationSec > 0) {
                    b.seekBar.progress =
                        ((currentProgressSec.toDouble() / durationSec.toDouble()) * 1000.0)
                            .toInt().coerceIn(0, 1000)
                }
            }

            val now = System.currentTimeMillis()
            if (now - lastAutoSaveMs >= 10_000L) {
                lastAutoSaveMs = now
                saveProgressNow(async = true)
            }

            if (durationSec > 5 && currentProgressSec >= durationSec - 2) {
                currentProgressSec = durationSec
                saveProgressNow(async = true)
            }
        }
    }

    private fun saveProgressNow(async: Boolean) {
        val prog = currentProgressSec.coerceAtLeast(0L)
        val dur = durationSec.takeIf { it > 0 }
        if (prog <= 0 && dur == null) return

        if (async) {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = ProgressDatabase.saveProgress(dbFile, dbKey, prog, dur)
                withContext(Dispatchers.Main) {
                    if (ok) {
                        val t = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                        b.tvSaveStatus.text = "✅ 已保存 ($t)"
                    } else {
                        b.tvSaveStatus.text = "⚠ 保存失败，请检查权限"
                    }
                }
            }
        } else {
            val ok = ProgressDatabase.saveProgress(dbFile, dbKey, prog, dur)
            if (!ok) {
                b.tvSaveStatus.text = "⚠ 保存失败"
            }
        }
    }

    private fun seekBySeconds(deltaSec: Long) {
        val mp = mediaPlayer ?: return
        val maxSec = if (durationSec > 0) durationSec else Long.MAX_VALUE
        val target = (currentProgressSec + deltaSec).coerceIn(0L, maxSec)
        mp.time = target * 1000L
        currentProgressSec = target
        b.tvCurrentTime.text = formatSeconds(target)
        val sign = if (deltaSec > 0) "+${deltaSec}s" else "${deltaSec}s"
        showHint("$sign  (${formatSeconds(target)})")
        scheduleHideControls()
    }

    private fun showSpeedDialog() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.25f, 2.5f, 3.0f, 4.0f)
        val labels = speeds.map { formatSpeed(it) }.toTypedArray()
        val selected = speeds.indexOfFirst { kotlin.math.abs(it - playbackSpeed) < 0.01f }
        AlertDialog.Builder(this)
            .setTitle("播放倍速（当前 ${formatSpeed(playbackSpeed)}）")
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                playbackSpeed = speeds[which]
                prefs.playbackSpeed = playbackSpeed
                mediaPlayer?.rate = playbackSpeed
                b.btnSpeed.text = formatSpeed(playbackSpeed)
                showHint("倍速 ${formatSpeed(playbackSpeed)}")
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun formatSpeed(speed: Float): String {
        return if (speed % 1f == 0f) {
            String.format(Locale.US, "%.1fx", speed)
        } else {
            String.format(Locale.US, "%.2fx", speed).trimEnd('0').let {
                if (it.endsWith(".")) "${it}0x" else it
            }
        }
    }

    private fun findMatchingSubtitles(video: File): List<File> {
        val parent = video.parentFile ?: return emptyList()
        val files = parent.listFiles() ?: return emptyList()
        val videoStem = video.nameWithoutExtension.lowercase(Locale.ROOT)
        val exact = mutableListOf<File>()
        val prefixed = mutableListOf<File>()
        for (f in files) {
            if (!f.isFile) continue
            val ext = f.extension.lowercase(Locale.ROOT)
            if (ext !in SUBTITLE_EXTENSIONS) continue
            val subStem = f.nameWithoutExtension.lowercase(Locale.ROOT)
            when {
                subStem == videoStem -> exact.add(f)
                subStem.startsWith("$videoStem.") -> prefixed.add(f)
            }
        }
        exact.sortBy { it.name.lowercase(Locale.ROOT) }
        prefixed.sortBy { it.name.lowercase(Locale.ROOT) }
        return exact + prefixed
    }

    private fun updateSubtitleButton() {
        val hasSubs = detectedSubtitles.isNotEmpty() || loadedSubtitleFiles.isNotEmpty()
        b.btnSubtitle.text = if (hasSubs) "字幕✓" else "字幕"
        b.btnSubtitle.setTextColor(
            if (hasSubs) 0xFFA7F3D0.toInt() else 0xFFFFFFFF.toInt()
        )
    }

    private fun attachSubtitleFile(file: File, notify: Boolean) {
        val mp = mediaPlayer ?: return
        if (!file.exists()) {
            if (notify) Toast.makeText(this, "字幕文件不存在", Toast.LENGTH_SHORT).show()
            return
        }
        val ok = runCatching {
            mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(file), true)
        }.getOrDefault(false)
        if (ok) {
            if (loadedSubtitleFiles.none { it.absolutePath == file.absolutePath }) {
                loadedSubtitleFiles.add(file)
            }
            updateSubtitleButton()
            if (notify) showHint("已加载字幕: ${file.name}")
        } else if (notify) {
            Toast.makeText(this, "加载字幕失败: ${file.name}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyUriToCache(uri: Uri): File? {
        return runCatching {
            var displayName = "subtitle_${System.currentTimeMillis()}.srt"
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) displayName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    }
                }
            }
            val dir = File(cacheDir, "subs")
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, displayName)
            contentResolver.openInputStream(uri)?.use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
            outFile
        }.getOrNull()
    }

    private fun showSubtitleDialog() {
        val mp = mediaPlayer ?: return
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        items.add("📂 手动选择字幕文件...")
        actions.add {
            runCatching {
                subtitlePicker.launch(arrayOf("*/*"))
            }.onFailure {
                Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
            }
        }

        val currentSpu = runCatching { mp.spuTrack }.getOrDefault(-1)
        items.add(if (currentSpu == -1) "✓ 关闭字幕" else "关闭字幕")
        actions.add {
            mp.setSpuTrack(-1)
            showHint("已关闭字幕")
        }

        val tracks = runCatching { mp.spuTracks }.getOrNull()
        if (tracks != null) {
            for (t in tracks) {
                if (t.id == -1) continue
                val prefix = if (t.id == currentSpu) "✓ " else ""
                val label = t.name?.takeIf { it.isNotBlank() } ?: "字幕轨 ${t.id}"
                items.add("$prefix$label")
                val trackId = t.id
                actions.add {
                    mp.setSpuTrack(trackId)
                    showHint("字幕: $label")
                }
            }
        }

        for (sub in detectedSubtitles) {
            if (loadedSubtitleFiles.none { it.absolutePath == sub.absolutePath }) {
                items.add("📄 挂载: ${sub.name}")
                actions.add { attachSubtitleFile(sub, notify = true) }
            }
        }

        val delaySec = runCatching { mp.spuDelay / 1_000_000.0 }.getOrDefault(0.0)
        items.add("⏱ 字幕提前 0.5s (当前 ${String.format(Locale.US, "%+.1fs", delaySec)})")
        actions.add {
            val next = runCatching { mp.spuDelay }.getOrDefault(0L) - 500_000L
            mp.setSpuDelay(next)
            showHint("字幕延迟 ${String.format(Locale.US, "%+.1fs", next / 1_000_000.0)}")
        }
        items.add("⏱ 字幕推迟 0.5s")
        actions.add {
            val next = runCatching { mp.spuDelay }.getOrDefault(0L) + 500_000L
            mp.setSpuDelay(next)
            showHint("字幕延迟 ${String.format(Locale.US, "%+.1fs", next / 1_000_000.0)}")
        }
        if (delaySec != 0.0) {
            items.add("⏱ 重置字幕延迟为 0s")
            actions.add {
                mp.setSpuDelay(0L)
                showHint("字幕延迟已重置")
            }
        }

        AlertDialog.Builder(this)
            .setTitle("外挂字幕")
            .setItems(items.toTypedArray()) { _, which ->
                actions[which].invoke()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toggleOrientation() {
        isFullscreen = !isFullscreen
        requestedOrientation = if (isFullscreen) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        enterImmersive()
    }

    private fun enterImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        b.controlsOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) scheduleHideControls()
        else handler.removeCallbacks(hideControlsRunnable)
    }

    private fun scheduleHideControls() {
        handler.removeCallbacks(hideControlsRunnable)
        handler.postDelayed(hideControlsRunnable, 4500L)
    }

    private fun showHint(text: String) {
        b.tvToastHint.text = text
        b.tvToastHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideHintRunnable)
        handler.postDelayed(hideHintRunnable, 1300L)
    }

    private val hideHintRunnable = Runnable {
        b.tvToastHint.visibility = View.GONE
    }

    override fun onPause() {
        super.onPause()
        saveProgressNow(async = false)
        mediaPlayer?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        saveProgressNow(async = false)
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.detachViews()
            mediaPlayer?.release()
            libVlc?.release()
        }
        mediaPlayer = null
        libVlc = null
    }

    companion object {
        const val EXTRA_VIDEO_PATH = "video_path"
        const val EXTRA_VIDEO_NAME = "video_name"
        const val EXTRA_DB_PATH = "db_path"
        const val EXTRA_DB_KEY = "db_key"
        const val EXTRA_INITIAL_PROGRESS = "initial_progress"
        const val EXTRA_INITIAL_DURATION = "initial_duration"
        private val SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt", "sub", "idx")
    }
}
