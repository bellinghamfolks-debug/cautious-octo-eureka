package com.abdullah.visionbridge.data.phone

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest

/**
 * The language model that describes and reads on the phone itself, and how it gets there.
 *
 * It is 3.5 GB, so it is fetched once from Google's own publication rather than carried in the app, by Android's
 * download service: that goes on with the app closed and the screen off, and takes up again where a lost connection
 * stopped it. Revision and SHA-256 are pinned. A file that is not exactly this one is deleted, never opened.
 */
class PhoneModel(context: Context) {
    sealed interface State {
        data object Absent : State
        data class Coming(val percent: Int, val waiting: Boolean) : State
        data object Checking : State
        data object Ready : State
        data class Failed(val reason: String) : State
    }

    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val kept = context.getSharedPreferences("phone_model", Context.MODE_PRIVATE)
    private val downloads get() = context.getSystemService(DownloadManager::class.java)
    private val folder: File? get() = context.getExternalFilesDir(FOLDER)
    private val arriving: File? get() = folder?.let { File(it, "$FILE.part") }
    private var following: Job? = null

    private val current = MutableStateFlow<State>(State.Absent)
    val state: StateFlow<State> = current.asStateFlow()

    /** The checked file, or null. */
    val file: File? get() = folder?.let { File(it, FILE) }?.takeIf { it.length() == BYTES && kept.getString(CHECKED, null) == SHA256 }

    init {
        if (file != null) current.value = State.Ready
        else if (kept.getLong(DOWNLOAD, -1) >= 0) follow()
    }

    /** Starts the download; over a metered connection only when the user has said so. */
    @Synchronized fun fetch(overMobileData: Boolean) {
        if (file != null || following?.isActive == true) return
        val target = arriving ?: return fail(NO_STORAGE)
        if ((folder?.usableSpace ?: 0) < BYTES + ROOM_BYTES) return fail(NO_ROOM)
        target.delete()
        val request = DownloadManager.Request(Uri.parse(URL))
            .setTitle("نموذج الوصف والقراءة بدون إنترنت")
            .setDestinationInExternalFilesDir(context, FOLDER, target.name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setAllowedOverMetered(overMobileData)
            .setAllowedOverRoaming(false)
        val id = runCatching { downloads.enqueue(request) }.getOrElse { return fail("تعذر بدء التنزيل") }
        kept.edit().putLong(DOWNLOAD, id).apply()
        DiagnosticHub.record("PHONE_MODEL_DOWNLOAD", mapOf("overMobileData" to overMobileData))
        follow()
    }

    /** Ends a download, or removes the model. */
    @Synchronized fun remove() {
        following?.cancel()
        kept.getLong(DOWNLOAD, -1).takeIf { it >= 0 }?.let { id -> runCatching { downloads.remove(id) } }
        kept.edit().clear().apply()
        arriving?.delete()
        folder?.let { File(it, FILE) }?.delete()
        current.value = State.Absent
    }

    private fun follow() {
        following = scope.launch {
            val id = kept.getLong(DOWNLOAD, -1)
            while (isActive) {
                var status = -1; var got = 0L; var reason = 0
                runCatching {
                    downloads.query(DownloadManager.Query().setFilterById(id))?.use { row ->
                        if (row.moveToFirst()) {
                            status = row.getInt(row.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                            got = row.getLong(row.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                            reason = row.getInt(row.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        }
                    }
                }
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> return@launch arrived()
                    DownloadManager.STATUS_FAILED, -1 -> {
                        kept.edit().remove(DOWNLOAD).apply()
                        DiagnosticHub.record("PHONE_MODEL_DOWNLOAD_FAILED", mapOf("reason" to reason))
                        return@launch fail(if (reason == DownloadManager.ERROR_INSUFFICIENT_SPACE) NO_ROOM else "توقف التنزيل. اضغط التنزيل مرة أخرى.")
                    }
                    else -> current.value = State.Coming((got * 100 / BYTES).toInt().coerceIn(0, 99), status != DownloadManager.STATUS_RUNNING)
                }
                delay(1_000)
            }
        }
    }

    private fun arrived() {
        current.value = State.Checking
        val part = arriving ?: return fail(NO_STORAGE)
        val right = part.length() == BYTES && digest(part) == SHA256
        DiagnosticHub.record("PHONE_MODEL_CHECKED", mapOf("right" to right, "bytes" to part.length()))
        val whole = File(part.parentFile, FILE)
        if (right) whole.delete()
        if (!right || !part.renameTo(whole)) {
            part.delete()
            kept.edit().remove(DOWNLOAD).apply()
            return fail("الملف الذي وصل غير سليم وحُذف. اضغط التنزيل مرة أخرى.")
        }
        kept.edit().remove(DOWNLOAD).putString(CHECKED, SHA256).apply()
        current.value = State.Ready
    }

    private fun fail(reason: String) { current.value = State.Failed(reason) }

    private fun digest(file: File): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val block = ByteArray(1 shl 20)
            while (true) { val n = input.read(block); if (n < 0) break; sha.update(block, 0, n) }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Gemma 4 E4B, Apache-2.0. Of the two sizes this read three times as many words of a worn label. */
        const val BYTES = 3_486_040_064L
        const val SHA256 = "5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d"
        private const val REVISION = "b36a48015f01c40eb6f973fc4dd3b7e67d1f734e"
        const val FILE = "gemma-4-E4B-it.litertlm"
        const val URL = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/$REVISION/$FILE"
        private const val FOLDER = "phone-model"
        private const val DOWNLOAD = "download"
        private const val CHECKED = "checked"
        /** What the runtime keeps beside the model once it has prepared it for this phone. */
        private const val ROOM_BYTES = 2_000_000_000L
        private const val NO_STORAGE = "ذاكرة الهاتف غير متاحة الآن"
        private const val NO_ROOM = "المساحة لا تكفي. يحتاج التنزيل نحو ستة جيجابايت فارغة."
    }
}
