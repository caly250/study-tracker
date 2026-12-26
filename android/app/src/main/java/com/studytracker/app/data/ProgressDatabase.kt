package com.studytracker.app.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 与电脑端 video_tracker.py 100% 双向互通的 SQLite 数据库读写器。
 *
 * 关键兼容性设计：
 * 1. 表结构完全一致：video_progress(video_path TEXT PRIMARY KEY, progress INTEGER, duration INTEGER, last_updated TIMESTAMP)
 * 2. 强制 journal_mode=DELETE & synchronous=FULL —— 避免 exFAT 外接盘上产生 -wal/-shm 导致跨设备丢进度或损坏
 * 3. 读取时自动归一化 '/' 与 '\\'；命中已有记录时保留原始 video_path 作为更新 key，绝不产生重复行
 * 4. 时间戳格式与 Python datetime.now() 一致：yyyy-MM-dd HH:mm:ss.SSSSSS
 */
object ProgressDatabase {

    const val DB_FILE_NAME = "video_progress.db"
    private const val TABLE = "video_progress"

    private fun timestampNow(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return sdf.format(Date()) + "000"
    }

    fun normalizePath(path: String): String {
        return path.replace('\\', '/').trimStart('/')
    }

    private fun openDb(dbFile: File, createIfMissing: Boolean, readOnly: Boolean): SQLiteDatabase? {
        if (!dbFile.exists() && !createIfMissing) return null
        dbFile.parentFile?.let { if (!it.exists()) it.mkdirs() }

        val flags = if (readOnly) {
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        } else {
            SQLiteDatabase.OPEN_READWRITE or
                (if (createIfMissing) SQLiteDatabase.CREATE_IF_NECESSARY else 0) or
                SQLiteDatabase.NO_LOCALIZED_COLLATORS
        }

        return runCatching {
            val db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, flags)
            if (!readOnly) {
                // 强制回滚日志模式为 DELETE，拔插 exFAT 外接盘最安全
                runCatching { db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() } }
                runCatching { db.rawQuery("PRAGMA synchronous=FULL", null).use { it.moveToFirst() } }
                ensureSchema(db)
            }
            db
        }.getOrNull()
    }

    private fun ensureSchema(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE (
                video_path TEXT PRIMARY KEY,
                progress INTEGER DEFAULT 0,
                duration INTEGER DEFAULT 0,
                last_updated TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """.trimIndent()
        )
    }

    /** 读取指定数据库内的全部记录 */
    fun loadAllRecords(dbFile: File): List<ProgressRecord> {
        if (!dbFile.exists() || !dbFile.canRead()) return emptyList()
        val list = mutableListOf<ProgressRecord>()
        val db = openDb(dbFile, createIfMissing = false, readOnly = true) ?: return emptyList()
        db.use { database ->
            runCatching {
                database.rawQuery(
                    "SELECT video_path, progress, duration, COALESCE(last_updated, '') FROM $TABLE",
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val rawKey = cursor.getString(0) ?: continue
                        val prog = cursor.getLong(1)
                        val dur = cursor.getLong(2)
                        val updated = cursor.getString(3) ?: ""
                        list.add(
                            ProgressRecord(
                                originalKey = rawKey,
                                normalizedKey = normalizePath(rawKey),
                                progress = prog,
                                duration = dur,
                                lastUpdated = updated
                            )
                        )
                    }
                }
            }
        }
        return list
    }

    /**
     * 与电脑端 video_tracker.py 一致的匹配策略（并额外兼容无路径分隔符的裸文件名）：
     * 1. 归一化后精确匹配
     * 2. 后两级路径（父目录/文件名）后缀匹配
     * 3. 裸文件名匹配（兼容 D:\西医部分\video_progress.db 中的旧记录）
     */
    fun matchRecord(
        normalizedRelPath: String,
        fileName: String,
        records: List<ProgressRecord>
    ): ProgressRecord? {
        if (records.isEmpty()) return null

        // 1. 精确匹配
        records.firstOrNull { it.normalizedKey == normalizedRelPath }?.let { return it }

        // 2. 两级后缀匹配
        val relParts = normalizedRelPath.split('/')
        if (relParts.size >= 2) {
            val suffix = "${relParts[relParts.size - 2]}/${relParts.last()}"
            records.firstOrNull { it.normalizedKey.endsWith(suffix) }?.let { return it }
        }

        // 3. 裸文件名兜底匹配（仅当 DB 记录不包含 '/' 或文件名完全相等）
        records.firstOrNull {
            val dbName = it.normalizedKey.substringAfterLast('/')
            dbName == fileName && !it.normalizedKey.contains('/')
        }?.let { return it }

        // 4. 任意同文件名记录（如果文件名唯一）
        val sameName = records.filter { it.normalizedKey.substringAfterLast('/') == fileName }
        if (sameName.size == 1) return sameName.first()

        return null
    }

    /** 保存播放进度（原地更新已有 key，或新增正斜杠相对路径记录） */
    fun saveProgress(
        dbFile: File,
        keyToUse: String,
        progressSeconds: Long,
        durationSeconds: Long? = null
    ): Boolean {
        val db = openDb(dbFile, createIfMissing = true, readOnly = false) ?: return false
        return db.use { database ->
            runCatching {
                val values = ContentValues().apply {
                    put("progress", progressSeconds.coerceAtLeast(0L))
                    put("last_updated", timestampNow())
                    if (durationSeconds != null && durationSeconds > 0) {
                        put("duration", durationSeconds)
                    }
                }
                val rows = database.update(TABLE, values, "video_path = ?", arrayOf(keyToUse))
                if (rows == 0) {
                    values.put("video_path", keyToUse)
                    if (!values.containsKey("duration")) values.put("duration", 0L)
                    database.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                true
            }.getOrDefault(false)
        }
    }

    /** 仅更新时长 */
    fun saveDuration(dbFile: File, keyToUse: String, durationSeconds: Long): Boolean {
        if (durationSeconds <= 0) return false
        val db = openDb(dbFile, createIfMissing = true, readOnly = false) ?: return false
        return db.use { database ->
            runCatching {
                val values = ContentValues().apply {
                    put("duration", durationSeconds)
                    put("last_updated", timestampNow())
                }
                val rows = database.update(TABLE, values, "video_path = ?", arrayOf(keyToUse))
                if (rows == 0) {
                    values.put("video_path", keyToUse)
                    values.put("progress", 0L)
                    database.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                true
            }.getOrDefault(false)
        }
    }

    /** 重置视频进度（删除记录，与电脑端一致） */
    fun resetVideo(dbFile: File, keyToUse: String): Boolean {
        if (!dbFile.exists()) return true
        val db = openDb(dbFile, createIfMissing = false, readOnly = false) ?: return false
        return db.use { database ->
            runCatching {
                database.delete(TABLE, "video_path = ?", arrayOf(keyToUse))
                true
            }.getOrDefault(false)
        }
    }
}
