package com.studytracker.app.data

import java.io.File

/**
 * 多课程数据库自动发现与视频扫描器。
 *
 * 规则：
 * 1. 自动扫描硬盘（最大深度 3 层）查找所有 `video_progress.db`，忽略 软件 / build / dist / 系统目录。
 * 2. 对于尚无 `video_progress.db` 但包含视频的顶层目录（如 `医考帮 考研`），自动识别为独立课程库，
 *    并在用户首次播放或修改进度时自动在对应根目录创建同款 `video_progress.db`。
 * 3. 每个课程库的视频严格只匹配并写入自己目录下的 `video_progress.db`，避免不同课程数据混淆。
 */
object CourseScanner {

    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "avi", "mkv", "mov", "wmv", "flv", "m4v", "mpg", "mpeg", "webm"
    )

    private val IGNORED_DIRS = setOf(
        "软件", "build", "dist", "localpycs",
        "\$RECYCLE.BIN", "System Volume Information", "Android", "LOST.DIR"
    )

    private val NATURAL_SPLIT_REGEX = Regex("([0-9]+)")

    fun scanDrive(rootDir: File): List<CourseDb> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()

        // 1. 查找所有已有的 video_progress.db（跳过忽略目录）
        val dbDirs = linkedSetOf<File>()
        findExistingDbDirs(rootDir, maxDepth = 3, currentDepth = 0, result = dbDirs)

        // 2. 补充尚无 video_progress.db 但含有视频的顶层课程目录（例如：医考帮 考研）
        rootDir.listFiles()?.forEach { child ->
            if (!child.isDirectory || shouldIgnore(child.name)) return@forEach
            val alreadyCovered = dbDirs.any { isSameOrChild(it, child) }
            if (!alreadyCovered && hasAnyVideoRecursive(child, maxDepth = 4)) {
                dbDirs.add(child)
            }
        }

        // 3. 按课程目录构建 CourseDb 对象
        return dbDirs
            .sortedBy { relativeDisplayPath(rootDir, it) }
            .mapNotNull { courseDir ->
                val dbFile = File(courseDir, ProgressDatabase.DB_FILE_NAME)
                val dbExists = dbFile.exists()
                val records = if (dbExists) ProgressDatabase.loadAllRecords(dbFile) else emptyList()
                val videoFiles = mutableListOf<File>()
                collectVideos(courseDir, excludedRoots = dbDirs.filter { it != courseDir && isSameOrChild(it, courseDir) }.toSet(), result = videoFiles)

                if (videoFiles.isEmpty() && !dbExists) return@mapNotNull null

                val courseId = relativeDisplayPath(rootDir, courseDir)
                val displayName = courseDir.name
                val items = videoFiles.map { vf ->
                    val rel = ProgressDatabase.normalizePath(
                        vf.toRelativeString(courseDir)
                    )
                    val subject = if (rel.contains('/')) rel.substringBefore('/') else "未分类"
                    val matched = ProgressDatabase.matchRecord(rel, vf.name, records)
                    VideoItem(
                        courseId = courseId,
                        courseName = displayName,
                        dbFile = dbFile,
                        file = vf,
                        name = vf.name,
                        subject = subject,
                        relativePath = rel,
                        matchedDbKey = matched?.originalKey,
                        progress = matched?.progress ?: 0L,
                        duration = matched?.duration ?: 0L,
                        lastUpdated = matched?.lastUpdated ?: ""
                    )
                }.sortedWith(naturalNameComparator())

                CourseDb(
                    id = courseId,
                    displayName = displayName,
                    courseDir = courseDir,
                    dbFile = dbFile,
                    dbExistsInitially = dbExists,
                    videos = items
                )
            }
            .filter { it.videos.isNotEmpty() || it.dbExistsInitially }
    }

    private fun findExistingDbDirs(
        dir: File,
        maxDepth: Int,
        currentDepth: Int,
        result: MutableSet<File>
    ) {
        if (currentDepth > maxDepth || !dir.isDirectory || !dir.canRead()) return
        if (currentDepth > 0 && shouldIgnore(dir.name)) return

        val dbCandidate = File(dir, ProgressDatabase.DB_FILE_NAME)
        if (dbCandidate.exists() && dbCandidate.isFile) {
            result.add(dir)
        }

        if (currentDepth == maxDepth) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory && !shouldIgnore(child.name)) {
                findExistingDbDirs(child, maxDepth, currentDepth + 1, result)
            }
        }
    }

    private fun hasAnyVideoRecursive(dir: File, maxDepth: Int, depth: Int = 0): Boolean {
        if (depth > maxDepth || !dir.isDirectory || !dir.canRead() || shouldIgnore(dir.name)) return false
        val files = dir.listFiles() ?: return false
        for (f in files) {
            if (f.isFile && f.extension.lowercase() in VIDEO_EXTENSIONS) return true
        }
        for (f in files) {
            if (f.isDirectory && hasAnyVideoRecursive(f, maxDepth, depth + 1)) return true
        }
        return false
    }

    private fun collectVideos(
        dir: File,
        excludedRoots: Set<File>,
        result: MutableList<File>
    ) {
        if (!dir.isDirectory || !dir.canRead()) return
        if (excludedRoots.any { safePath(it) == safePath(dir) }) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                if (!shouldIgnore(child.name)) {
                    collectVideos(child, excludedRoots, result)
                }
            } else if (child.isFile && child.extension.lowercase() in VIDEO_EXTENSIONS) {
                result.add(child)
            }
        }
    }

    private fun shouldIgnore(name: String): Boolean {
        return name in IGNORED_DIRS || name.startsWith(".")
    }

    private fun isSameOrChild(candidate: File, parent: File): Boolean {
        val c = safePath(candidate)
        val p = safePath(parent)
        return c == p || c.startsWith("$p/")
    }

    private fun safePath(file: File): String {
        return runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            .replace('\\', '/')
            .trimEnd('/')
    }

    private fun relativeDisplayPath(root: File, target: File): String {
        val r = safePath(root)
        val t = safePath(target)
        return if (t.startsWith("$r/")) t.removePrefix("$r/") else target.name
    }

    /** 自然排序：按数字段落数值比较，避免 10 排在 2 前面 */
    fun naturalNameComparator(): Comparator<VideoItem> = Comparator { a, b ->
        compareNatural(a.name, b.name)
    }

    fun compareNatural(a: String, b: String): Int {
        val partsA = splitNatural(a)
        val partsB = splitNatural(b)
        val len = minOf(partsA.size, partsB.size)
        for (i in 0 until len) {
            val pa = partsA[i]
            val pb = partsB[i]
            val na = pa.toLongOrNull()
            val nb = pb.toLongOrNull()
            val cmp = if (na != null && nb != null) {
                na.compareTo(nb)
            } else {
                pa.lowercase().compareTo(pb.lowercase())
            }
            if (cmp != 0) return cmp
        }
        return partsA.size.compareTo(partsB.size)
    }

    private fun splitNatural(text: String): List<String> {
        val out = mutableListOf<String>()
        var last = 0
        for (m in NATURAL_SPLIT_REGEX.findAll(text)) {
            if (m.range.first > last) out.add(text.substring(last, m.range.first))
            out.add(m.value)
            last = m.range.last + 1
        }
        if (last < text.length) out.add(text.substring(last))
        return out
    }
}
