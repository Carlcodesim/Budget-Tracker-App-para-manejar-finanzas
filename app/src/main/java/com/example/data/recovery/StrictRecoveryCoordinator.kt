package com.example.data.recovery

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.example.data.local.AppDatabase
import com.example.presentation.common.util.BackupManager
import com.example.presentation.common.util.BackupRoundTripVerifier
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates strict recovery:
 * read-only preflight -> raw snapshot -> optional isolated v9-v13 migration
 * rehearsal -> independent SQLite/Room validation -> read-only financial audit
 * -> explicit user authorization.
 *
 * Only schema v14 and the fully registered v9-v13 migration path are eligible.
 * Unsupported, future, malformed or inconsistent evidence stays quarantined.
 * No migration ever runs against the original or raw evidence snapshot.
 */
object StrictRecoveryCoordinator {

    private const val CURRENT_SCHEMA_VERSION = 14
    private const val VALIDATION_FORMAT = "INSERC_SQLITE_VALIDATION_REPORT_1"
    private const val FINANCIAL_REPORT_FORMAT = "INSERC_FINANCIAL_CONSISTENCY_REPORT_1"
    private const val VALIDATION_REPORT_NAME = "validation-report.properties"
    private const val DATABASE_FILE_NAME = "database.sqlite"

    private data class PendingAuthorization(
        val snapshotId: String,
        val workspace: File,
        val databaseFile: File,
        val validationReport: File,
        val financialReport: File,
        val databaseSha256: String,
        val roomIdentityHash: String,
        val sourceDatabaseFile: File,
        val wasPreviouslyAuthorized: Boolean,
        val restoredBackupJson: String? = null
    )

    @Volatile
    private var pendingAuthorization: PendingAuthorization? = null

    private val jsonRestoreMutex = Mutex()

    sealed interface PreparationResult {
        data class ReadyForAuthorization(
            val snapshotId: String,
            val recordsExamined: Long
        ) : PreparationResult

        data class ManualReviewRequired(
            val snapshotId: String,
            val issueCount: Int,
            val sampleFindings: List<String>
        ) : PreparationResult

        data class Blocked(
            val reasonCode: String,
            val message: String
        ) : PreparationResult
    }

    sealed interface AuthorizationResult {
        data class Authorized(val databaseFile: File, val preferencesApplied: Boolean = true) : AuthorizationResult
        data class Rejected(val reasonCode: String) : AuthorizationResult
    }

