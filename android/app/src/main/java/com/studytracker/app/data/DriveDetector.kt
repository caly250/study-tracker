package com.studytracker.app.data

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File

/**
 * 外接硬盘自动探测器（严格模式）：
 * 只识别可移动外接盘（彻底排除手机内置存储 /storage/emulated、/sdcard 等），
 * 自动锁定卷标 Study_1TB 或包含课程特征目录（中医执业医师考试 / 西医部分 / 医考帮 考研）的硬盘。
 */
object DriveDetector {

    const val TARGET_LABEL = "Study_1TB"

    private val SIGNATURE_DIRS = listOf(
        "中医执业医师考试",
        "西医部分",
        "医考帮 考研"
    )

    fun detectAllDrives(context: Context): List<DriveInfo> {
        val found = linkedMapOf<String, DriveInfo>()

        // 1. 通过 StorageManager 枚举外接可移动卷（严格跳过内置存储）
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        if (sm != null) {
            for (vol in sm.storageVolumes) {
                if (!vol.isRemovable) continue
                if (vol.state != Environment.MEDIA_MOUNTED &&
                    vol.state != Environment.MEDIA_MOUNTED_READ_ONLY
                ) continue
                val dir = getVolumeDirectory(vol) ?: continue
                if (!dir.exists() || !dir.isDirectory || isInternalStorage(dir)) continue
                val canonical = safeCanonical(dir)
                val desc = runCatching { vol.getDescription(context) }.getOrNull().orEmpty()
                val isPrimary = isStudyDrive(dir, desc)
                found[canonical] = DriveInfo(
                    rootDir = dir,
                    label = desc.ifBlank { dir.name },
                    isPrimaryStudyDrive = isPrimary,
                    isRemovable = true
                )
            }
        }

        // 2. 兜底扫描 /storage/* 与 /mnt/media_rw/*（仅外接挂载点，严格过滤 emulated/self/内置存储）
        for (mountRoot in listOf("/storage", "/mnt/media_rw")) {
            val storageDir = File(mountRoot)
            if (!storageDir.exists() || !storageDir.isDirectory) continue
            storageDir.listFiles()?.forEach { child ->
                if (!child.isDirectory) return@forEach
                val name = child.name
                if (name.equals("emulated", ignoreCase = true) ||
                    name.equals("self", ignoreCase = true) ||
                    name.equals("enc_emulated", ignoreCase = true)
                ) return@forEach
                if (!child.canRead() || isInternalStorage(child)) return@forEach
                val canonical = safeCanonical(child)
                if (!found.containsKey(canonical)) {
                    val isPrimary = isStudyDrive(child, name)
                    found[canonical] = DriveInfo(
                        rootDir = child,
                        label = name,
                        isPrimaryStudyDrive = isPrimary,
                        isRemovable = true
                    )
                }
            }
        }

        // 3. 排序：命中的 Study_1TB 课程盘排最前
        return found.values.sortedWith(
            compareByDescending<DriveInfo> { it.isPrimaryStudyDrive }
                .thenBy { it.label }
        )
    }

    fun detectBestDrive(context: Context, manualPath: String?): DriveInfo? {
        val drives = detectAllDrives(context)
        // 只自动锁定命中的 Study_1TB / 含课程特征目录的外接盘
        val primary = drives.firstOrNull { it.isPrimaryStudyDrive }
        if (primary != null) return primary

        // 若用户曾经手动指定过某个外接目录（且不是手机内置存储），才允许使用
        if (!manualPath.isNullOrBlank()) {
            val manualFile = File(manualPath)
            if (manualFile.exists() &&
                manualFile.isDirectory &&
                manualFile.canRead() &&
                !isInternalStorage(manualFile)
            ) {
                return DriveInfo(
                    rootDir = manualFile,
                    label = manualFile.name.ifBlank { manualPath },
                    isPrimaryStudyDrive = isStudyDrive(manualFile, manualFile.name),
                    isRemovable = true
                )
            }
        }

        // 严格模式：没插目标硬盘就返回 null，绝不扫描手机内置存储或其他无关目录
        return null
    }

    fun isInternalStorage(dir: File): Boolean {
        val canonical = safeCanonical(dir).replace('\\', '/').trimEnd('/')
        if (canonical == "/sdcard" || canonical.startsWith("/sdcard/")) return true
        if (canonical == "/storage/emulated" || canonical.startsWith("/storage/emulated/")) return true
        if (canonical == "/storage/self" || canonical.startsWith("/storage/self/")) return true
        val internalRoot = runCatching {
            safeCanonical(Environment.getExternalStorageDirectory()).replace('\\', '/').trimEnd('/')
        }.getOrNull()
        if (!internalRoot.isNullOrBlank() &&
            (canonical == internalRoot || canonical.startsWith("$internalRoot/"))
        ) return true
        return false
    }

    private fun isStudyDrive(dir: File, label: String): Boolean {
        if (label.contains(TARGET_LABEL, ignoreCase = true)) return true
        val children = runCatching { dir.list()?.toSet() }.getOrNull() ?: return false
        return SIGNATURE_DIRS.any { children.contains(it) }
    }

    private fun getVolumeDirectory(volume: StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return volume.directory
        }
        return runCatching {
            val method = volume.javaClass.getMethod("getPath")
            val path = method.invoke(volume) as? String
            if (!path.isNullOrBlank()) File(path) else null
        }.getOrNull()
    }

    private fun safeCanonical(file: File): String {
        return runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
    }
}
