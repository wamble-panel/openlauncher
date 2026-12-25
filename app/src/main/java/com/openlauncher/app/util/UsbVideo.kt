package com.openlauncher.app.util

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/** The videos on the USB stick and SD card, from Android's own index. */
object UsbVideo {
    class Video(val uri: Uri, val title: String, val folder: String, val durationMs: Long)

    fun list(c: Context): List<Video> {
        val out = ArrayList<Video>()
        val volumes = runCatching { MediaStore.getExternalVolumeNames(c) }.getOrDefault(setOf(MediaStore.VOLUME_EXTERNAL))
        for (vol in volumes) runCatching {
            val table = MediaStore.Video.Media.getContentUri(vol)
            c.contentResolver.query(
                table,
                arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.DURATION),
                null, null, MediaStore.Video.Media.DISPLAY_NAME + " COLLATE NOCASE",
            )?.use { q ->
                while (q.moveToNext()) out += Video(
                    ContentUris.withAppendedId(table, q.getLong(0)), (q.getString(1) ?: "Video").substringBeforeLast('.'),
                    (q.getString(2) ?: "").trimEnd('/').substringAfterLast('/'), q.getLong(3),
                )
            }
        }
        return out.distinctBy { it.uri }
    }
}

/** When the picture may be seen: standing or crawling. The sound plays on. */
object VideoRules {
    const val HIDE_KMH = 8
    const val SHOW_KMH = 3

    /** Two limits, so it does not flicker around one speed. No speed known: as it was. */
    fun hidden(kmh: Int?, before: Boolean): Boolean = when {
        kmh == null -> before
        kmh >= HIDE_KMH -> true
        kmh <= SHOW_KMH -> false
        else -> before
    }

    fun time(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(java.util.Locale.US, s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(java.util.Locale.US, s / 60, s % 60)
    }
}
