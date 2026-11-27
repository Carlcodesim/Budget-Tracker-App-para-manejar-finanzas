package com.example.data.recovery

import android.content.Context
import com.example.data.local.AppDatabase
import com.example.presentation.common.util.BackupManager
import com.example.presentation.common.util.BackupRoundTripVerifier
import java.io.File
import java.security.MessageDigest
import java.io.FileOutputStream
import java.util.Properties
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * First phase of JSON recovery. It imports into a fresh private Room database
 * while the authorized live Room singleton remains open and usable.
 *
 * This phase performs only a record round-trip comparison. It does not validate
 * SQLite recovery state, run the financial auditor, persist authorization, or
 * change DatabaseAccessGate. Those operations belong to a later cold-start phase.
 */
object JsonRestoreStagingCoordinator {

    sealed interface Result {
        data class Staged(
            val stagingId: String,
            val recordsVerified: Long,
            val databaseSha256: String
        ) : Result

        data class Blocked(
            val reasonCode: String,
            val message: String
        ) : Result
    }

    private val mutex = Mutex()

    suspend fun stage(context: Context, jsonString: String): Result = mutex.withLock {
        val appContext = context.applicationContext
        var stagedDatabase: AppDatabase? = null
        var workspace: File? = null
        var keepWorkspace = false

        try {
            // Staging is specifically intended to coexist with the live Room instance.
            if (!DatabaseAccessGate.isNormalAccessAllowed() || !AppDatabase.hasInstance()) {
                return@withLock Result.Blocked(
                    "LIVE_DATABASE_NOT_ACTIVE",
                    "La preparación en paralelo requiere que la base actual esté abierta y autorizada."
                )
            }

            val stagingId = UUID.randomUUID().toString()
            val directory = File(appContext.filesDir, "recovery/bootstrap/$stagingId")
            val databaseFile = File(directory, "database.sqlite")
            workspace = directory

            val staged = AppDatabase.openFreshDatabaseForIsolatedStaging(appContext, databaseFile)
                ?: return@withLock Result.Blocked(
                    "JSON_STAGING_WORKSPACE_FAILED",
                    "No se pudo crear una base temporal privada. La base activa no fue modificada."
                )
            stagedDatabase = staged

            BackupManager.importBackupFromJson(
                context = appContext,
                db = staged,
                jsonString = jsonString,
                applyAppPreferences = false,
                allowConcurrentIsolatedStaging = true
            )

            val exported = BackupManager.exportFullBackupJson(
                appContext,
                staged,
                updateLastBackupTimestamp = false
            )
            val roundTrip = BackupRoundTripVerifier.verify(jsonString, exported)
            if (!roundTrip.isExact) {
                return@withLock Result.Blocked(
                    "JSON_STAGING_ROUND_TRIP_MISMATCH",
                    "La copia temporal no conservó exactamente todos los registros. No se autorizó."
                )
            }

            staged.close()
            stagedDatabase = null

            val canonicalRoot = File(appContext.filesDir, "recovery/bootstrap").canonicalFile
            val canonicalWorkspace = directory.canonicalFile
            val canonicalDatabase = databaseFile.canonicalFile
            if (java.nio.file.Files.isSymbolicLink(directory.toPath()) ||
                java.nio.file.Files.isSymbolicLink(databaseFile.toPath()) ||
                !canonicalWorkspace.path.startsWith(canonicalRoot.path + File.separator) ||
                !canonicalWorkspace.name.matches(Regex("^[0-9a-fA-F-]{36}$")) ||
                canonicalDatabase.parentFile != canonicalWorkspace ||
                canonicalDatabase.name != "database.sqlite" ||
                !canonicalDatabase.isFile ||
                canonicalDatabase.length() <= 0L
            ) {
                return@withLock Result.Blocked(
                    "JSON_STAGING_PATH_INVALID",
                    "La copia temporal no quedó en una ubicación privada válida."
                )
            }

            val digest = sha256(canonicalDatabase)
            val manifest = Properties().apply {
                setProperty("format", "INSERC_JSON_STAGING_MANIFEST_1")
                setProperty("staging_id", stagingId)
                setProperty("database_sha256", digest)
                setProperty("records_verified", roundTrip.actualRecordCount.toString())
                setProperty("round_trip_verified", "true")
            }
            val manifestFile = File(canonicalWorkspace, "staging-manifest.properties")
            val temporaryManifest = File(canonicalWorkspace, "staging-manifest.properties.tmp")
            FileOutputStream(temporaryManifest).use { output ->
                manifest.store(output, "Verified isolated JSON restore staging")
                output.fd.sync()
            }
            if (!temporaryManifest.renameTo(manifestFile) || !manifestFile.isFile) {
                return@withLock Result.Blocked(
                    "JSON_STAGING_MANIFEST_WRITE_FAILED",
                    "No se pudo guardar la evidencia de preparación. No se conservará la copia temporal."
                )
            }
            keepWorkspace = true
            Result.Staged(
                stagingId = stagingId,
                recordsVerified = roundTrip.actualRecordCount.toLong(),
                databaseSha256 = digest
            )
        } catch (_: Exception) {
            Result.Blocked(
                "JSON_STAGING_FAILED_CLOSED",
                "No se pudo preparar el respaldo. La base activa y sus preferencias permanecen sin cambios."
            )
        } finally {
            stagedDatabase?.close()
            if (!keepWorkspace) workspace?.deleteRecursively()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