    @Synchronized
    fun prepare(context: Context): PreparationResult {
        pendingAuthorization = null
        val appContext = context.applicationContext

        if (DatabaseAccessGate.isNormalAccessAllowed() || AppDatabase.hasInstance()) {
            return PreparationResult.Blocked(
                "ROOM_NOT_QUIESCED",
                "Cierra y libera cualquier instancia de Room antes de iniciar otra evaluación."
            )
        }

        return try {
            val source = ActiveDatabaseCopyRegistry.sourceForNextValidation(appContext)
            var sourceFile = when (source) {
                is ActiveDatabaseCopyRegistry.Source.LegacyOriginal -> source.file
                is ActiveDatabaseCopyRegistry.Source.PreviouslyActivatedCopy -> source.file
                is ActiveDatabaseCopyRegistry.Source.Rejected -> return PreparationResult.Blocked(
                    source.reasonCode,
                    "No se pudo identificar de forma segura la última base activa. No se usará una copia anterior."
                )
            }

            var preflight = DatabasePreflightInspector.inspect(sourceFile)
            var isFreshBootstrap = false
            if (source is ActiveDatabaseCopyRegistry.Source.LegacyOriginal &&
                preflight.condition == DatabaseCondition.ABSENT
            ) {
                val bootstrapId = UUID.randomUUID().toString()
                val bootstrapDirectory = File(appContext.filesDir, "recovery/bootstrap/$bootstrapId")
                val bootstrapDatabase = File(bootstrapDirectory, "database.sqlite")
                if (!AppDatabase.createFreshDatabaseForRecovery(appContext, bootstrapDatabase)) {
                    return PreparationResult.Blocked(
                        "FRESH_DATABASE_BOOTSTRAP_FAILED",
                        "No se pudo crear una base nueva en el espacio aislado. La ruta original permanece sin crear."
                    )
                }
                sourceFile = bootstrapDatabase
                isFreshBootstrap = true
                preflight = DatabasePreflightInspector.inspect(sourceFile)
            }
            val hasSupportedV14Header = preflight.schemaVersion == CURRENT_SCHEMA_VERSION &&
                (
                    preflight.condition == DatabaseCondition.HEADER_RECOGNIZED ||
                        preflight.reasonCode == "WAL_SIDECAR_REQUIRES_CONSISTENT_SNAPSHOT" ||
                        preflight.reasonCode == "ROLLBACK_JOURNAL_PRESENT"
                    )
            val requiresMigrationRehearsal = preflight.schemaVersion != null &&
                preflight.schemaVersion in 9..13 &&
                (
                    preflight.condition == DatabaseCondition.LEGACY_MIGRATION_CANDIDATE ||
                        preflight.reasonCode == "WAL_SIDECAR_REQUIRES_CONSISTENT_SNAPSHOT" ||
                        preflight.reasonCode == "ROLLBACK_JOURNAL_PRESENT"
                    )
            if (!hasSupportedV14Header && !requiresMigrationRehearsal) {
                return PreparationResult.Blocked(
                    preflight.reasonCode,
                    preflight.message
                )
            }

            val copyResult = if (isFreshBootstrap) {
                DatabaseSnapshotCopier.copyBootstrapDatabase(appContext, sourceFile)
            } else {
                DatabaseSnapshotCopier.copyDatabase(appContext, sourceFile)
            }
            val rawSnapshot = when (val copied = copyResult) {
                is SnapshotCopyResult.Created -> copied
                is SnapshotCopyResult.Rejected -> return PreparationResult.Blocked(
                    copied.reasonCode,
                    "No se pudo copiar la base original sin alterar su contenido."
                )
            }

            val validationResult = if (requiresMigrationRehearsal) {
                val rehearsal = when (
                    val result = DatabaseMigrationRehearsal.rehearse(appContext, rawSnapshot)
                ) {
                    is DatabaseMigrationRehearsal.Result.Completed -> result.migration
                    is DatabaseMigrationRehearsal.Result.Rejected -> return PreparationResult.Blocked(
                        result.reasonCode,
                        "La migración se ensayó únicamente en una copia aislada y no produjo evidencia aceptable."
                    )
                }
                DatabaseSnapshotValidator.validateMigrated(appContext, rehearsal)
            } else {
                DatabaseSnapshotValidator.validate(appContext, rawSnapshot)
            }

            val validated = when (val validation = validationResult) {
                is SnapshotValidationResult.Validated -> validation
                is SnapshotValidationResult.Rejected -> return PreparationResult.Blocked(
                    validation.reasonCode,
                    "La copia aislada no superó la validación SQLite y Room."
                )
            }

            val audited = when (
                val audit = DatabaseFinancialConsistencyAuditor.audit(appContext, validated)
            ) {
                is DatabaseFinancialConsistencyAuditor.Result.Completed -> audit
                is DatabaseFinancialConsistencyAuditor.Result.Rejected -> return PreparationResult.Blocked(
                    audit.reasonCode,
                    "No se pudo completar la auditoría financiera de solo lectura."
                )
            }

            if (!audited.databaseUnchanged ||
                audited.databaseSha256Before != audited.databaseSha256After ||
                audited.roomAuthorized
            ) {
                return PreparationResult.Blocked(
                    "AUDIT_EVIDENCE_NOT_SAFE",
                    "La auditoría no produjo evidencia inmutable y sin autorización."
                )
            }

            if (audited.issues.isNotEmpty()) {
                return PreparationResult.ManualReviewRequired(
                    snapshotId = audited.snapshotId,
                    issueCount = audited.issues.size,
                    sampleFindings = audited.issues.take(8).map {
                        "${it.severity}: ${it.code} (${it.table} #${it.rowId}) — ${it.explanation}"
                    }
                )
            }

            val databaseFile = validated.validatedDatabaseFile.canonicalFile
            val expectedWorkspace = File(appContext.filesDir, "recovery/validation").canonicalFile
            val workspace = validated.workspaceDirectory.canonicalFile
            if (!workspace.path.startsWith(expectedWorkspace.path + File.separator) ||
                databaseFile.parentFile != workspace ||
                databaseFile.name != DATABASE_FILE_NAME ||
                !databaseFile.isFile
            ) {
                return PreparationResult.Blocked(
                    "VALIDATED_COPY_PATH_INVALID",
                    "La copia validada no está en la ubicación privada esperada."
                )
            }

            pendingAuthorization = PendingAuthorization(
                snapshotId = validated.snapshotId,
                workspace = workspace,
                databaseFile = databaseFile,
                validationReport = validated.reportFile.canonicalFile,
                financialReport = audited.reportFile.canonicalFile,
                databaseSha256 = audited.databaseSha256After,
                roomIdentityHash = validated.roomIdentityHash,
                sourceDatabaseFile = sourceFile.canonicalFile,
                wasPreviouslyAuthorized = source is ActiveDatabaseCopyRegistry.Source.PreviouslyActivatedCopy &&
                    source.explicitlyAuthorized
            )

            PreparationResult.ReadyForAuthorization(
                snapshotId = validated.snapshotId,
                recordsExamined = audited.recordsExamined
            )
        } catch (_: Exception) {
            pendingAuthorization = null
            PreparationResult.Blocked(
                "RECOVERY_PREPARATION_FAILED_CLOSED",
                "La evaluación falló. El acceso a la base de datos permanece bloqueado."
            )
        }
    }

