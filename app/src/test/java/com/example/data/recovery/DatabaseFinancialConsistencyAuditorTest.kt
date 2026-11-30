package com.example.data.recovery

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.room.Room
import com.example.data.local.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.Properties

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DatabaseFinancialConsistencyAuditorTest {

    private lateinit var context: Context
    private lateinit var original: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        original = context.getDatabasePath("budget_tracker_database")
        original.parentFile?.mkdirs()
        File(context.filesDir, "recovery").deleteRecursively()
        original.delete()
        File(original.path + "-wal").delete()
        File(original.path + "-shm").delete()
        File(original.path + "-journal").delete()
        DatabaseAccessGate.resetForTests()
    }

    @Test
    fun validDataCompletesWithoutFindingsAndDoesNotChangeDatabase() {
        createRoomFixture(original)
        insertValidRows(original)
        val originalHash = sha256(original)
        val validated = validatedWorkspace()

        val result = DatabaseFinancialConsistencyAuditor.audit(context, validated)

        assertTrue("Expected completed audit, got $result", result is DatabaseFinancialConsistencyAuditor.Result.Completed)
        val completed = result as DatabaseFinancialConsistencyAuditor.Result.Completed
        assertTrue(completed.issues.isEmpty())
        assertTrue(completed.recordsExamined > 0)
        assertEquals(originalHash, sha256(original))
        assertEquals(completed.databaseSha256Before, completed.databaseSha256After)
        assertTrue(completed.databaseUnchanged)
        assertFalse(completed.roomAuthorized)
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())
        val report = Properties().apply { completed.reportFile.inputStream().use { load(it) } }
        assertEquals("true", report.getProperty("scan_completed"))
        assertEquals("true", report.getProperty("database_unchanged"))
        assertEquals("false", report.getProperty("normal_access_authorized"))
        assertEquals("false", report.getProperty("room_authorized"))
    }

    @Test
    fun classifiesFinancialAnomaliesWithoutCorrectingAnyStoredValue() {
        createRoomFixture(original)
        insertValidRows(original)
        val writeDb = SQLiteDatabase.openDatabase(original.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(2, -3, 'EXPENSE', 77, 'invalid row', 2000, 77, NULL)"
            )
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(3, 30, 'TRANSFER', 1, 'Transferencia a B', 3000, 1, 'TRANSFER,OUT,CORR:pair-1')"
            )
            writeDb.execSQL(
                "INSERT INTO savings_goals(id, name, targetAmount, currentAmount, deadline, createdAt, description, priority, category) VALUES(1, 'Meta', 100, 150, NULL, 1, '', 'Media', 'Otros')"
            )
            writeDb.execSQL(
                "INSERT INTO reminders(id, type, title, description, isEnabled, amount, dueDateDay, time, notifyDaysBefore, notifyTime, associatedGoalId, isCompletedThisMonth) VALUES(1, 'OTRO', 'Aviso', '', 1, -5, 32, NULL, -1, '09:00', 999, 0)"
            )
            writeDb.execSQL(
                "INSERT INTO recurring_expenses(id, title, amount, categoryId, accountId, dayOfMonth, description, tags, isEnabled, lastExecutedMonth, autoCreate, createdAt, frequency, anchorDate, nextDueDate) VALUES(1, 'Recurrente', 45, 1, 0, 31, NULL, NULL, 1, '2026-13', 0, 1, 'UNKNOWN', 0, 0)"
            )
            writeDb.execSQL(
                "UPDATE businesses SET type = 'Tecnología y Comercio', description = 'Negocio comercial principal', colorHex = '#2563EB', iconKey = 'storefront', inventoryValue = 0 WHERE id = 1"
            )
        } finally {
            writeDb.close()
        }

        val validated = validatedWorkspace()
        val validatedHashBeforeAudit = sha256(validated.validatedDatabaseFile)

        val result = DatabaseFinancialConsistencyAuditor.audit(context, validated)

        assertTrue("Expected completed audit, got $result", result is DatabaseFinancialConsistencyAuditor.Result.Completed)
        val completed = result as DatabaseFinancialConsistencyAuditor.Result.Completed
        val codes = completed.issues.map { it.code }.toSet()
        assertTrue("Missing invalid amount finding: $codes", "TRANSACTION_AMOUNT_NOT_POSITIVE_FINITE" in codes)
        assertTrue("Missing orphan account finding: $codes", "ORPHAN_TRANSACTION_ACCOUNT" in codes)
        assertTrue("Missing orphan category finding: $codes", "ORPHAN_TRANSACTION_CATEGORY" in codes)
        assertTrue("Missing transfer pairing finding: $codes", "TRANSFER_CORRELATION_PAIR_INCOMPLETE_OR_INCONSISTENT" in codes)
        assertTrue("Missing savings goal overshoot finding: $codes", "SAVINGS_GOAL_EXCEEDS_TARGET" in codes)
        assertTrue("Missing reminder reference finding: $codes", "REMINDER_GOAL_REFERENCE_MISSING" in codes)
        assertTrue("Missing recurring frequency finding: $codes", "RECURRING_FREQUENCY_UNKNOWN" in codes)
        assertTrue("Missing recurring month finding: $codes", "RECURRING_LAST_MONTH_INVALID" in codes)
        assertTrue("Missing ambiguous legacy business finding: $codes", "BUSINESS_POSSIBLE_LEGACY_PLACEHOLDER" in codes)

        assertEquals(validatedHashBeforeAudit, sha256(validated.validatedDatabaseFile))
        assertEquals(completed.databaseSha256Before, completed.databaseSha256After)
        assertFalse(completed.roomAuthorized)
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())

        val readBack = SQLiteDatabase.openDatabase(
            validated.validatedDatabaseFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        try {
            val goalAmount = readBack.rawQuery("SELECT currentAmount FROM savings_goals WHERE id = 1", null).use {
                assertTrue(it.moveToFirst())
                it.getDouble(0)
            }
            val transactionAmount = readBack.rawQuery("SELECT amount FROM transactions WHERE id = 2", null).use {
                assertTrue(it.moveToFirst())
                it.getDouble(0)
            }
            assertEquals(150.0, goalAmount, 0.0)
            assertEquals(-3.0, transactionAmount, 0.0)
        } finally {
            readBack.close()
        }
    }


    @Test
    fun preservesHistoricalIncomeUsingExpenseCategoryWithoutMismatchFinding() {
        createRoomFixture(original)
        insertValidRows(original)
        val writeDb = SQLiteDatabase.openDatabase(original.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(2, 125, 'INCOME', 1, 'Ingreso histórico', 2000, 1, NULL)"
            )
        } finally {
            writeDb.close()
        }
        val validated = validatedWorkspace()
        val result = DatabaseFinancialConsistencyAuditor.audit(context, validated)

        assertTrue("Expected completed audit, got $result", result is DatabaseFinancialConsistencyAuditor.Result.Completed)
        val completed = result as DatabaseFinancialConsistencyAuditor.Result.Completed
        assertFalse(completed.issues.any { it.code == "TRANSACTION_CATEGORY_TYPE_MISMATCH" })
        val readBack = SQLiteDatabase.openDatabase(
            validated.validatedDatabaseFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        try {
            readBack.rawQuery("SELECT amount, type, categoryId FROM transactions WHERE id = 2", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(125.0, cursor.getDouble(0), 0.0)
                assertEquals("INCOME", cursor.getString(1))
                assertEquals(1L, cursor.getLong(2))
            }
        } finally {
            readBack.close()
        }
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())
        assertFalse(completed.roomAuthorized)
    }


    @Test
    fun acceptsUnambiguousLegacyTransferPairWithoutCorrelationId() {
        createRoomFixture(original)
        insertValidRows(original)
        val writeDb = SQLiteDatabase.openDatabase(original.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(2, 300, 'TRANSFER', 1, 'Transferencia a Cuenta B', 2000, 1, 'TRANSFER,OUT')"
            )
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(3, 300, 'TRANSFER', 1, 'Transferencia desde Cuenta A', 2010, 2, 'TRANSFER,IN')"
            )
        } finally {
            writeDb.close()
        }

        val validated = validatedWorkspace()
        val result = DatabaseFinancialConsistencyAuditor.audit(context, validated)

        assertTrue("Expected completed audit, got $result", result is DatabaseFinancialConsistencyAuditor.Result.Completed)
        val completed = result as DatabaseFinancialConsistencyAuditor.Result.Completed
        assertFalse(completed.issues.any { it.code == "TRANSFER_WITHOUT_CORRELATION_ID" })
        assertFalse(completed.issues.any { it.code == "TRANSFER_CORRELATION_PAIR_INCOMPLETE_OR_INCONSISTENT" })
        assertFalse(completed.roomAuthorized)
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())
    }

    @Test
    fun recognizesLegacyDescriptionDirectedPairsAndKeepsUnequalAmountsForReview() {
        createRoomFixture(original)
        insertValidRows(original)
        val writeDb = SQLiteDatabase.openDatabase(original.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            writeDb.execSQL("INSERT INTO accounts(id, name, type, initialBalance, colorHex) VALUES(2, 'Ahorro', 'BANK', 0, '#0000FF')")
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(2, 50, 'EXPENSE', 1, 'Transferencia a Cuenta Banreservas ahorro - prueba', 2000, 1, NULL)"
            )
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(3, 50, 'INCOME', 1, 'Transferencia desde efectivo personal - prueba', 2022, 2, NULL)"
            )
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(4, 7200, 'TRANSFER', 1, 'Transferencia a efectivo personal - casa', 3000, 1, NULL)"
            )
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(5, 7200, 'INCOME', 1, 'Transferencia desde Tarjeta de Ahorro Popular - casa', 3024, 2, NULL)"
            )
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(6, 775, 'TRANSFER', 1, 'Transferencia a efectivo personal - parcial', 4000, 1, 'TRANSFER,OUT')"
            )
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(7, 500, 'TRANSFER', 1, 'Transferencia desde Tarjeta de Ahorro Popular - parcial', 4016, 2, 'TRANSFER,IN')"
            )
        } finally {
            writeDb.close()
        }

        val validated = validatedWorkspace()
        val result = DatabaseFinancialConsistencyAuditor.audit(context, validated)

        assertTrue("Expected completed audit, got $result", result is DatabaseFinancialConsistencyAuditor.Result.Completed)
        val completed = result as DatabaseFinancialConsistencyAuditor.Result.Completed
        val unmatchedIds = completed.issues
            .filter { it.code == "TRANSFER_WITHOUT_CORRELATION_ID" }
            .map { it.rowId }
            .toSet()
        assertFalse(2L in unmatchedIds)
        assertFalse(3L in unmatchedIds)
        assertFalse(4L in unmatchedIds)
        assertFalse(5L in unmatchedIds)
        assertTrue(6L in unmatchedIds)
        assertTrue(7L in unmatchedIds)
        assertFalse(completed.roomAuthorized)
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())
    }

    @Test
    fun recognizesAllKnownHistoricalBackupPairsAndReviewsOnlyUnequalPair() {
        createRoomFixture(original)
        insertValidRows(original)
        val writeDb = SQLiteDatabase.openDatabase(original.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            writeDb.execSQL("INSERT INTO accounts(id, name, type, initialBalance, colorHex) VALUES(2, 'Cuenta B', 'BANK', 0, '#0000FF')")
            writeDb.execSQL("INSERT INTO accounts(id, name, type, initialBalance, colorHex) VALUES(3, 'Cuenta C', 'BANK', 0, '#00FFFF')")
            writeDb.execSQL("INSERT INTO accounts(id, name, type, initialBalance, colorHex) VALUES(4, 'Cuenta D', 'BANK', 0, '#FF00FF')")
            val historicalRows = listOf(
                "10, 50, 'EXPENSE', 1, 'Transferencia a Cuenta Banreservas ahorro - prueba', 100000, 4, NULL",
                "11, 50, 'INCOME', 1, 'Transferencia desde efectivo personal - prueba', 100022, 3, NULL",
                "18, 7200, 'TRANSFER', 1, 'Transferencia a efectivo personal - casa', 200000, 1, NULL",
                "19, 7200, 'INCOME', 1, 'Transferencia desde Tarjeta de Ahorro Popular - casa', 200024, 4, NULL",
                "21, 1200, 'EXPENSE', 1, 'Transferencia a Tarjeta de Ahorro Popular - Leslie', 300000, 4, NULL",
                "22, 1200, 'INCOME', 1, 'Transferencia desde efectivo personal - Leslie', 300022, 1, NULL",
                "29, 775, 'TRANSFER', 1, 'Transferencia a efectivo personal - importe distinto', 400000, 1, 'TRANSFER,OUT'",
                "30, 500, 'TRANSFER', 1, 'Transferencia desde Tarjeta de Ahorro Popular - importe distinto', 400016, 4, 'TRANSFER,IN'"
            )
            historicalRows.forEach { row ->
                writeDb.execSQL(
                    "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES($row)"
                )
            }
        } finally {
            writeDb.close()
        }

        val result = DatabaseFinancialConsistencyAuditor.audit(context, validatedWorkspace())

        assertTrue("Expected completed audit, got $result", result is DatabaseFinancialConsistencyAuditor.Result.Completed)
        val completed = result as DatabaseFinancialConsistencyAuditor.Result.Completed
        val unmatchedIds = completed.issues
            .filter { it.code == "TRANSFER_WITHOUT_CORRELATION_ID" }
            .map { it.rowId }
            .toSet()
        assertEquals(setOf(29L, 30L), unmatchedIds)
        assertFalse(completed.roomAuthorized)
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())
    }

    @Test
    fun businessTaggedIncomeAndExpenseAreNotMisclassifiedAsTransfers() {
        createRoomFixture(original)
        insertValidRows(original)
        val writeDb = SQLiteDatabase.openDatabase(original.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            writeDb.execSQL("INSERT INTO accounts(id, name, type, initialBalance, colorHex) VALUES(2, 'Cuenta negocio', 'BANK', 0, '#0000FF')")
            // Legacy business movement: separate expense and income records.
            // Transfer-like descriptions and a correlation-looking token must not
            // override the explicit BIZ_* business association.
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(313, 800, 'EXPENSE', 1, 'Transferencia a caja del negocio', 5000, 1, '[\"BIZ_1\",\"Negocio\",\"CORR:business-movement\"]')"
            )
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(314, 800, 'INCOME', 1, 'Transferencia desde caja del negocio', 5000, 2, 'BIZ_1,Negocio,CORR:business-movement')"
            )
        } finally {
            writeDb.close()
        }

        val validated = validatedWorkspace()
        val validatedHashBeforeAudit = sha256(validated.validatedDatabaseFile)
        val result = DatabaseFinancialConsistencyAuditor.audit(context, validated)

        assertTrue("Expected completed audit, got $result", result is DatabaseFinancialConsistencyAuditor.Result.Completed)
        val completed = result as DatabaseFinancialConsistencyAuditor.Result.Completed
        assertFalse(completed.issues.any {
            it.rowId == 313L || it.rowId == 314L
        })
        assertFalse(completed.issues.any {
            it.code == "TRANSFER_WITHOUT_CORRELATION_ID" ||
                it.code == "TRANSFER_CORRELATION_PAIR_INCOMPLETE_OR_INCONSISTENT"
        })
        assertEquals(validatedHashBeforeAudit, sha256(validated.validatedDatabaseFile))
        assertEquals(completed.databaseSha256Before, completed.databaseSha256After)
        assertTrue(completed.databaseUnchanged)
        assertFalse(completed.roomAuthorized)
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())

        val readBack = SQLiteDatabase.openDatabase(
            validated.validatedDatabaseFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        try {
            readBack.rawQuery(
                "SELECT id, amount, type, tags FROM transactions WHERE id IN (313, 314) ORDER BY id",
                null
            ).use { cursor ->
                assertEquals(2, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(313L, cursor.getLong(0))
                assertEquals(800.0, cursor.getDouble(1), 0.0)
                assertEquals("EXPENSE", cursor.getString(2))
                assertTrue(cursor.getString(3).contains("BIZ_1"))
                assertTrue(cursor.moveToNext())
                assertEquals(314L, cursor.getLong(0))
                assertEquals(800.0, cursor.getDouble(1), 0.0)
                assertEquals("INCOME", cursor.getString(2))
                assertTrue(cursor.getString(3).contains("BIZ_1"))
            }
        } finally {
            readBack.close()
        }
    }

    @Test
    fun acceptsCorrelatedTransferWithUnambiguousBusinessIncomeMirror() {
        createRoomFixture(original)
        insertValidRows(original)
        val writeDb = SQLiteDatabase.openDatabase(original.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            writeDb.execSQL("INSERT INTO accounts(id, name, type, initialBalance, colorHex) VALUES(2, 'Cuenta negocio', 'BANK', 0, '#0000FF')")
            // Mirrors the real legacy backup shape: the personal side has a correlation
            // ID and TRANSFER/OUT; the business side is BIZ-tagged INCOME without CORR.
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(313, 800, 'TRANSFER', 1, 'Transferencia a Efectivo Negocio InsercStore', 5000, 1, 'TRANSFER,OUT,CORR:business-movement')"
            )
            writeDb.execSQL(
                "INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(314, 800, 'INCOME', 1, 'Transferencia desde Tarjeta de Ahorro Popular', 5000, 2, 'BIZ_1,Negocio')"
            )
        } finally {
            writeDb.close()
        }

        val validated = validatedWorkspace()
        val hashBefore = sha256(validated.validatedDatabaseFile)
        val result = DatabaseFinancialConsistencyAuditor.audit(context, validated)

        assertTrue("Expected completed audit, got $result", result is DatabaseFinancialConsistencyAuditor.Result.Completed)
        val completed = result as DatabaseFinancialConsistencyAuditor.Result.Completed
        assertFalse(completed.issues.any { it.rowId == 313L || it.rowId == 314L })
        assertEquals(hashBefore, sha256(validated.validatedDatabaseFile))
        assertTrue(completed.databaseUnchanged)
        assertFalse(completed.roomAuthorized)
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())

        val readBack = SQLiteDatabase.openDatabase(validated.validatedDatabaseFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            readBack.rawQuery("SELECT id, amount, type, tags FROM transactions WHERE id IN (313, 314) ORDER BY id", null).use { cursor ->
                assertEquals(2, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(313L, cursor.getLong(0))
                assertEquals(800.0, cursor.getDouble(1), 0.0)
                assertEquals("TRANSFER", cursor.getString(2))
                assertTrue(cursor.getString(3).contains("CORR:business-movement"))
                assertTrue(cursor.moveToNext())
                assertEquals(314L, cursor.getLong(0))
                assertEquals(800.0, cursor.getDouble(1), 0.0)
                assertEquals("INCOME", cursor.getString(2))
                assertTrue(cursor.getString(3).contains("BIZ_1"))
            }
        } finally {
            readBack.close()
        }
    }

    @Test
    fun changedValidationCopyIsRejectedBeforeAudit() {
        createRoomFixture(original)
        insertValidRows(original)
        val validated = validatedWorkspace()
        validated.validatedDatabaseFile.appendBytes(byteArrayOf(7, 8, 9))

        val result = DatabaseFinancialConsistencyAuditor.audit(context, validated)

        assertEquals(
            DatabaseFinancialConsistencyAuditor.Result.Rejected("VALIDATED_DATABASE_HASH_CHANGED"),
            result
        )
        assertFalse(DatabaseAccessGate.isNormalAccessAllowed())
    }

    private fun validatedWorkspace(): SnapshotValidationResult.Validated {
        val snapshot = DatabaseSnapshotCopier.copyOriginalDatabase(context)
        assertTrue("Raw snapshot failed: $snapshot", snapshot is SnapshotCopyResult.Created)
        val validation = DatabaseSnapshotValidator.validate(context, snapshot as SnapshotCopyResult.Created)
        assertTrue("SQLite/schema validation failed: $validation", validation is SnapshotValidationResult.Validated)
        return validation as SnapshotValidationResult.Validated
    }

    private fun insertValidRows(file: File) {
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            db.execSQL("INSERT INTO accounts(id, name, type, initialBalance, colorHex) VALUES(1, 'Efectivo', 'CASH', 100, '#00AA00')")
            db.execSQL("INSERT INTO categories(id, name, iconKey, isDefault, maxMonthlyBudget, colorHex, type) VALUES(1, 'Comida', 'food', 1, NULL, '#00AA00', 'EXPENSE')")
            db.execSQL("INSERT INTO transactions(id, amount, type, categoryId, description, date, accountId, tags) VALUES(1, 20, 'EXPENSE', 1, 'Compra', 1000, 1, NULL)")
            db.execSQL("INSERT INTO businesses(id, name, type, description, colorHex, iconKey, inventoryValue, createdAt) VALUES(1, 'INSERC Store', 'Comercio', '', '#2563EB', 'storefront', 0, 1)")
        } finally {
            db.close()
        }
    }

    private fun createRoomFixture(file: File) {
        file.parentFile?.mkdirs()
        val room = Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            file.absolutePath
        ).allowMainThreadQueries().build()
        try {
            room.openHelper.writableDatabase
        } finally {
            room.close()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
