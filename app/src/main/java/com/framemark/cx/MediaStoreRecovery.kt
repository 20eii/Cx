package com.framemark.cx

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Removes abandoned, still-pending Cx media rows left behind by a process death.
 *
 * Only this app's own Cx folders are queried, and only entries older than
 * 24 hours are eligible. Recent pending rows are left untouched.
 */
internal object MediaStoreRecovery {
    private val executor = Executors.newSingleThreadExecutor()

    fun cleanupStalePending(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return

        val resolver = context.applicationContext.contentResolver
        val cutoffSeconds = TimeUnit.MILLISECONDS.toSeconds(
            System.currentTimeMillis() - TimeUnit.HOURS.toMillis(24)
        )

        executor.execute {
            cleanupCollection(
                resolver = resolver,
                collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                relativePath = "Pictures/Cx/",
                cutoffSeconds = cutoffSeconds
            )
            cleanupCollection(
                resolver = resolver,
                collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                relativePath = "Movies/Cx/",
                cutoffSeconds = cutoffSeconds
            )
        }
    }

    private fun cleanupCollection(
        resolver: android.content.ContentResolver,
        collection: android.net.Uri,
        relativePath: String,
        cutoffSeconds: Long
    ) {
        val abandonedUris = mutableListOf<android.net.Uri>()
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.IS_PENDING} = 1 AND " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND " +
            "${MediaStore.MediaColumns.DATE_ADDED} < ?"

        try {
            resolver.query(
                collection,
                projection,
                selection,
                arrayOf(relativePath, cutoffSeconds.toString()),
                null
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                while (cursor.moveToNext()) {
                    abandonedUris += ContentUris.withAppendedId(
                        collection,
                        cursor.getLong(idColumn)
                    )
                }
            }

            abandonedUris.forEach { uri ->
                try {
                    resolver.delete(uri, null, null)
                } catch (_: SecurityException) {
                    // Best effort: retain the row if Android denies cleanup.
                } catch (_: IllegalArgumentException) {
                    // The row may already have been removed by the media provider.
                }
            }
        } catch (_: SecurityException) {
            // Recovery must never prevent the camera screen from opening.
        } catch (_: IllegalArgumentException) {
            // Unsupported provider behavior is non-fatal; leave media untouched.
        }
    }
}