    /**
     * Imports a JSON backup into a new private Room database, verifies an exact
     * record round-trip, then validates and audits a separate snapshot.
     * This only prepares evidence; it never grants normal database access.
     */
    /**
     * Cold-start phase for a previously staged JSON restore. The caller must
     * supply the staging ID shown by the explicit restore flow. This method
     * rechecks the durable manifest and database hash, then snapshots,
     * validates and audits a separate copy. It never activates Room.
     */
    @Synchronized
    fun prepareStagedJsonRestore(context: Context, stagingId: String): PreparationResult {
        pendingAuthorization = null
        val appContext = context.applicationContext
        if (!stagingId.matches(Regex("^[0-9a-fA-F-]{36}$"))) {
            return PreparationResult.Blocked("JSON_STAGING_ID_INVALID", "El identificador de la copia temporal no es válido.")
        }
        if (DatabaseAccessGate.isNormalAccessAllowed() || AppDatabase.hasInstance()) {
            return PreparationResult.Blocked("ROOM_NOT_QUIESCED", "La evaluación requiere iniciar con Room cerrado y el acceso normal bloqueado.")
        }

        return try {
            val bootstrapRoot = File(appContext.filesDir, "recovery/bootstrap").canonicalFile
            val workspaceRaw = File(bootstrapRoot, stagingId)
            val databaseRaw = File(workspaceRaw, "database.sqlite")
            val manifestRaw = File(workspaceRaw, "staging-manifest.properties")
            if (java.nio.file.Files.isSymbolicLink(workspaceRaw.toPath()) ||
                java.nio.file.Files.isSymbolicLink(databaseRaw.toPath()) ||
                java.nio.file.Files.isSymbolicLink(manifestRaw.toPath())
            ) {
                return PreparationResult.Blocked("JSON_STAGING_SYMLINK_REJECTED", "La copia temporal contiene una ruta no permitida.")
            }

            val workspace = workspaceRaw.canonicalFile
            val databaseFile = databaseRaw.canonicalFile
            val manifestFile = manifestRaw.canonicalFile
            if (!workspace.path.startsWith(bootstrapRoot.path + File.separator) ||
                workspace.name != stagingId ||
                databaseFile.parentFile != workspace ||
                databaseFile.name != "database.sqlite" ||
                manifestFile.parentFile != workspace ||
                manifestFile.name != "staging-manifest.properties" ||
                !databaseFile.isFile || databaseFile.length() <= 0L ||
                !manifestFile.isFile
            ) {
                return PreparationResult.Blocked("JSON_STAGING_PATH_INVALID", "No se encontró una copia temporal privada y completa.")
            }

            val manifest = readProperties(manifestFile)
            val sourceHash = sha256(databaseFile)
            val recordsVerified = manifest.getProperty("records_verified")?.toLongOrNull()
            if (manifest.getProperty("format") != "INSERC_JSON_STAGING_MANIFEST_1" ||
                manifest.getProperty("staging_id") != stagingId ||
                manifest.getProperty("round_trip_verified") != "true" ||
                manifest.getProperty("database_sha256") != sourceHash ||
                recordsVerified == null ||
                recordsVerified < 0L ||
                recordsVerified != countPersistedRecords(databaseFile)
            ) {
                return PreparationResult.Blocked("JSON_STAGING_MANIFEST_INVALID", "La evidencia de preparación no coincide con la base temporal.")
            }

            val rawSnapshot = when (val copied = DatabaseSnapshotCopier.copyStagedRestoreDatabase(appContext, databaseFile)) {
                is SnapshotCopyResult.Created -> copied
                is SnapshotCopyResult.Rejected -> return PreparationResult.Blocked(
                    copied.reasonCode,
                    "No se pudo crear una copia independiente para validar el respaldo."
                )
            }
            val validated = when (val result = DatabaseSnapshotValidator.validate(appContext, rawSnapshot)) {
                is SnapshotValidationResult.Validated -> result
                is SnapshotValidationResult.Rejected -> return PreparationResult.Blocked(
                    result.reasonCode,
                    "La copia independiente no superó la validación SQLite y Room."
                )
            }
            val audited = when (val result = DatabaseFinancialConsistencyAuditor.audit(appContext, validated)) {
                is DatabaseFinancialConsistencyAuditor.Result.Completed -> result
                is DatabaseFinancialConsistencyAuditor.Result.Rejected -> return PreparationResult.Blocked(
                    result.reasonCode,
                    "No se pudo completar la auditoría financiera de solo lectura."
                )
            }
            if (!audited.databaseUnchanged ||
                audited.databaseSha256Before != audited.databaseSha256After ||
                audited.roomAuthorized
            ) {
                return PreparationResult.Blocked(
                    "JSON_RESTORE_AUDIT_EVIDENCE_NOT_SAFE",
                    "La auditoría no produjo evidencia inmutable y sin autorización."
                )
            }
            if (audited.issues.isNotEmpty()) {
                return PreparationResult.ManualReviewRequired(
                    audited.snapshotId,
                    audited.issues.size,
                    audited.issues.take(8).map { "${it.severity}: ${it.code} (${it.table} #${it.rowId}) — ${it.explanation}" }
                )
            }

            val validatedDatabase = validated.validatedDatabaseFile.canonicalFile
            val validatedWorkspace = validated.workspaceDirectory.canonicalFile
            val validationRoot = File(appContext.filesDir, "recovery/validation").canonicalFile
            if (!validatedWorkspace.path.startsWith(validationRoot.path + File.separator) ||
                validatedDatabase.parentFile != validatedWorkspace ||
                validatedDatabase.name != DATABASE_FILE_NAME ||
                !validatedDatabase.isFile
            ) {
                return PreparationResult.Blocked("JSON_RESTORE_VALIDATED_PATH_INVALID", "La copia validada no está en la ubicación privada esperada.")
            }

            pendingAuthorization = PendingAuthorization(
                snapshotId = validated.snapshotId,
                workspace = validatedWorkspace,
                databaseFile = validatedDatabase,
                validationReport = validated.reportFile.canonicalFile,
                financialReport = audited.reportFile.canonicalFile,
                databaseSha256 = audited.databaseSha256After,
                roomIdentityHash = validated.roomIdentityHash,
                sourceDatabaseFile = databaseFile,
                wasPreviouslyAuthorized = false,
                restoredBackupJson = null
            )
            PreparationResult.ReadyForAuthorization(validated.snapshotId, audited.recordsExamined)
        } catch (_: Exception) {
            pendingAuthorization = null
            PreparationResult.Blocked(
                "JSON_RESTORE_COLD_START_PREPARATION_FAILED",
                "No se pudo validar el respaldo temporal. La base activa y las preferencias actuales permanecen sin cambios."
            )
        }
    }

