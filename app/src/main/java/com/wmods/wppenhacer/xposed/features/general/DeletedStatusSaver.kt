package com.wmods.wppenhacer.xposed.features.general

import android.content.SharedPreferences
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FStatusWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.YukiLog
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps a copy of every status that its uploader deletes (revokes), together with who posted it,
 * when it was posted and when it was deleted.
 *
 * Each saved status goes to `<download folder>/WhatsApp/Deleted Status/` as
 *   `<Contact>_<number>_posted-<date>_deleted-<date>.<ext>`
 * plus a `.json` file with the same base name holding the details (contact name, number,
 * posted/deleted time, caption/text).
 *
 * This only observes the revoke event: it never changes the result, so it works on its own and
 * together with "Anti-Delete Status".
 */
class DeletedStatusSaver(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    private val handledMessageIds = ConcurrentHashMap.newKeySet<String>()

    @Throws(Throwable::class)
    override fun doHook() {
        if (!xprefs.getBoolean("deleted_status_saver", false)) return

        val revokeStatusMethod = Unobfuscator.loadAntiRevokeFStatusMethod(classLoader)
        revokeStatusMethod.hook {
            before {
                try {
                    val targetKey = args.lastOrNull { FStatusWpp.FStatusKey.TYPE.isInstance(it) }
                        ?: return@before
                    captureStatus(FStatusWpp.FStatusKey(targetKey))
                } catch (t: Throwable) {
                    YukiLog.log(t)
                }
            }
        }
    }

    /** Runs on the revoke thread, before WhatsApp removes the status. Only cheap work here. */
    private fun captureStatus(statusKey: FStatusWpp.FStatusKey) {
        if (statusKey.isFromMe) return
        val messageId = statusKey.messageID
        if (messageId.isEmpty() || !handledMessageIds.add(messageId)) return

        val deletedAt = System.currentTimeMillis()
        val fStatus = statusKey.fStatus
        val fMessage = fStatus?.fMessage

        val senderJid = statusKey.senderJid
        val number = senderJid.phoneRawString?.substringBefore('@').orEmpty()
        var contactName = runCatching { WppCore.getContactName(senderJid) }.getOrDefault("")
        if (contactName.isBlank() || contactName == "Whatsapp Contact") {
            contactName = number.ifEmpty { "Unknown" }
        }

        val postedAt = fMessage?.timeStamp?.takeIf { it > 0 } ?: 0L
        val caption = runCatching { fMessage?.messageStr }.getOrNull()
        val isMedia = fStatus?.isMediaFile ?: false

        // Take a private copy right now: WhatsApp may delete the original as soon as we return.
        var tempCopy: File? = null
        var extension = ""
        if (isMedia) {
            val source = runCatching { fStatus?.getMediaFile() }.getOrNull()
            if (source != null && source.isFile && source.length() > 0) {
                extension = source.extension
                val dir = File(Utils.application.cacheDir, "wae_deleted_status").apply { mkdirs() }
                tempCopy = File(dir, "$messageId.${extension.ifEmpty { "bin" }}")
                runCatching { source.copyTo(tempCopy, overwrite = true) }
                    .onFailure { YukiLog.log(it); tempCopy = null }
            }
        }

        val hasMedia = tempCopy != null
        if (!hasMedia && caption.isNullOrBlank()) {
            // Nothing to keep (media was never downloaded and there is no text).
            handledMessageIds.remove(messageId)
            return
        }

        val finalTemp = tempCopy
        Utils.executor.execute {
            try {
                export(
                    messageId, contactName, number, postedAt, deletedAt,
                    caption, isMedia, extension, finalTemp
                )
            } catch (t: Throwable) {
                YukiLog.log(t)
            } finally {
                finalTemp?.delete()
            }
        }
    }

    private fun export(
        messageId: String,
        contactName: String,
        number: String,
        postedAt: Long,
        deletedAt: Long,
        caption: String?,
        isMedia: Boolean,
        extension: String,
        mediaCopy: File?
    ) {
        val destination = Utils.getDestination(FOLDER_NAME)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault())
        val baseName = buildString {
            append(Utils.toValidFileName(contactName).trim())
            if (number.isNotEmpty() && number != contactName) append('_').append(number)
            if (postedAt > 0) append("_posted-").append(stamp.format(Date(postedAt)))
            append("_deleted-").append(stamp.format(Date(deletedAt)))
        }

        var mediaSaved = false
        if (mediaCopy != null) {
            val error = Utils.copyFile(mediaCopy, destination, "$baseName.$extension")
            mediaSaved = error.isNullOrEmpty()
            if (!mediaSaved) YukiLog.log("DeletedStatusSaver: media copy failed: $error")
        }

        val details = JSONObject().apply {
            put("contact_name", contactName)
            put("phone_number", number)
            put("posted_at", if (postedAt > 0) Utils.getDateTimeFromMillis(postedAt) else JSONObject.NULL)
            put("posted_at_millis", if (postedAt > 0) postedAt else JSONObject.NULL)
            put("deleted_at", Utils.getDateTimeFromMillis(deletedAt))
            put("deleted_at_millis", deletedAt)
            put("type", if (isMedia) "media" else "text")
            put("caption_or_text", caption ?: JSONObject.NULL)
            put("media_file", if (mediaSaved) "$baseName.$extension" else JSONObject.NULL)
            put("message_id", messageId)
        }
        val json = ByteArrayInputStream(details.toString(2).toByteArray(Charsets.UTF_8))
        Utils.copyFile(json, destination, "$baseName.json")

        Utils.showToast("Deleted status from $contactName saved", android.widget.Toast.LENGTH_SHORT)
    }

    override fun getPluginName(): String = "Deleted Status Saver"

    companion object {
        private const val FOLDER_NAME = "Deleted Status"
    }
}
