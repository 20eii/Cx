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
    private const val KEY_DISPLAY_NAME = "display_name"
    private const val PHASE_PREPARING = "preparing"
    private const val PHASE_WRITING = "writing"
    private const val PHASE_READY = "ready"

    data class Transaction internal constructor(
        val uri: Uri,
        internal val outputStream: OutputStream
    )

    private val ioExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var recoveryReady = false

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
                if (!recoveryReady) {
                    throw IOException("Pemulihan penyimpanan foto belum selesai. Coba buka ulang aplikasi.")
                }
                val preferences = appContext.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
                if (preferences.contains(KEY_URI) || preferences.contains(KEY_DISPLAY_NAME)) {
                    throw IOException("Transaksi foto sebelumnya belum pulih. Coba buka ulang aplikasi.")
                }

                // Persist a unique intent before MediaStore insertion. If the
                // process dies after insert but before the URI commit, startup
                // can locate this exact row by display name and owned folder.
                if (!writePreparingJournal(appContext, displayName)) {
                    throw IOException("Tidak dapat mencatat transaksi penyimpanan foto.")
                }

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
                    // Keep the PREPARING intent if the URI journal commit did
                    // not succeed; recovery can still find the row by name.
                    if (deleteOwnedRow(resolver, uri)) {
                        clearJournal(appContext, uri)
                        clearPreparingJournal(appContext, displayName)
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
                val insertedUri = uri
                try {
                    val cleaned = if (insertedUri != null) {
                        deleteOwnedRow(resolver, insertedUri)
                    } else {
                        deletePreparingRowsByName(resolver, displayName)
                    }
                    if (cleaned) {
                        val journalCleared = if (insertedUri != null) {
                            clearJournal(appContext, insertedUri) ||
                                clearPreparingJournal(appContext, displayName)
                        } else {
                            clearPreparingJournal(appContext, displayName)
                        }
                        if (!journalCleared) recoveryReady = false
                    }
                } catch (_: Exception) {
                    // Keep the intent/URI journal if exact-row cleanup failed.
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
                // The photo is already published; a journal-clear failure must
                // not turn that saved photo into a reported capture failure.
                // Keep the next capture blocked until startup recovery clears it.
                if (!clearJournal(appContext, transaction.uri)) {
                    recoveryReady = false
                }
            } else {
                try {
                    if (deleteOwnedRow(resolver, transaction.uri)) {
                        if (!clearJournal(appContext, transaction.uri)) {
                            recoveryReady = false
                        }
                    } else {
                        recoveryReady = false
                    }
                } catch (error: Exception) {
                    if (failure == null) failure = error
                    recoveryReady = false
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
        val displayName = preferences.getString(KEY_DISPLAY_NAME, null)
        if (uriString == null && displayName == null) {
            recoveryReady = true
            onComplete(true)
            return
        }
        val phase = preferences.getString(KEY_PHASE, PHASE_PREPARING) ?: PHASE_PREPARING
        val uri = try {
            uriString?.let(Uri::parse)
        } catch (_: Exception) {
            onComplete(false)
            return
        }

        ioExecutor.execute {
            val resolver = appContext.contentResolver
            val recovered = try {
                when {
                    phase == PHASE_PREPARING && displayName != null ->
                        deletePreparingRowsByName(resolver, displayName)
                    uri == null -> false
                    phase == PHASE_READY -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            publishPendingRow(resolver, uri, allowMissing = true)
                        } else {
                            true
                        }
                    }
                    else -> deleteOwnedRow(resolver, uri)
                }
            } catch (_: Exception) {
                false
            }

            val journalCleared = if (recovered) {
                if (uri != null) {
                    clearJournal(appContext, uri)
                } else {
                    displayName?.let { clearPreparingJournal(appContext, it) } ?: false
                }
            } else {
                false
            }
            recoveryReady = journalCleared
            onComplete(recovered && journalCleared)
        }
    }

    private fun publishPendingRow(
        resolver: android.content.ContentResolver,
        uri: Uri,
        allowMissing: Boolean = false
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
                // Missing rows are acceptable during startup recovery after a
                // previous publication/delete, but never prove a fresh save.
                allowMissing
            } else {
                val pendingColumn = it.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                pendingColumn >= 0 && it.getInt(pendingColumn) == 0
            }
        }
    }

    private fun writePreparingJournal(context: Context, displayName: String): Boolean =
        context.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_URI)
            .putString(KEY_DISPLAY_NAME, displayName)
            .putString(KEY_PHASE, PHASE_PREPARING)
            .commit()

    private fun writeJournal(context: Context, uri: Uri, phase: String): Boolean =
        context.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URI, uri.toString())
            .remove(KEY_DISPLAY_NAME)
            .putString(KEY_PHASE, phase)
            .commit()

    private fun clearPreparingJournal(context: Context, expectedDisplayName: String): Boolean {
        val preferences = context.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
        if (preferences.getString(KEY_DISPLAY_NAME, null) != expectedDisplayName) return false
        return preferences.edit()
            .remove(KEY_URI)
            .remove(KEY_DISPLAY_NAME)
            .remove(KEY_PHASE)
            .commit()
    }

    private fun clearJournal(context: Context, expectedUri: Uri?): Boolean {
        val preferences = context.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
        if (expectedUri != null &&
            preferences.getString(KEY_URI, null) != expectedUri.toString()
        ) return false
        if (expectedUri == null && preferences.getString(KEY_URI, null) != null) return false
        return preferences.edit()
            .remove(KEY_URI)
            .remove(KEY_DISPLAY_NAME)
            .remove(KEY_PHASE)
            .commit()
    }

    /**
     * Removes rows matching a pre-insert intent. The display name is generated
     * uniquely per capture and is additionally scoped to Pictures/Cx.
     */
    private fun deletePreparingRowsByName(
        resolver: android.content.ContentResolver,
        displayName: String
    ): Boolean {
        val selection: String
        val selectionArgs: Array<String>
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            selectionArgs = arrayOf(displayName, "${Environment.DIRECTORY_PICTURES}/Cx/")
        } else {
            val directory = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "Cx"
            )
            selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${MediaStore.Images.Media.DATA} = ?"
            selectionArgs = arrayOf(displayName, File(directory, displayName).absolutePath)
        }

        val cursor = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val queryArgs = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(
                    android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                    selectionArgs
                )
            }
            resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), queryArgs, null)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            resolver.query(
                MediaStore.setIncludePending(collection),
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                selectionArgs,
                null
            )
        } else {
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                selectionArgs,
                null
            )
        }) ?: return false

        val rows = cursor.use { result ->
            val idColumn = result.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            buildList {
                while (result.moveToNext()) {
                    add(Uri.withAppendedPath(collection, result.getLong(idColumn).toString()))
                }
            }
        }

        return rows.all { deleteOwnedRow(resolver, it) }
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
