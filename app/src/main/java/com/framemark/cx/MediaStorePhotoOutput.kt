package com.framemark.cx

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.database.sqlite.SQLiteFullException
import android.system.ErrnoException
import android.system.OsConstants
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Owns a MediaStore row and stream for one CameraX still-image write.
 *
 * A durable journal records the exact row URI and transaction phase. This
 * allows startup recovery to remove interrupted writes on Android 9 (which
 * has no IS_PENDING) and to finish publishing a completed pending row on Q+.
 */
internal object MediaStorePhotoOutput {
    private const val JOURNAL_PREFS = "photo_output_journal"
    private const val KEY_URI = "uri"
    private const val KEY_PHASE = "phase"
    private const val PHASE_WRITING = "writing"
    private const val PHASE_READY = "ready"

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
        val appContext = context.applicationContext
        val resolver = appContext.contentResolver
        ioExecutor.execute {
            var uri: Uri? = null
            var openedStream: OutputStream? = null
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
                    } else {
                        val photoDirectory = File(
                            Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES
                            ),
                            "Cx"
                        )
                        if (!photoDirectory.isDirectory && !photoDirectory.mkdirs()) {
                            throw IOException("Folder Pictures/Cx tidak dapat dibuat.")
                        }
                        put(
                            MediaStore.Images.Media.DATA,
                            File(photoDirectory, displayName).absolutePath
                        )
                    }
                }
                uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("MediaStore tidak dapat membuat file foto.")

                // Persist the exact URI before CameraX receives the stream.
                if (!writeJournal(appContext, uri, PHASE_WRITING)) {
                    if (deleteOwnedRow(resolver, uri)) {
                        clearJournal(appContext, uri)
                    }
                    throw IOException("Tidak dapat mencatat transaksi penyimpanan foto.")
                }

                val outputStream = resolver.openOutputStream(uri, "w")
                    ?: throw IOException("MediaStore tidak dapat membuka file foto.")
                openedStream = outputStream
                val transaction = Transaction(uri, outputStream)
                callbackExecutor.execute { callback(transaction, null) }
                openedStream = null // Ownership transferred to the callback/session.
            } catch (error: Exception) {
                try {
                    openedStream?.close()
                } catch (_: Exception) {
                    // Continue with exact-row cleanup even if stream close fails.
                }
                uri?.let {
                    try {
                        if (deleteOwnedRow(resolver, it)) {
                            clearJournal(appContext, it)
                        }
                    } catch (_: Exception) {
                        // Keep the journal if exact-row cleanup failed.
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
        callback: (Boolean, Exception?) -> Unit
    ) {
        val appContext = context.applicationContext
        val resolver = appContext.contentResolver
        ioExecutor.execute {
            var success = false
            var failure: Exception? = null
            try {
                transaction.outputStream.close()
                if (publish && writeJournal(appContext, transaction.uri, PHASE_READY)) {
                    success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        publishPendingRow(resolver, transaction.uri)
                    } else {
                        // Legacy MediaStore rows are visible immediately; the
                        // durable READY phase protects completed writes at restart.
                        true
                    }
                }
            } catch (error: Exception) {
                failure = error
                success = false
            }

            if (success) {
                clearJournal(appContext, transaction.uri)
            } else {
                try {
                    if (deleteOwnedRow(resolver, transaction.uri)) {
                        clearJournal(appContext, transaction.uri)
                    }
                } catch (error: Exception) {
                    if (failure == null) failure = error
                    // Leave the exact URI journaled for the next startup recovery.
                }
            }
            callbackExecutor.execute { callback(success, failure) }
        }
    }

    /**
     * Recovers the single still-photo transaction that may have been interrupted
     * by process death. WRITING is discarded; READY is preserved and published.
     */
    fun recoverInterrupted(
        context: Context,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val appContext = context.applicationContext
        val preferences = appContext.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
        val uriString = preferences.getString(KEY_URI, null)
        if (uriString == null) {
            onComplete(true)
            return
        }
        val phase = preferences.getString(KEY_PHASE, PHASE_WRITING) ?: PHASE_WRITING
        val uri = try {
            Uri.parse(uriString)
        } catch (_: Exception) {
            clearJournal(appContext, null)
            onComplete(true)
            return
        }

        ioExecutor.execute {
            val resolver = appContext.contentResolver
            val recovered = try {
                if (phase == PHASE_READY) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        publishPendingRow(resolver, uri)
                    } else {
                        true
                    }
                } else {
                    deleteOwnedRow(resolver, uri)
                }
            } catch (_: Exception) {
                false
            }

            if (recovered) clearJournal(appContext, uri)
            onComplete(recovered)
        }
    }

    private fun publishPendingRow(
        resolver: android.content.ContentResolver,
        uri: Uri
    ): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.IS_PENDING, 0)
        }
        val updated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            resolver.update(
                uri,
                values,
                Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }
            )
        } else {
            resolver.update(
                MediaStore.setIncludePending(uri),
                values,
                null,
                null
            )
        }
        if (updated > 0) return true

        // A crash may occur after publication but before the journal is cleared.
        // Treat an already-published row (or an already-removed row) as recovered.
        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            resolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.IS_PENDING),
                Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                },
                null
            )
        } else {
            resolver.query(
                MediaStore.setIncludePending(uri),
                arrayOf(MediaStore.MediaColumns.IS_PENDING),
                null,
                null,
                null
            )
        } ?: return false
        return cursor.use {
            if (!it.moveToFirst()) {
                true
            } else {
                val pendingColumn = it.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                pendingColumn >= 0 && it.getInt(pendingColumn) == 0
            }
        }
    }

    private fun writeJournal(context: Context, uri: Uri, phase: String): Boolean =
        context.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URI, uri.toString())
            .putString(KEY_PHASE, phase)
            .commit()

    private fun clearJournal(context: Context, expectedUri: Uri?) {
        val preferences = context.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
        if (expectedUri != null &&
            preferences.getString(KEY_URI, null) != expectedUri.toString()
        ) return
        preferences.edit().remove(KEY_URI).remove(KEY_PHASE).commit()
    }

    private fun deleteOwnedRow(
        resolver: android.content.ContentResolver,
        uri: Uri
    ): Boolean {
        val deleted = when {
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
        if (deleted > 0) return true

        // A zero delete count can mean the row was already removed. Confirm
        // absence before clearing the durable recovery journal.
        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            resolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns._ID),
                Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                },
                null
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            resolver.query(
                MediaStore.setIncludePending(uri),
                arrayOf(MediaStore.MediaColumns._ID),
                null,
                null,
                null
            )
        } else {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
        }
        return cursor?.use { !it.moveToFirst() } ?: false
    }

    fun describeFailure(error: Throwable?): String {
        var current = error
        repeat(8) {
            if (current == null) return@repeat
            if (current is ErrnoException && current.errno == OsConstants.ENOSPC) {
                return "Penyimpanan penuh. Kosongkan ruang lalu coba ambil foto lagi."
            }
            if (current is SQLiteFullException) {
                return "Penyimpanan penuh. Kosongkan ruang lalu coba ambil foto lagi."
            }
            val message = current.message.orEmpty().lowercase()
            if (message.contains("enospc") ||
                message.contains("no space left") ||
                message.contains("database or disk is full") ||
                message.contains("disk full")
            ) {
                return "Penyimpanan penuh. Kosongkan ruang lalu coba ambil foto lagi."
            }
            current = current.cause
        }
        return error?.message?.takeIf { it.isNotBlank() }
            ?: "Gagal menyimpan foto. Periksa ruang penyimpanan dan coba lagi."
    }
}
