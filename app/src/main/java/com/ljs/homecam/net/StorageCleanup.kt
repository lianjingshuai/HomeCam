package com.ljs.homecam.net

import android.os.StatFs
import java.io.File
import java.util.Locale

object StorageCleanup {
    fun availableBytes(dir: File): Long {
        return try {
            StatFs(dir.absolutePath).availableBytes
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * 可用空间低于阈值（默认 500MB）时，按时间从最旧的文件（视频 mp4 / 纯音频 m4a）删起，
     * 一个不够删两个、两个不够删三个……直到可用空间 ≥ 阈值或没有文件可删。
     */
    fun enforce(dirs: List<File>, minFreeBytes: Long): Int {
        var deleted = 0
        try {
            val primary = dirs.firstOrNull() ?: return 0
            while (availableBytes(primary) < minFreeBytes) {
                var oldest: File? = null
                for (d in dirs) {
                    val f = d.listFiles { x ->
                        x.isFile && !x.name.startsWith(".") &&
                                (x.name.endsWith(".mp4") || x.name.endsWith(".m4a"))
                    }?.minByOrNull { it.name }
                    if (f != null && (oldest == null || f.name < oldest.name)) oldest = f
                }
                val victim = oldest ?: break
                if (!victim.delete()) break
                deleted++
            }
        } catch (_: Exception) {
        }
        return deleted
    }
}
