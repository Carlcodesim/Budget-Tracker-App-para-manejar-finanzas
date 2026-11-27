package com.example.data.recovery

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.presentation.common.util.BackupManager
import com.example.util.BudgetCycleManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class JsonRestoreCoordinatorTest {
    private lateinit var context: Context
    private lateinit var original: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        original = context.getDatabasePath("budget_tracker_database")
        File(context.filesDir, "recovery").deleteRecursively()
        original.delete()
        File(original.path + "-wal").delete()
        File(original.path + "-shm").delete()
        File(original.path + "-journal").delete()
        DatabaseAccessGate.resetForTests()
        StrictRecoveryCoordinator.resetForTests()
        BudgetCycleManager.setStartDay(context, 15)
        BackupManager.setLastBackupTimestamp(context, 123456789L)
    }

    @Test
    fun jsonRestoreIsStagedVerifiedAndPreferencesWaitForExplicitAuthorization() {
        val source = JSONObject().apply {
            put("version", 1)
            put("accounts", JSONArray().put(JSONObject().apply {
                put("id", 101)
                put("name", "Efectivo personal")
                put("type", "CASH")
                put("initialBalance", 250.0)
                put("colorHex", "#4CAF50")
            }))
            put("categories", JSONArray().put(JSONObject().apply {
                put("id", 201)
                put("name", "Comida")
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
            put("preferences", JSONObject().apply {
                put("cycleStartDay", 30)
                put("predictedIncome", JSONObject.NULL)
                put("currencyCode", "DOP")
            })
        }.toString()

        val preparation = kotlinx.coroutines.runBlocking {
            StrictRecoveryCoordinator.prepareJsonRestore(context, source)
        }

        assertTrue("Expected a verified staged restore: $preparation",
            preparation is StrictRecoveryCoordinator.PreparationResult.ReadyForAuthorization)
        assertFalse("The original DB must not be created or replaced", original.exists())
        assertFalse("Preparation must not open normal DB access", DatabaseAccessGate.isNormalAccessAllowed())
        assertEquals("Current preferences must remain unchanged before approval", 15,
            BudgetCycleManager.getStartDay())
        assertEquals("Backup timestamp must not change during staging", 123456789L,
            BackupManager.getLastBackupTimestamp(context))

        val authorization = StrictRecoveryCoordinator.authorizeAfterExplicitUserConfirmation(context)
        assertTrue("Explicit authorization should activate the validated staged copy: $authorization",
            authorization is StrictRecoveryCoordinator.AuthorizationResult.Authorized)
        val authorized = authorization as StrictRecoveryCoordinator.AuthorizationResult.Authorized
        assertTrue("Restored preferences should be applied only after authorization",
            authorized.preferencesApplied)
        assertEquals(30, BudgetCycleManager.getStartDay())
        assertTrue(DatabaseAccessGate.isNormalAccessAllowed())

        val db = SQLiteDatabase.openDatabase(authorized.databaseFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val accounts = db.rawQuery("SELECT COUNT(*) FROM accounts WHERE id = 101 AND name = 'Efectivo personal'", null).use {
                assertTrue(it.moveToFirst())
                it.getInt(0)
            }
            assertEquals(1, accounts)
            val categories = db.rawQuery("SELECT COUNT(*) FROM categories WHERE id = 201 AND name = 'Comida'", null).use {
                assertTrue(it.moveToFirst())
                it.getInt(0)
            }
            assertEquals(1, categories)
        } finally {
            db.close()
        }
    }

    @Test
    fun legacyJsonWithoutPreferencesRestoresDataAndLeavesCurrentSettingsUntouched() {
        val source = JSONObject().apply {
            put("version", 1)
            put("accounts", JSONArray().put(JSONObject().apply {
                put("id", 301)
                put("name", "Efectivo personal")
                put("type", "CASH")
                put("initialBalance", 850.0)
                put("colorHex", "#009688")
            }))
            put("categories", JSONArray().put(JSONObject().apply {
                put("id", 401)
                put("name", "Diezmo")
                put("iconKey", "work")
                put("isDefault", false)
                put("colorHex", "#3B82F6")
                put("type", "EXPENSE")
            }))
            put("transactions", JSONArray())
            put("reminders", JSONArray())
            put("savingsGoals", JSONArray())
            put("recurringExpenses", JSONArray())
            put("businesses", JSONArray())
        }.toString()

        val preparation = kotlinx.coroutines.runBlocking {
            StrictRecoveryCoordinator.prepareJsonRestore(context, source)
        }

        assertTrue("Legacy v1 backup without preferences should stage safely: $preparation",
            preparation is StrictRecoveryCoordinator.PreparationResult.ReadyForAuthorization)
        assertFalse("The original DB must remain untouched", original.exists())
        assertFalse("Normal DB access must remain closed before approval",
            DatabaseAccessGate.isNormalAccessAllowed())
        assertEquals("A backup without settings must not reset the current cycle start day",
            15, BudgetCycleManager.getStartDay())

        val authorization = StrictRecoveryCoordinator.authorizeAfterExplicitUserConfirmation(context)
        assertTrue("Explicit authorization should activate the validated staged copy: $authorization",
            authorization is StrictRecoveryCoordinator.AuthorizationResult.Authorized)
        assertEquals("Missing preferences must leave the current setting unchanged",
            15, BudgetCycleManager.getStartDay())
    }

}
