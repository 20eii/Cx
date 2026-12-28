package com.framemark.cx

import android.content.ContentUris
import android.content.Context
import android.os.Bundle
import android.net.Uri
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

    /**
     * Deletes a known-invalid CameraX video output without blocking the camera callback.
     * CameraX documents these error outputs as malformed or unsafe to keep.
     */
    fun cleanupInvalidVideoOutput(context: Context, uri: Uri) {
        if (uri == Uri.EMPTY) return
        val resolver = context.applicationContext.contentResolver
        executor.execute {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    resolver.delete(
                        uri,
                        Bundle().apply {
                            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                        }
                    )
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    resolver.delete(MediaStore.setIncludePending(uri), null, null)
                } else {
                    resolver.delete(uri, null, null)
                }
            } catch (_: Exception) {
                // Best effort only; cleanup must never crash the camera flow.
            }
        }
    }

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
            val selectionArgs = arrayOf(relativePath, cutoffSeconds.toString())
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val queryArgs = Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                    putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(
                        android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                        selectionArgs
                    )
                }
                resolver.query(collection, projection, queryArgs, null)
            } else {
                resolver.query(
                    MediaStore.setIncludePending(collection),
                    projection,
                    selection,
                    selectionArgs,
                    null
                )
            }
            cursor?.use { cursor ->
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
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        resolver.delete(
                            uri,
                            Bundle().apply {
                                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                            }
                        )
                    } else {
                        resolver.delete(MediaStore.setIncludePending(uri), null, null)
                    }
                } catch (_: Exception) {
                    // Best effort: one stale row must not abort the remaining cleanup.
                }
            }
        } catch (_: Exception) {
            // Provider errors are non-fatal; leave media untouched.
        }
    }
}