    suspend fun prepareJsonRestore(context: Context, jsonString: String): PreparationResult = jsonRestoreMutex.withLock {
        pendingAuthorization = null
        val appContext = context.applicationContext
        if (DatabaseAccessGate.isNormalAccessAllowed() || AppDatabase.hasInstance()) {
            return PreparationResult.Blocked("ROOM_NOT_QUIESCED", "Cierra y libera cualquier instancia de Room antes de preparar el respaldo.")
        }
        var stagedDatabase: AppDatabase? = null
        var stagedFile: File? = null
        return try {
            org.json.JSONObject(jsonString)
            val restoreId = UUID.randomUUID().toString()
            val stagedDirectory = File(appContext.filesDir, "recovery/bootstrap/$restoreId")
            val candidate = File(stagedDirectory, "database.sqlite")
            if (!AppDatabase.createFreshDatabaseForRecovery(appContext, candidate)) {
                return PreparationResult.Blocked("JSON_RESTORE_WORKSPACE_FAILED", "No se pudo crear la base temporal aislada. La base original permanece intacta.")
            }
            stagedFile = candidate.canonicalFile
            val staged = Room.databaseBuilder(appContext, AppDatabase::class.java, stagedFile.absolutePath).build()
            stagedDatabase = staged
            BackupManager.importBackupFromJson(appContext, staged, jsonString, applyAppPreferences = false)
            val stagedExport = BackupManager.exportFullBackupJson(appContext, staged, updateLastBackupTimestamp = false)
            val roundTrip = BackupRoundTripVerifier.verify(jsonString, stagedExport)
            if (!roundTrip.isExact) {
                return PreparationResult.Blocked("JSON_RESTORE_ROUND_TRIP_MISMATCH", "La copia temporal no conserva exactamente todos los registros (${roundTrip.mismatches.size} diferencias). No se autorizó.")
            }
            staged.close()
            stagedDatabase = null
            val copyResult = DatabaseSnapshotCopier.copyStagedRestoreDatabase(appContext, checkNotNull(stagedFile))
            val rawSnapshot = when (copyResult) {
                is SnapshotCopyResult.Created -> copyResult
                is SnapshotCopyResult.Rejected -> return PreparationResult.Blocked(copyResult.reasonCode, "No se pudo crear una copia verificable del respaldo temporal.")
            }
            val validated = when (val validation = DatabaseSnapshotValidator.validate(appContext, rawSnapshot)) {
                is SnapshotValidationResult.Validated -> validation
                is SnapshotValidationResult.Rejected -> return PreparationResult.Blocked(validation.reasonCode, "El respaldo importado no superó la validación SQLite y Room.")
            }
            val audited = when (val audit = DatabaseFinancialConsistencyAuditor.audit(appContext, validated)) {
                is DatabaseFinancialConsistencyAuditor.Result.Completed -> audit
                is DatabaseFinancialConsistencyAuditor.Result.Rejected -> return PreparationResult.Blocked(audit.reasonCode, "La auditoría financiera del respaldo no pudo completarse.")
            }
            if (!audited.databaseUnchanged || audited.databaseSha256Before != audited.databaseSha256After || audited.roomAuthorized) {
                return PreparationResult.Blocked("JSON_RESTORE_AUDIT_EVIDENCE_NOT_SAFE", "La auditoría no produjo evidencia inmutable y sin autorización.")
            }
            if (audited.issues.isNotEmpty()) {
                return PreparationResult.ManualReviewRequired(audited.snapshotId, audited.issues.size, audited.issues.take(8).map {
                    "${it.severity}: ${it.code} (${it.table} #${it.rowId})"
                })
            }
            val databaseFile = validated.validatedDatabaseFile.canonicalFile
            val workspace = validated.workspaceDirectory.canonicalFile
            val validationRoot = File(appContext.filesDir, "recovery/validation").canonicalFile
            if (!workspace.path.startsWith(validationRoot.path + File.separator) || databaseFile.parentFile != workspace || databaseFile.name != DATABASE_FILE_NAME || !databaseFile.isFile) {
                return PreparationResult.Blocked("JSON_RESTORE_VALIDATED_PATH_INVALID", "La copia validada no está en la ubicación privada esperada.")
            }
            pendingAuthorization = PendingAuthorization(
                snapshotId = validated.snapshotId, workspace = workspace, databaseFile = databaseFile,
                validationReport = validated.reportFile.canonicalFile, financialReport = audited.reportFile.canonicalFile,
                databaseSha256 = audited.databaseSha256After, roomIdentityHash = validated.roomIdentityHash,
                sourceDatabaseFile = checkNotNull(stagedFile).canonicalFile, wasPreviouslyAuthorized = false,
                restoredBackupJson = jsonString
            )
            PreparationResult.ReadyForAuthorization(validated.snapshotId, audited.recordsExamined)
        } catch (_: Exception) {
            pendingAuthorization = null
            PreparationResult.Blocked("JSON_RESTORE_PREPARATION_FAILED_CLOSED", "No se pudo preparar el respaldo. La base original y las preferencias actuales permanecen sin cambios.")
        } finally {
            stagedDatabase?.close()
        }
    }
    /**
     * Must only be called from the user's explicit confirmation action.
     * No evidence is retained across process restarts.
     */
    @Synchronized
    fun authorizeAfterExplicitUserConfirmation(context: Context): AuthorizationResult =
        authorizePending(context, requirePreviouslyAuthorizedSource = false)

