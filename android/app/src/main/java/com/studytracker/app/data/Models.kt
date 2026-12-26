package com.studytracker.app.data

import java.io.File

/** 识别到的外接盘信息 */
data class DriveInfo(
    val rootDir: File,
    val label: String,
    val isPrimaryStudyDrive: Boolean,
    val isRemovable: Boolean
)

/** 数据库中的单条进度记录 */
data class ProgressRecord(
    val originalKey: String,
    val normalizedKey: String,
    val progress: Long,
    val duration: Long,
    val lastUpdated: String
)

/** 单个课程数据库（例如：中医课程、实践课程、西医部分、医考帮 考研） */
data class CourseDb(
    val id: String,
    val displayName: String,
    val courseDir: File,
    val dbFile: File,
    val dbExistsInitially: Boolean,
    val videos: List<VideoItem>
) {
    val totalCount: Int get() = videos.size
    val completedCount: Int get() = videos.count { it.status == WatchStatus.COMPLETED }
    val watchingCount: Int get() = videos.count { it.status == WatchStatus.WATCHING }
    val overallProgressPercent: Double
        get() {
            if (videos.isEmpty()) return 0.0
            val sum = videos.sumOf {
                if (it.duration > 0) (it.progress.toDouble() / it.duration.toDouble()).coerceIn(0.0, 1.0)
                else 0.0
            }
            return (sum / videos.size) * 100.0
        }
}

enum class WatchStatus {
    COMPLETED,
    WATCHING,
    NOT_STARTED,
    UNKNOWN
}

enum class FilterType(val label: String) {
    ALL("全部"),
    WATCHING("观看中"),
    COMPLETED("已完成"),
    NOT_STARTED("未开始"),
    UNKNOWN("未知时长")
}

enum class SortType(val label: String) {
    NAME("名称"),
    PROGRESS("进度"),
    DURATION("时长")
}

/** 单个视频条目 */
data class VideoItem(
    val courseId: String,
    val courseName: String,
    val dbFile: File,
    val file: File,
    val name: String,
    val subject: String,
    val relativePath: String,        // 正斜杠相对路径，用于展示与新建记录
    val matchedDbKey: String?,       // 命中数据库中的原始 key（可能含反斜杠或为裸文件名）
    val progress: Long,              // 秒
    val duration: Long,              // 秒
    val lastUpdated: String
) {
    val status: WatchStatus
        get() = when {
            duration <= 0 -> WatchStatus.UNKNOWN
            progress >= duration - 5 -> WatchStatus.COMPLETED
            progress > 0 -> WatchStatus.WATCHING
            else -> WatchStatus.NOT_STARTED
        }

    val progressRatio: Float
        get() = if (duration > 0) (progress.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
}

/** 列表渲染用的行模型 */
sealed class ListRow {
    data class SubjectHeader(
        val key: String,
        val courseName: String,
        val subjectName: String,
        val completedCount: Int,
        val totalCount: Int,
        val isExpanded: Boolean,
        val showCourseBadge: Boolean
    ) : ListRow()

    data class VideoRow(
        val video: VideoItem
    ) : ListRow()
}

/** 时间格式化（与电脑端 video_tracker.py 一致） */
fun formatSeconds(seconds: Long): String {
    if (seconds <= 0) return "0:00"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) {
        String.format("%d:%02d:%02d", h, m, s)
    } else {
        String.format("%d:%02d", m, s)
    }
}
