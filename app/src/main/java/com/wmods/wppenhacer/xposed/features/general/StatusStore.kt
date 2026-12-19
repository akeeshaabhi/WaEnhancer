package com.wmods.wppenhacer.xposed.features.general

import android.content.Context
import android.content.SharedPreferences
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.YukiLog
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared storage helpers for the status features.
 *
 * Two places are used:
 *  - the *stash*: a private, temporary cache (inside WhatsApp's own data folder) holding the
 *    statuses of contacts that are NOT on the "always keep" list. Entries are thrown away after
 *    ~26 h (statuses expire after 24 h) and are only exported if the uploader deletes the status
 *    manually.
 *  - the *saved* folder: `Download/WhatsApp/Saved Status/<Contact>/`, holding statuses of the
 *    "always keep" contacts permanently.
 */
object StatusStore {

    const val SAVED_ROOT = "Saved Status"
    const val DELETED_ROOT = "Deleted Status"

    private const val PREFS = "wae_status_store"
    private const val HANDLED_PREFIX = "h_"
    private const val STASH_MAX_AGE_MS = 26L * 60 * 60 * 1000

    private val prefs: SharedPreferences
        get() = Utils.application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- contacts

    class ContactInfo(val name: String, val number: String)

    fun contactInfo(userJid: FMessageWpp.UserJid): ContactInfo {
        val number = userJid.phoneRawString?.substringBefore('@').orEmpty()
        var name = runCatching { WppCore.getContactName(userJid) }.getOrDefault("")
        if (name.isBlank() || name == "Whatsapp Contact") name = number.ifEmpty { "Unknown" }
        return ContactInfo(name, number)
    }

    /**
     * True if the contact is on the "always keep" list: either picked in the module settings or
     * typed in as phone numbers (digits only, country code included, separated by commas).
     */
    fun isKeepContact(xprefs: SharedPreferences, userJid: FMessageWpp.UserJid): Boolean {
        val jids = setOfNotNull(userJid.phoneRawString, userJid.userRawString)

        val raw = xprefs.getString("status_keep_contacts", "[]").orEmpty()
        if (raw.length >= 3) {
            val selected = raw.substring(1, raw.length - 1).split(",").map { it.trim() }
            if (selected.any { it.isNotEmpty() && it in jids }) return true
        }

        val typed = xprefs.getString("status_keep_numbers", "").orEmpty()
            .split(",", ";", "\n", " ")
            .map { it.filter(Char::isDigit) }
            .filter { it.length >= 5 }
        if (typed.isNotEmpty()) {
            val digits = jids.map { it.substringBefore('@').substringBefore(':').filter(Char::isDigit) }
            if (typed.any { number -> digits.any { it == number } }) return true
        }
        return false
    }

    // ---------------------------------------------------------------- names

    private fun stamp(time: Long): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date(time))

    fun baseName(contact: ContactInfo, postedAt: Long, deletedAt: Long? = null): String =
        buildString {
            append(Utils.toValidFileName(contact.name).trim())
            if (contact.number.isNotEmpty() && contact.number != contact.name) {
                append('_').append(contact.number)
            }
            if (postedAt > 0) append("_posted-").append(stamp(postedAt))
            if (deletedAt != null) append("_deleted-").append(stamp(deletedAt))
        }

    fun contactFolder(root: String, contact: ContactInfo): String =
        "$root/${Utils.toValidFileName(contact.name).trim().ifEmpty { contact.number }}"

    fun detailsJson(
        contact: ContactInfo,
        postedAt: Long,
        deletedAt: Long?,
        caption: String?,
        isMedia: Boolean,
        mediaFileName: String?,
        messageId: String
    ): JSONObject = JSONObject().apply {
        put("contact_name", contact.name)
        put("phone_number", contact.number)
        put("posted_at", if (postedAt > 0) Utils.getDateTimeFromMillis(postedAt) else JSONObject.NULL)
        put("posted_at_millis", if (postedAt > 0) postedAt else JSONObject.NULL)
        put("deleted_at", if (deletedAt != null) Utils.getDateTimeFromMillis(deletedAt) else JSONObject.NULL)
        put("deleted_at_millis", deletedAt ?: JSONObject.NULL)
        put("type", if (isMedia) "media" else "text")
        put("caption_or_text", caption ?: JSONObject.NULL)
        put("media_file", mediaFileName ?: JSONObject.NULL)
        put("message_id", messageId)
    }

    // ---------------------------------------------------------------- export

    /**
     * Writes [media] (if any) as `<base>.<ext>` plus `<base>.json` into [folder] under the
     * user's download directory. Returns false if the media could not be written.
     */
    fun export(folder: String, base: String, ext: String, media: File?, details: JSONObject): Boolean {
        val destination = Utils.getDestination(folder)
        var mediaSaved = media == null
        if (media != null) {
            val error = Utils.copyFile(media, destination, "$base.$ext")
            mediaSaved = error.isNullOrEmpty()
            if (!mediaSaved) YukiLog.log("StatusStore: media copy failed: $error")
        }
        if (media != null) {
            details.put("media_file", if (mediaSaved) "$base.$ext" else JSONObject.NULL)
        }
        writeJson(destination, "$base.json", details)
        return mediaSaved
    }

    fun writeJson(destination: String, name: String, json: JSONObject) {
        val stream = ByteArrayInputStream(json.toString(2).toByteArray(Charsets.UTF_8))
        Utils.copyFile(stream, destination, name)
    }

    // ---------------------------------------------------------------- bookkeeping

    /** Status of an "always keep" contact that has been saved permanently. */
    fun keptLocation(messageId: String): Pair<String, String>? {
        val value = prefs.getString(messageId, null) ?: return null
        val sep = value.indexOf('|')
        if (sep < 0) return null
        return value.substring(0, sep) to value.substring(sep + 1)
    }

    fun markKept(messageId: String, folder: String, base: String) {
        prefs.edit().putString(messageId, "$folder|$base").apply()
    }

    /** Status that was already exported after a manual delete: never stash it again. */
    fun markHandled(messageId: String) {
        prefs.edit().putBoolean(HANDLED_PREFIX + messageId, true).apply()
    }

    fun isDone(messageId: String): Boolean =
        prefs.contains(messageId) || prefs.contains(HANDLED_PREFIX + messageId) || hasStash(messageId)

    // ---------------------------------------------------------------- stash

    class Stashed(
        val contact: ContactInfo,
        val postedAt: Long,
        val caption: String?,
        val isMedia: Boolean,
        val extension: String,
        val media: File?
    )

    private fun stashDir(): File =
        File(Utils.application.filesDir, "wae_status_stash").apply { mkdirs() }

    private fun safeId(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_")

    fun hasStash(messageId: String): Boolean = File(stashDir(), "${safeId(messageId)}.json").isFile

    fun stashPut(
        messageId: String,
        contact: ContactInfo,
        postedAt: Long,
        caption: String?,
        isMedia: Boolean,
        extension: String,
        media: File?
    ) {
        val dir = stashDir()
        val id = safeId(messageId)
        if (media != null) media.copyTo(File(dir, "$id.media"), overwrite = true)
        val json = JSONObject().apply {
            put("name", contact.name)
            put("number", contact.number)
            put("posted_at", postedAt)
            put("caption", caption ?: JSONObject.NULL)
            put("is_media", isMedia)
            put("ext", extension)
        }
        File(dir, "$id.json").writeText(json.toString())
    }

    fun stashGet(messageId: String): Stashed? {
        val dir = stashDir()
        val id = safeId(messageId)
        val jsonFile = File(dir, "$id.json")
        if (!jsonFile.isFile) return null
        return try {
            val json = JSONObject(jsonFile.readText())
            Stashed(
                ContactInfo(json.optString("name"), json.optString("number")),
                json.optLong("posted_at", 0L),
                if (json.isNull("caption")) null else json.optString("caption"),
                json.optBoolean("is_media", false),
                json.optString("ext"),
                File(dir, "$id.media").takeIf { it.isFile && it.length() > 0 }
            )
        } catch (e: Exception) {
            YukiLog.log(e)
            null
        }
    }

    fun stashRemove(messageId: String) {
        val dir = stashDir()
        val id = safeId(messageId)
        File(dir, "$id.json").delete()
        File(dir, "$id.media").delete()
    }

    /** Statuses expire after 24 h; drop anything older than that from the stash. */
    fun purgeStash(now: Long = System.currentTimeMillis()) {
        stashDir().listFiles()?.forEach {
            if (now - it.lastModified() > STASH_MAX_AGE_MS) it.delete()
        }
    }
}
