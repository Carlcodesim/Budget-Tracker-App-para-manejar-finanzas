package com.example.data.recovery

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.entity.AccountEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class JsonRestoreStagingCoordinatorTest {

    private lateinit var context: Context
    private lateinit var original: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AppDatabase.closeInstanceForTests()
        original = context.getDatabasePath("budget_tracker_database")
        File(context.filesDir, "recovery").deleteRecursively()
        original.delete()
        File(original.path + "-wal").delete()
        File(original.path + "-shm").delete()
        File(original.path + "-journal").delete()
        DatabaseAccessGate.resetForTests()
        StrictRecoveryCoordinator.resetForTests()
    }

    @After
    fun tearDown() {
        AppDatabase.closeInstanceForTests()
        DatabaseAccessGate.resetForTests()
        StrictRecoveryCoordinator.resetForTests()
    }

    @Test
    fun jsonBackupStagesBesideLiveRoomWithoutChangingTheActiveDatabase() = runBlocking {
        createRoomFixture(original)

        val preparation = StrictRecoveryCoordinator.prepare(context)
        assertTrue("Expected a safe initial database preparation: $preparation",
            preparation is StrictRecoveryCoordinator.PreparationResult.ReadyForAuthorization)
        val authorization = StrictRecoveryCoordinator.authorizeAfterExplicitUserConfirmation(context)
        assertTrue("Expected the initial active copy to be authorized: $authorization",
            authorization is StrictRecoveryCoordinator.AuthorizationResult.Authorized)

        val activeFile = (authorization as StrictRecoveryCoordinator.AuthorizationResult.Authorized)
            .databaseFile.canonicalFile
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val liveRoom = AppDatabase.getDatabase(context, scope)
        liveRoom.accountDao().insertAccounts(
            listOf(
                AccountEntity(
                    id = 9001,
                    name = "Cuenta activa que no debe cambiar",
                    type = "CASH",
                    initialBalance = 777.0,
                    colorHex = "#123456"
                )
            )
        )

        assertTrue(DatabaseAccessGate.isNormalAccessAllowed())
        assertTrue(AppDatabase.hasInstance())
        val before = snapshotWithSidecars(activeFile)
        val sourceJson = backupJson()

        val staged = JsonRestoreStagingCoordinator.stage(context, sourceJson)

        assertTrue("Expected a staged JSON copy while live Room remains open: $staged",
            staged is JsonRestoreStagingCoordinator.Result.Staged)
        val result = staged as JsonRestoreStagingCoordinator.Result.Staged
        val stagedFile = File(
            context.filesDir,
            "recovery/bootstrap/${result.stagingId}/database.sqlite"
        ).canonicalFile

        assertTrue(stagedFile.isFile)
        assertNotEquals(activeFile, stagedFile)
        assertEquals(result.databaseSha256, sha256(stagedFile))
        assertEquals(2L, result.recordsVerified)

        // The live database remains the singleton and its main/WAL/SHM bytes are unchanged.
        assertTrue(DatabaseAccessGate.isNormalAccessAllowed())
        assertTrue(AppDatabase.hasInstance())
        assertEquals(before, snapshotWithSidecars(activeFile))
        val liveAccounts = liveRoom.accountDao().getAllAccounts().first()
        assertEquals(1, liveAccounts.size)
        assertEquals(9001L, liveAccounts.single().id)
        assertEquals("Cuenta activa que no debe cambiar", liveAccounts.single().name)

        val stagedSql = SQLiteDatabase.openDatabase(
            stagedFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        try {
            val stagedAccountCount = stagedSql.rawQuery(
                "SELECT COUNT(*) FROM accounts WHERE id = 101 AND name = 'Cuenta del respaldo'",
                null
            ).use {
                assertTrue(it.moveToFirst())
                it.getInt(0)
            }
            assertEquals(1, stagedAccountCount)
        } finally {
            stagedSql.close()
        }

        assertFalse("La ruta original no debe usarse como destino", stagedFile == original.canonicalFile)

        // Simulate process death/restart: Room is closed and the in-memory permit is gone.
        AppDatabase.closeInstanceForTests()
        DatabaseAccessGate.resetForTests()
        StrictRecoveryCoordinator.resetForTests()

        val coldStart = StrictRecoveryCoordinator.prepareStagedJsonRestore(context, result.stagingId)
        assertTrue("Expected cold-start SQLite validation and financial audit: $coldStart",
            coldStart is StrictRecoveryCoordinator.PreparationResult.ReadyForAuthorization)
        assertFalse("Preparing a restore must not authorize normal database access",
            DatabaseAccessGate.isNormalAccessAllowed())
        assertFalse("Preparing a restore must not open the active Room singleton",
            AppDatabase.hasInstance())

        // A manifest with a fabricated record count must fail closed.
        val manifestFile = File(stagedFile.parentFile, "staging-manifest.properties")
        val validManifest = manifestFile.readText()
        val tamperedCount = validManifest.replace(
            Regex("(?m)^records_verified=.*$"),
            "records_verified=999"
        )
        assertNotEquals(validManifest, tamperedCount)
        manifestFile.writeText(tamperedCount)
        StrictRecoveryCoordinator.resetForTests()
        val invalidManifest = StrictRecoveryCoordinator.prepareStagedJsonRestore(context, result.stagingId)
        assertTrue("A fabricated manifest record count must be rejected: $invalidManifest",
            invalidManifest is StrictRecoveryCoordinator.PreparationResult.Blocked)
        assertEquals("JSON_STAGING_MANIFEST_INVALID",
            (invalidManifest as StrictRecoveryCoordinator.PreparationResult.Blocked).reasonCode)

        // Restore the authentic manifest, then alter the staged database bytes.
        manifestFile.writeText(validManifest)
        stagedFile.appendBytes(byteArrayOf(0x42, 0x41, 0x44))
        StrictRecoveryCoordinator.resetForTests()
        val changedDatabase = StrictRecoveryCoordinator.prepareStagedJsonRestore(context, result.stagingId)
        assertTrue("A changed staged database must be rejected: $changedDatabase",
            changedDatabase is StrictRecoveryCoordinator.PreparationResult.Blocked)
        assertEquals("JSON_STAGING_MANIFEST_INVALID",
            (changedDatabase as StrictRecoveryCoordinator.PreparationResult.Blocked).reasonCode)
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())
        assertFalse(AppDatabase.hasInstance())
    }


    @Test
    fun explicitAuthorizationActivatesOnlyTheAuditedJsonCopy() = runBlocking {
        createRoomFixture(original)
        val initial = StrictRecoveryCoordinator.prepare(context)
        assertTrue("Expected initial safe preparation: $initial",
            initial is StrictRecoveryCoordinator.PreparationResult.ReadyForAuthorization)
        val initialAuthorization = StrictRecoveryCoordinator.authorizeAfterExplicitUserConfirmation(context)
        assertTrue("Expected initial authorization: $initialAuthorization",
            initialAuthorization is StrictRecoveryCoordinator.AuthorizationResult.Authorized)

        val previousActive = (initialAuthorization as StrictRecoveryCoordinator.AuthorizationResult.Authorized)
            .databaseFile.canonicalFile
        val previousBytes = snapshotWithSidecars(previousActive)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val liveRoom = AppDatabase.getDatabase(context, scope)
        liveRoom.accountDao().insertAccounts(
            listOf(AccountEntity(9002, "Cuenta que debe quedar intacta", "CASH", 500.0, "#123456"))
        )
        val staged = JsonRestoreStagingCoordinator.stage(context, backupJson())
        assertTrue("Expected isolated staging: $staged", staged is JsonRestoreStagingCoordinator.Result.Staged)
        val stagingId = (staged as JsonRestoreStagingCoordinator.Result.Staged).stagingId

        AppDatabase.closeInstanceForTests()
        DatabaseAccessGate.resetForTests()
        StrictRecoveryCoordinator.resetForTests()

        val coldStart = StrictRecoveryCoordinator.prepareStagedJsonRestore(context, stagingId)
        assertTrue("Expected cold-start audit: $coldStart",
            coldStart is StrictRecoveryCoordinator.PreparationResult.ReadyForAuthorization)
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())
        assertFalse(AppDatabase.hasInstance())

        // No database is activated until this explicit confirmation call.
        val activated = StrictRecoveryCoordinator.authorizeAfterExplicitUserConfirmation(context)
        assertTrue("Explicit authorization should activate the audited snapshot: $activated",
            activated is StrictRecoveryCoordinator.AuthorizationResult.Authorized)
        val activeFile = (activated as StrictRecoveryCoordinator.AuthorizationResult.Authorized)
            .databaseFile.canonicalFile
        assertNotEquals(previousActive, activeFile)
        assertTrue(DatabaseAccessGate.isNormalAccessAllowed())
        assertEquals(previousBytes, snapshotWithSidecars(previousActive))

        val activeDb = SQLiteDatabase.openDatabase(activeFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val restoredCount = activeDb.rawQuery(
                "SELECT COUNT(*) FROM accounts WHERE id = 101 AND name = 'Cuenta del respaldo'",
                null
            ).use { assertTrue(it.moveToFirst()); it.getInt(0) }
            val previousCount = activeDb.rawQuery(
                "SELECT COUNT(*) FROM accounts WHERE id = 9002",
                null
            ).use { assertTrue(it.moveToFirst()); it.getInt(0) }
            assertEquals(1, restoredCount)
            assertEquals(0, previousCount)
        } finally {
            activeDb.close()
        }

        val registered = ActiveDatabaseCopyRegistry.sourceForNextValidation(context)
        assertTrue(registered is ActiveDatabaseCopyRegistry.Source.PreviouslyActivatedCopy)
        assertEquals(activeFile, (registered as ActiveDatabaseCopyRegistry.Source.PreviouslyActivatedCopy).file.canonicalFile)
    }

    private fun backupJson(): String = JSONObject().apply {
        put("version", 1)
        put("accounts", JSONArray().put(JSONObject().apply {
            put("id", 101)
            put("name", "Cuenta del respaldo")
            put("type", "CASH")
            put("initialBalance", 250.0)
            put("colorHex", "#4CAF50")
        }))
        put("categories", JSONArray().put(JSONObject().apply {
            put("id", 201)
            put("name", "Comida del respaldo")
            put("iconKey", "restaurant")
            put("isDefault", false)
            put("colorHex", "#EF4444")
            put("type", "EXPENSE")
        }))
        put("transactions", JSONArray())
        put("reminders", JSONArray())
        put("savingsGoals", JSONArray())
        put("recurringExpenses", JSONArray())
        put("businesses", JSONArray())
    }.toString()

    private fun createRoomFixture(file: File) {
        file.parentFile?.mkdirs()
        val room = Room.databaseBuilder(context, AppDatabase::class.java, file.absolutePath)
            .allowMainThreadQueries()
            .build()
        try {
            room.openHelper.writableDatabase
        } finally {
            room.close()
        }
    }

    private fun snapshotWithSidecars(database: File): Map<String, String> {
        val files = listOf(
            database,
            File(database.path + "-wal"),
            File(database.path + "-shm"),
            File(database.path + "-journal")
        )
        return files.associate { file ->
            file.name to if (file.isFile) sha256(file) else "ABSENT"
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(4096)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
