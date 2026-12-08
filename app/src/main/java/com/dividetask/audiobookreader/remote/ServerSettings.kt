package com.dividetask.audiobookreader.remote

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

enum class BackupFrequency(val label: String, val days: Long) {
    DAILY("Day", 1), WEEKLY("Week", 7), MONTHLY("Month", 30)
}

/** Sync storage (SFTP server or S3 bucket) and backup preferences, encrypted at rest. */
@Singleton
class ServerSettings @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs: SharedPreferences = createPrefs()

    private fun createPrefs(): SharedPreferences {
        fun create(): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                "server_settings",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
        return try {
            create()
        } catch (e: Exception) {
            Log.e("ServerSettings", "EncryptedSharedPreferences failed, clearing and retrying", e)
            try {
                File(context.filesDir.parent, "shared_prefs/server_settings.xml").delete()
                create()
            } catch (e2: Exception) {
                Log.e("ServerSettings", "Fallback to plain SharedPreferences", e2)
                context.getSharedPreferences("server_settings_plain", Context.MODE_PRIVATE)
            }
        }
    }

    private fun str(key: String, def: String) = try { prefs.getString(key, def) ?: def } catch (_: Exception) { def }
    private fun putStr(key: String, value: String) { try { prefs.edit().putString(key, value).apply() } catch (_: Exception) {} }

    var host: String
        get() = str("host", "")
        set(value) = putStr("host", value)

    var port: Int
        get() = try { prefs.getInt("port", 22) } catch (_: Exception) { 22 }
        set(value) { try { prefs.edit().putInt("port", value).apply() } catch (_: Exception) {} }

    var username: String
        get() = str("username", "")
        set(value) = putStr("username", value)

    var password: String
        get() = str("password", "")
        set(value) = putStr("password", value)

    var folder: String
        get() = str("folder", "Audiobooks")
        set(value) = putStr("folder", value)

    var backupEnabled: Boolean
        get() = try { prefs.getBoolean("backup_enabled", false) } catch (_: Exception) { false }
        set(value) { try { prefs.edit().putBoolean("backup_enabled", value).apply() } catch (_: Exception) {} }

    var frequency: BackupFrequency
        get() = BackupFrequency.entries.find { it.name == str("frequency", "") } ?: BackupFrequency.DAILY
        set(value) = putStr("frequency", value.name)

    /** Trusted host key, stored as "host:port keyBase64" (trust on first use). */
    var hostKey: String
        get() = str("host_key", "")
        set(value) = putStr("host_key", value)

    var lastRunAt: Long
        get() = try { prefs.getLong("last_run_at", 0) } catch (_: Exception) { 0 }
        set(value) { try { prefs.edit().putLong("last_run_at", value).apply() } catch (_: Exception) {} }

    var lastRunMessage: String
        get() = str("last_run_message", "")
        set(value) = putStr("last_run_message", value)

    /** Failure count per ASIN, so a book that keeps failing doesn't block the rest. */
    var failures: Map<String, Int>
        get() = str("failures", "").split(";").filter { it.contains("=") }.associate {
            it.substringBefore("=") to (it.substringAfter("=").toIntOrNull() ?: 0)
        }
        set(value) = putStr("failures", value.entries.joinToString(";") { "${it.key}=${it.value}" })

    var storageKind: StorageKind
        get() = StorageKind.entries.find { it.name == str("storage_kind", "") } ?: StorageKind.SFTP
        set(value) = putStr("storage_kind", value.name)

    var s3Endpoint: String
        get() = str("s3_endpoint", "")
        set(value) = putStr("s3_endpoint", value)

    /** Blank = work it out from the endpoint. */
    var s3Region: String
        get() = str("s3_region", "")
        set(value) = putStr("s3_region", value)

    var s3AccessKey: String
        get() = str("s3_access_key", "")
        set(value) = putStr("s3_access_key", value)

    var s3SecretKey: String
        get() = str("s3_secret_key", "")
        set(value) = putStr("s3_secret_key", value)

    var s3Bucket: String
        get() = str("s3_bucket", "")
        set(value) = putStr("s3_bucket", value)

    /** Unfinished multipart uploads, so an interrupted upload can continue: object key → upload ID. */
    fun s3UploadId(key: String): String? = s3Uploads()[key]

    fun setS3UploadId(key: String, uploadId: String?) {
        val all = s3Uploads().toMutableMap()
        if (uploadId == null) all.remove(key) else all[key] = uploadId
        putStr("s3_uploads", all.entries.joinToString("\n") { "${it.key}\t${it.value}" })
    }

    private fun s3Uploads(): Map<String, String> = str("s3_uploads", "").split("\n")
        .filter { it.contains('\t') }.associate { it.substringBefore('\t') to it.substringAfter('\t') }

    /** Audible books the scheduled backup downloads per day; 0 = no limit. */
    var audiblePerDay: Int
        get() = try { prefs.getInt("audible_per_day", 5) } catch (_: Exception) { 5 }
        set(value) { try { prefs.edit().putInt("audible_per_day", value).apply() } catch (_: Exception) {} }

    /** Libro.fm books the scheduled backup downloads per day; 0 = no limit. */
    var libroPerDay: Int
        get() = try { prefs.getInt("libro_per_day", 0) } catch (_: Exception) { 0 }
        set(value) { try { prefs.edit().putInt("libro_per_day", value).apply() } catch (_: Exception) {} }

    private fun today() = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

    /** Books of [kind] ("audible", "libro") backed up today. */
    fun doneToday(kind: String): Int {
        val saved = str("done_$kind", "")
        return if (saved.substringBefore('|') == today()) saved.substringAfter('|').toIntOrNull() ?: 0 else 0
    }

    fun countDone(kind: String) = putStr("done_$kind", "${today()}|${doneToday(kind) + 1}")

    /** How many more books of [kind] today's limit allows ([Int.MAX_VALUE] with no limit). */
    fun remainingToday(kind: String): Int {
        val perDay = if (kind == "libro") libroPerDay else audiblePerDay
        return if (perDay <= 0) Int.MAX_VALUE else (perDay - doneToday(kind)).coerceAtLeast(0)
    }

    /** Audible books Audible only offers in parts: the scheduled backup leaves them to the website screen. */
    var websitePartsAsins: Set<String>
        get() = str("website_parts_asins", "").split("\n").filter { it.isNotBlank() }.toSet()
        set(value) = putStr("website_parts_asins", value.joinToString("\n"))

    /** When Audible's download limit stops the backup, ask the user to back up through the Audible website. */
    var websiteBackup: Boolean
        get() = try { prefs.getBoolean("website_backup", false) } catch (_: Exception) { false }
        set(value) { try { prefs.edit().putBoolean("website_backup", value).apply() } catch (_: Exception) {} }

    /** The Audible website refused a download: no website backups before this time (ms). */
    var websiteBlockedUntil: Long
        get() = try { prefs.getLong("website_blocked_until", 0L) } catch (_: Exception) { 0L }
        set(value) { try { prefs.edit().putLong("website_blocked_until", value).apply() } catch (_: Exception) {} }

    /** Why the website was paused, for Settings. */
    var websiteBlockedReason: String
        get() = str("website_blocked_reason", "")
        set(value) = putStr("website_blocked_reason", value)

    /** ASINs downloaded from the website only to back them up: the phone copy is deleted once uploaded. */
    var websiteBackupAsins: Set<String>
        get() = str("website_backup_asins", "").split("\n").filter { it.isNotBlank() }.toSet()
        set(value) = putStr("website_backup_asins", value.joinToString("\n"))

    /** Why the storage refuses uploads (e.g. full); "" while it takes them. Uploads and new backups stop meanwhile. */
    var uploadsRefusedReason: String
        get() = str("uploads_refused", "")
        set(value) = putStr("uploads_refused", value)

    val uploadsPaused: Boolean get() = uploadsRefusedReason.isNotEmpty()

    /** True when [rel] (relative to the folder) has an S3 upload this phone can continue. */
    fun hasUnfinishedUpload(rel: String): Boolean {
        val prefix = folder.trim().trim('/')
        return s3UploadId(if (prefix.isEmpty()) rel else "$prefix/$rel") != null
    }

    /** Upload IDs of unfinished uploads the user chose to keep, so they aren't offered again. */
    var keptUploads: Set<String>
        get() = str("kept_uploads", "").split("\n").filter { it.isNotBlank() }.toSet()
        set(value) = putStr("kept_uploads", value.joinToString("\n"))

    /** Upload/download only on WiFi (or other unmetered networks). */
    var syncWifiOnly: Boolean
        get() = try { prefs.getBoolean("sync_wifi_only", true) } catch (_: Exception) { true }
        set(value) { try { prefs.edit().putBoolean("sync_wifi_only", value).apply() } catch (_: Exception) {} }

    val sftpConfigured: Boolean
        get() = host.isNotBlank() && username.isNotBlank()

    val s3Configured: Boolean
        get() = s3Endpoint.isNotBlank() && s3AccessKey.isNotBlank() && s3SecretKey.isNotBlank() && s3Bucket.isNotBlank()

    val isConfigured: Boolean
        get() = when (storageKind) {
            StorageKind.SFTP -> sftpConfigured
            StorageKind.S3 -> s3Configured
        }
}

