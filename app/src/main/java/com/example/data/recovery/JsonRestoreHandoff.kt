package com.example.data.recovery

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.Properties

/**
 * Durable, non-authorizing handoff from the live Settings screen to the next
 * cold start. It stores only a random staging ID; the manifest and database
 * are revalidated before any authorization can be offered.
 */
object JsonRestoreHandoff {
    private const val FILE_NAME = "pending-json-restore.properties"
    private const val FORMAT = "INSERC_JSON_RESTORE_HANDOFF_1"

    @Synchronized
    fun save(context: Context, stagingId: String): Boolean {
        if (!isValidId(stagingId)) return false
        return try {
            val root = context.applicationContext.noBackupFilesDir
            if (java.nio.file.Files.isSymbolicLink(root.toPath()) || !root.isDirectory) return false
            val target = File(root, FILE_NAME)
            val temporary = File(root, "$FILE_NAME.tmp")
            if (java.nio.file.Files.isSymbolicLink(target.toPath()) ||
                java.nio.file.Files.isSymbolicLink(temporary.toPath())) return false
            val properties = Properties().apply {
                setProperty("format", FORMAT)
                setProperty("staging_id", stagingId)
            }
            FileOutputStream(temporary).use { output ->
                properties.store(output, "Pending isolated JSON restore; no authorization implied")
                output.fd.sync()
            }
            try {
                java.nio.file.Files.move(
                    temporary.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                if (!temporary.renameTo(target)) return false
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun read(context: Context): String? {
        return try {
            val root = context.applicationContext.noBackupFilesDir
            val target = File(root, FILE_NAME)
            if (java.nio.file.Files.isSymbolicLink(root.toPath()) ||
                java.nio.file.Files.isSymbolicLink(target.toPath()) ||
                !target.isFile || !target.canRead()) return null
            val properties = Properties().apply { target.inputStream().use(::load) }
            if (properties.getProperty("format") != FORMAT) return null
            properties.getProperty("staging_id")?.takeIf(::isValidId)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun clear(context: Context): Boolean {
        return try {
            val target = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
            if (java.nio.file.Files.isSymbolicLink(target.toPath())) return false
            !target.exists() || target.delete()
        } catch (_: Exception) {
            false
        }
    }

    private fun isValidId(value: String): Boolean =
        value.matches(Regex("^[0-9a-fA-F-]{36}$"))
}
