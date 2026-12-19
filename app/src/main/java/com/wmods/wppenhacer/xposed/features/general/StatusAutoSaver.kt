package com.wmods.wppenhacer.xposed.features.general

import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.HandlerThread
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.components.StatusItemWpp
import com.wmods.wppenhacer.xposed.core.db.MessageStore
import com.wmods.wppenhacer.xposed.features.media.StatusMediaDownloader
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.YukiLog
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Downloads new statuses as soon as they arrive, on Wi-Fi only.
 *
 *  - Contacts on the "always keep" list: saved permanently to
 *    `Download/WhatsApp/Saved Status/<Contact>/`, whether or not they are deleted later.
 *  - Everyone else: kept in a private temporary cache for up to ~26 h. If the uploader deletes
 *    the status manually, [DeletedStatusSaver] exports it; if it simply expires, the cache entry
 *    is thrown away.
 *
 * New statuses are found by a light query of the message database once a minute, which is more
 * robust across WhatsApp updates than hooking an obfuscated "status received" method.
 */
class StatusAutoSaver(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    private val attempts = ConcurrentHashMap<Long, Int>()

    @Throws(Throwable::class)
    override fun doHook() {
        if (!xprefs.getBoolean("status_auto_download", false)) return

        val thread = HandlerThread("WAE-StatusAutoSaver").apply { start() }
        val handler = Handler(thread.looper)
        val loop = object : Runnable {
            override fun run() {
                try {
                    scan()
                } catch (t: Throwable) {
                    YukiLog.log(t)
                }
                handler.postDelayed(this, SCAN_INTERVAL_MS)
            }
        }
        handler.postDelayed(loop, FIRST_SCAN_DELAY_MS)
    }

    private fun isOnWifi(): Boolean {
        return try {
            val cm = Utils.application.getSystemService(ConnectivityManager::class.java)
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (t: Throwable) {
            false
        }
    }

    private fun scan() {
        if (!xprefs.getBoolean("status_auto_download", false)) return
        if (!isOnWifi()) return

        StatusStore.purgeStash()

        val db = MessageStore.getInstance().getDatabase() ?: return
        val since = System.currentTimeMillis() - STATUS_LIFETIME_MS
        val rowIds = ArrayList<Long>()
        db.rawQuery(
            "SELECT m._id FROM message m " +
                    "JOIN chat c ON c._id = m.chat_row_id " +
                    "JOIN jid cj ON cj._id = c.jid_row_id " +
                    "WHERE cj.raw_string = 'status@broadcast' AND m.from_me = 0 " +
                    "AND m.timestamp > ? ORDER BY m._id ASC LIMIT 200",
            arrayOf(since.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) rowIds.add(cursor.getLong(0))
        }

        for (rowId in rowIds) {
            if ((attempts[rowId] ?: 0) >= MAX_ATTEMPTS) continue
            if (!isOnWifi()) return
            val done = try {
                processRow(rowId)
            } catch (t: Throwable) {
                YukiLog.log(t)
                false
            }
            if (!done) attempts[rowId] = (attempts[rowId] ?: 0) + 1
        }
    }

    /** Returns true when the status needs no further attempts. */
    private fun processRow(rowId: Long): Boolean {
        val fMessageObj = WppCore.getFMessageFromRowId(rowId) ?: return false
        val fMessage = FMessageWpp(fMessageObj)
        val messageId = fMessage.key.messageID
        if (messageId.isEmpty()) return true
        if (StatusStore.isDone(messageId)) return true

        val userJid = fMessage.userJid
        if (userJid.isNull) return false
        val statusItem = StatusItemWpp.from(fMessageObj) ?: return false

        val contact = StatusStore.contactInfo(userJid)
        val postedAt = fMessage.timeStamp.takeIf { it > 0 } ?: System.currentTimeMillis()
        val caption = runCatching { fMessage.messageStr }.getOrNull()
        val isMedia = statusItem.isMediaFile
        val keep = StatusStore.isKeepContact(xprefs, userJid)

        var media: File? = null
        var downloaded = false
        if (isMedia) {
            media = statusItem.getMediaFile()?.takeIf { it.isFile && it.length() > 0 }
            if (media == null) {
                val transfer = StatusMediaDownloader.Transfer()
                media = StatusMediaDownloader.download(transfer = transfer, statusItem = statusItem,
                    listener = object : StatusMediaDownloader.Listener {
                        override fun onDownloadProgress(read: Long, total: Long) {}
                        override fun onDecrypting() {}
                    })
                downloaded = media != null
            }
            if (media == null) return false
        }

        try {
            val extension = media?.extension.orEmpty()
            if (keep) {
                val folder = StatusStore.contactFolder(StatusStore.SAVED_ROOT, contact)
                val base = StatusStore.baseName(contact, postedAt)
                val details = StatusStore.detailsJson(
                    contact, postedAt, null, caption, isMedia, null, messageId
                )
                val ok = StatusStore.export(folder, base, extension.ifEmpty { "bin" }, media, details)
                if (!ok) return false
                StatusStore.markKept(messageId, folder, base)
            } else {
                StatusStore.stashPut(messageId, contact, postedAt, caption, isMedia, extension, media)
            }
        } finally {
            if (downloaded) media?.delete()
        }
        return true
    }

    override fun getPluginName(): String = "Status Auto Saver"

    companion object {
        private const val SCAN_INTERVAL_MS = 60_000L
        private const val FIRST_SCAN_DELAY_MS = 30_000L
        private const val STATUS_LIFETIME_MS = 24L * 60 * 60 * 1000
        private const val MAX_ATTEMPTS = 8
    }
}