/**
 * Parsed form of whatever the user typed as the server address. Accepts a bare
 * hostname or IP ("nas.local", "203.0.113.5", "fe80::1"), host:port, or a URL
 * such as "sftp://user@example.com:2222/books". Any part not present is null.
 */
data class ServerAddress(val host: String, val port: Int?, val user: String?, val path: String?) {
    companion object {
        fun parse(input: String): ServerAddress? {
            var s = input.trim()
            if (s.isEmpty()) return null
            if (s.contains("://")) s = s.substringAfter("://")

            var path: String? = null
            val slash = s.indexOf('/')
            if (slash >= 0) {
                path = s.substring(slash).let { p ->
                    if (p.startsWith("/~/")) p.removePrefix("/~/") else p
                }.trimEnd('/').ifBlank { null }
                s = s.substring(0, slash)
            }

            var user: String? = null
            val at = s.lastIndexOf('@')
            if (at >= 0) {
                user = s.substring(0, at).substringBefore(':').ifBlank { null }
                s = s.substring(at + 1)
            }

            var port: Int? = null
            if (s.startsWith("[")) {
                val end = s.indexOf(']')
                if (end < 0) return null
                val rest = s.substring(end + 1)
                if (rest.startsWith(":")) port = rest.drop(1).toIntOrNull()
                s = s.substring(1, end)
            } else if (s.count { it == ':' } == 1) {
                port = s.substringAfter(':').toIntOrNull()
                s = s.substringBefore(':')
            }
            // More than one ':' without brackets is a bare IPv6 address

            if (s.isBlank()) return null
            return ServerAddress(s, port?.takeIf { it in 1..65535 }, user, path)
        }
    }
}