    /**
     * Re-opens only a generation that the user explicitly approved in a prior
     * process, and only after this process has freshly snapshotted, checked and
     * audited that same registered source.
     */
    @Synchronized
    fun restorePreviouslyAuthorizedCopy(context: Context): AuthorizationResult =
        authorizePending(context, requirePreviouslyAuthorizedSource = true)

    private fun authorizePending(
        context: Context,
        requirePreviouslyAuthorizedSource: Boolean
    ): AuthorizationResult {
        val pending = pendingAuthorization
            ?: return AuthorizationResult.Rejected("NO_PENDING_AUTHORIZATION")

        if (requirePreviouslyAuthorizedSource) {
            if (!pending.wasPreviouslyAuthorized) {
                // Rejecting automatic restore must not consume a fresh first-install
                // candidate; the user can still approve it explicitly in this process.
                return AuthorizationResult.Rejected("PRIOR_EXPLICIT_AUTHORIZATION_REQUIRED")
            }
            val source = ActiveDatabaseCopyRegistry.sourceForNextValidation(context.applicationContext)
            val sourceStillMatches =
                source is ActiveDatabaseCopyRegistry.Source.PreviouslyActivatedCopy &&
                    source.explicitlyAuthorized &&
                    source.file.canonicalFile == pending.sourceDatabaseFile.canonicalFile
            if (!sourceStillMatches) {
                pendingAuthorization = null
                return AuthorizationResult.Rejected("PREVIOUSLY_AUTHORIZED_SOURCE_CHANGED")
            }
        }

        if (DatabaseAccessGate.isNormalAccessAllowed() || AppDatabase.hasInstance()) {
            pendingAuthorization = null
            return AuthorizationResult.Rejected("ROOM_NOT_QUIESCED")
        }

        return try {
            val appContext = context.applicationContext
            val privateValidationRoot = File(appContext.filesDir, "recovery/validation").canonicalFile
            val workspace = pending.workspace.canonicalFile
            val databaseFile = pending.databaseFile.canonicalFile
            val validationReport = pending.validationReport.canonicalFile
            val financialReport = pending.financialReport.canonicalFile

            if (FilesSupport.isSymbolicLink(pending.workspace) ||
                FilesSupport.isSymbolicLink(pending.databaseFile) ||
                FilesSupport.isSymbolicLink(pending.validationReport) ||
                FilesSupport.isSymbolicLink(pending.financialReport) ||
                !workspace.path.startsWith(privateValidationRoot.path + File.separator) ||
                databaseFile.parentFile != workspace ||
                validationReport.parentFile != workspace ||
                financialReport.parentFile != workspace ||
                databaseFile.name != DATABASE_FILE_NAME ||
                !databaseFile.isFile ||
                !validationReport.isFile ||
                !financialReport.isFile
            ) {
                pendingAuthorization = null
                return AuthorizationResult.Rejected("PENDING_EVIDENCE_PATH_INVALID")
            }

            val validation = readProperties(validationReport)
            val audit = readProperties(financialReport)
            val currentHash = sha256(databaseFile)

            val validationStillEligible =
                validation.getProperty("format") == VALIDATION_FORMAT &&
                    validation.getProperty("snapshot_id") == pending.snapshotId &&
                    validation.getProperty("workspace_id") == workspace.name &&
                    validation.getProperty("schema_version") == CURRENT_SCHEMA_VERSION.toString() &&
                    validation.getProperty("room_identity_hash") == pending.roomIdentityHash && pending.roomIdentityHash.isNotBlank() &&
                    validation.getProperty("quick_check") == "ok" &&
                    validation.getProperty("integrity_check") == "ok" &&
                    validation.getProperty("schema_validated") == "true" &&
                    validation.getProperty("sqlite_integrity_checks_passed") == "true" &&
                    validation.getProperty("normal_access_authorized") == "false"

            val auditStillEligible =
                audit.getProperty("format") == FINANCIAL_REPORT_FORMAT &&
                    audit.getProperty("snapshot_id") == pending.snapshotId &&
                    audit.getProperty("workspace_id") == workspace.name &&
                    audit.getProperty("scan_completed") == "true" &&
                    audit.getProperty("financial_consistency_scan_completed") == "true" &&
                    audit.getProperty("financial_consistency_validated") == "true" &&
                    audit.getProperty("financial_consistency_passed") == "true" &&
                    audit.getProperty("issue_count") == "0" &&
                    audit.getProperty("database_unchanged") == "true" &&
                    audit.getProperty("normal_access_authorized") == "false" &&
                    audit.getProperty("room_authorized") == "false" &&
                    audit.getProperty("database_sha256_before") == pending.databaseSha256 &&
                    audit.getProperty("database_sha256_after") == pending.databaseSha256

            if (!validationStillEligible || !auditStillEligible ||
                currentHash != pending.databaseSha256
            ) {
                pendingAuthorization = null
                return AuthorizationResult.Rejected("RECOVERY_EVIDENCE_CHANGED_OR_INCOMPLETE")
            }

            // Persist the active pointer before granting this process access. If the
            // process dies between these operations, the next launch revalidates this
            // exact copy instead of reverting to the legacy original.
            if (!ActiveDatabaseCopyRegistry.registerActivatedCopy(
                    context = appContext,
                    snapshotId = pending.snapshotId,
                    workspaceId = workspace.name,
                    databaseFile = databaseFile,
                    databaseSha256 = pending.databaseSha256
                )
            ) {
                pendingAuthorization = null
                return AuthorizationResult.Rejected("ACTIVE_DATABASE_REGISTRY_WRITE_FAILED")
            }

            val permit = DatabaseAccessGate.applyEvidence(
                evidence = RecoveryEvidence(
                    condition = DatabaseCondition.SUPPORTED,
                    phase = RecoveryPhase.READY_FOR_AUTHORIZATION,
                    snapshotCertified = true,
                    recoveryCompleted = true,
                    recoveredCopyValidated = true,
                    explicitAuthorization = true
                ),
                activeDatabaseCopy = databaseFile,
                context = appContext
            )

            if (permit != DatabasePermit.NORMAL_ACCESS) {
                pendingAuthorization = null
                AuthorizationResult.Rejected("DATABASE_ACCESS_GATE_DENIED")
            } else {
                val preferencesApplied = pending.restoredBackupJson?.let { backupJson ->
                    try {
                        BackupManager.applyRestoredPreferencesAfterAuthorization(appContext, backupJson)
                        true
                    } catch (_: Exception) {
                        false
                    }
                } ?: true
                pendingAuthorization = null
                AuthorizationResult.Authorized(databaseFile, preferencesApplied)
            }
        } catch (_: Exception) {
            pendingAuthorization = null
            AuthorizationResult.Rejected("AUTHORIZATION_FAILED_CLOSED")
        }
    }

    @Synchronized
    internal fun resetForTests() {
        pendingAuthorization = null
    }

    private fun countPersistedRecords(databaseFile: File): Long {
        val database = SQLiteDatabase.openDatabase(
            databaseFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        return try {
            listOf(
                "accounts",
                "categories",
                "transactions",
                "reminders",
                "savings_goals",
                "recurring_expenses",
                "businesses"
            ).sumOf { table ->
                database.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
                    check(cursor.moveToFirst()) { "Unable to count staged records in $table" }
                    cursor.getLong(0)
                }
            }
        } finally {
            database.close()
        }
    }

    private fun readProperties(file: File): Properties =
        Properties().apply { FileInputStream(file).use(::load) }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private object FilesSupport {
        fun isSymbolicLink(file: File): Boolean = try {
            java.nio.file.Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            true
        }
    }
}
