package com.framemark.cx

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Owns a MediaStore row and stream for one CameraX still-image write.
 *
 * CameraX's MediaStore saver publishes its row even when the final copy fails.
 * Using an app-owned pending row plus OutputStream lets us publish only after
 * CameraX reports success, or delete the exact row after a failed write.
 */
internal object MediaStorePhotoOutput {
    data class Transaction internal constructor(
        val uri: Uri,
        internal val outputStream: OutputStream
    )

    private val ioExecutor = Executors.newSingleThreadExecutor()

    fun prepare(
        context: Context,
        displayName: String,
        callbackExecutor: Executor,
        callback: (Transaction?, Exception?) -> Unit
    ) {
        val resolver = context.applicationContext.contentResolver
        ioExecutor.execute {
            var uri: Uri? = null
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(
                            MediaStore.Images.Media.RELATIVE_PATH,
                            "${Environment.DIRECTORY_PICTURES}/Cx"
                        )
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                }
                uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("MediaStore tidak dapat membuat file foto.")
                val outputStream = resolver.openOutputStream(uri, "w")
                    ?: throw IOException("MediaStore tidak dapat membuka file foto.")
                val transaction = Transaction(uri, outputStream)
                callbackExecutor.execute { callback(transaction, null) }
            } catch (error: Exception) {
                uri?.let {
                    try {
                        deleteOwnedRow(resolver, it)
                    } catch (_: Exception) {
                        // Best-effort cleanup after a failed transaction setup.
                    }
                }
                callbackExecutor.execute { callback(null, error) }
            }
        }
    }

    fun finish(
        context: Context,
        transaction: Transaction,
        publish: Boolean,
        callbackExecutor: Executor,
        callback: (Boolean) -> Unit
    ) {
        val resolver = context.applicationContext.contentResolver
        ioExecutor.execute {
            var success = false
            try {
                transaction.outputStream.close()
                if (publish) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.IS_PENDING, 0)
                        }
                        success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            resolver.update(
                                transaction.uri,
                                values,
                                Bundle().apply {
                                    putInt(
                                        MediaStore.QUERY_ARG_MATCH_PENDING,
                                        MediaStore.MATCH_INCLUDE
                                    )
                                }
                            ) > 0
                        } else {
                            resolver.update(
                                MediaStore.setIncludePending(transaction.uri),
                                values,
                                null,
                                null
                            ) > 0
                        }
                    } else {
                        success = true
                    }
                }
            } catch (_: Exception) {
                success = false
            }

            if (!success) {
                try {
                    deleteOwnedRow(resolver, transaction.uri)
                } catch (_: Exception) {
                    // Best-effort cleanup; startup recovery handles old pending rows on Q+.
                }
            }
            callbackExecutor.execute { callback(success) }
        }
    }
    private fun deleteOwnedRow(
        resolver: android.content.ContentResolver,
        uri: Uri
    ) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> resolver.delete(
                uri,
                Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                resolver.delete(MediaStore.setIncludePending(uri), null, null)
            else -> resolver.delete(uri, null, null)
        }
    }

}
