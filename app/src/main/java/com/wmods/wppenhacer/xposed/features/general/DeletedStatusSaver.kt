package com.wmods.wppenhacer.xposed.features.general

import android.content.SharedPreferences
import android.widget.Toast
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.components.FStatusWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.YukiLog
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs when an uploader deletes (revokes) a status. Expired statuses never reach this hook, so
 * this is exactly the "deleted manually" case.
 *
 *  - Contacts on the "always keep" list were already saved on arrival by [StatusAutoSaver]; here
 *    we only add a small `.deleted.json` marker next to the saved copy.
 *  - For everyone else the status is exported to `Download/WhatsApp/Deleted Status/<Contact>/`,
 *    using the file WhatsApp still has, or the copy cached by [StatusAutoSaver].
 *
 * The hook only observes the revoke event; it never changes its result.
 */
class DeletedStatusSaver(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    private val handledMessageIds = ConcurrentHashMap.newKeySet<String>()

    @Throws(Throwable::class)
    override fun doHook() {
        if (!xprefs.getBoolean("deleted_status_saver", false) &&
            !xprefs.getBoolean("status_auto_download", false)
        ) return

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

        // Always-keep contact: already saved on arrival, just note when it was deleted.
        val kept = StatusStore.keptLocation(messageId)
        if (kept != null) {
            val (folder, base) = kept
            Utils.executor.execute {
                try {
                    val contact = StatusStore.contactInfo(statusKey.senderJid)
                    val json = StatusStore.detailsJson(
                        contact, 0L, deletedAt, null, false, null, messageId
                    )
                    StatusStore.writeJson(Utils.getDestination(folder), "$base.deleted.json", json)
                    Utils.showToast("${contact.name} deleted a saved status (copy kept)", Toast.LENGTH_SHORT)
                } catch (t: Throwable) {
                    YukiLog.log(t)
                }
            }
            return
        }

        if (!xprefs.getBoolean("deleted_status_saver", false)) return

        val fStatus = statusKey.fStatus
        val fMessage = fStatus?.fMessage
        val stashed = StatusStore.stashGet(messageId)

        val contact = stashed?.contact?.takeIf { it.name.isNotBlank() }
            ?: StatusStore.contactInfo(statusKey.senderJid)
        val postedAt = fMessage?.timeStamp?.takeIf { it > 0 } ?: stashed?.postedAt ?: 0L
        val caption = runCatching { fMessage?.messageStr }.getOrNull() ?: stashed?.caption
        val isMedia = fStatus?.isMediaFile ?: stashed?.isMedia ?: false

        // Take a private copy right now: WhatsApp may delete the original as soon as we return.
        val waFile: File? = if (isMedia) {
            runCatching { fStatus?.getMediaFile() }.getOrNull()
                ?.takeIf { it.isFile && it.length() > 0 }
        } else null
        val source: File? = waFile ?: if (isMedia) stashed?.media else null
        val extension = if (waFile != null) waFile.extension else stashed?.extension.orEmpty()

        val mediaCopy: File? = copyToCache(source, messageId, extension)

        // Nothing left to keep: media was never downloaded and there is no text.
        if (mediaCopy == null && caption.isNullOrBlank()) {
            handledMessageIds.remove(messageId)
            StatusStore.stashRemove(messageId)
            return
        }

        StatusStore.stashRemove(messageId)
        StatusStore.markHandled(messageId)

        Utils.executor.execute {
            try {
                val base = StatusStore.baseName(contact, postedAt, deletedAt)
                val details = StatusStore.detailsJson(
                    contact, postedAt, deletedAt, caption, isMedia, null, messageId
                )
                StatusStore.export(
                    StatusStore.contactFolder(StatusStore.DELETED_ROOT, contact),
                    base,
                    extension.ifEmpty { "bin" },
                    mediaCopy,
                    details
                )
                Utils.showToast("Deleted status from ${contact.name} saved", Toast.LENGTH_SHORT)
            } catch (t: Throwable) {
                YukiLog.log(t)
            } finally {
                mediaCopy?.delete()
            }
        }
    }

    private fun copyToCache(source: File?, messageId: String, extension: String): File? {
        if (source == null) return null
        return try {
            val dir = File(Utils.application.cacheDir, "wae_deleted_status").apply { mkdirs() }
            val target = File(dir, "$messageId.${extension.ifEmpty { "bin" }}")
            source.copyTo(target, overwrite = true)
            target
        } catch (t: Throwable) {
            YukiLog.log(t)
            null
        }
    }

    override fun getPluginName(): String = "Deleted Status Saver"
}
