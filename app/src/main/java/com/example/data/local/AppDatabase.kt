package com.example.data.local

import android.content.Context
import java.io.File
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.local.dao.CategoryDao
import com.example.data.local.dao.SavingsGoalDao
import com.example.data.local.dao.TransactionDao
import com.example.data.local.dao.ReminderDao
import com.example.data.local.dao.AccountDao
import com.example.data.local.dao.BusinessDao
import com.example.data.local.dao.RecurringExpenseDao
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.SavingsGoalEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.ReminderEntity
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.BusinessEntity
import com.example.data.local.entity.RecurringExpenseEntity
import com.example.data.recovery.DatabaseAccessGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Base de datos Room principal de la aplicación.
 */
@Database(
    entities = [
        TransactionEntity::class,
        CategoryEntity::class,
        SavingsGoalEntity::class,
        ReminderEntity::class,
        AccountEntity::class,
        RecurringExpenseEntity::class,
        BusinessEntity::class
    ],
    version = 14,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun transactionDao(): TransactionDao
    abstract fun categoryDao(): CategoryDao
    abstract fun savingsGoalDao(): SavingsGoalDao
    abstract fun reminderDao(): ReminderDao
    abstract fun accountDao(): AccountDao
    abstract fun recurringExpenseDao(): RecurringExpenseDao
    abstract fun businessDao(): BusinessDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        @Volatile
        private var INSTANCE_PATH: String? = null

        /**
         * True once Room has been constructed in this process. Snapshot creation
         * must not race or overlap with a live Room instance.
         */
        fun hasInstance(): Boolean = INSTANCE != null
        internal fun closeInstanceForTests() {
            synchronized(this) {
                INSTANCE?.close()
                INSTANCE = null
                INSTANCE_PATH = null
            }
        }


        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reminders ADD COLUMN notifyDaysBefore INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE reminders ADD COLUMN notifyTime TEXT NOT NULL DEFAULT '09:00'")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE categories ADD COLUMN colorHex TEXT NOT NULL DEFAULT '#3B82F6'")
                db.execSQL("ALTER TABLE categories ADD COLUMN type TEXT NOT NULL DEFAULT 'EXPENSE'")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_transactions_type_date ON transactions(type, date)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_transactions_accountId_date ON transactions(accountId, date)")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS businesses (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        type TEXT NOT NULL DEFAULT 'Comercio / Ventas',
                        description TEXT NOT NULL DEFAULT '',
                        colorHex TEXT NOT NULL DEFAULT '#2563EB',
                        iconKey TEXT NOT NULL DEFAULT 'storefront',
                        inventoryValue REAL NOT NULL DEFAULT 0.0,
                        createdAt INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())
                db.execSQL("""
                    INSERT OR IGNORE INTO businesses (id, name, type, description, colorHex, iconKey, inventoryValue, createdAt)
                    VALUES (1, 'INSERC Store', 'Tecnología y Comercio', 'Negocio principal de servicios y venta comercial', '#2563EB', 'storefront', 0.0, 1704067200000)
                """.trimIndent())
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE recurring_expenses ADD COLUMN frequency TEXT NOT NULL DEFAULT 'MONTHLY'")
                db.execSQL("ALTER TABLE recurring_expenses ADD COLUMN anchorDate INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE recurring_expenses ADD COLUMN nextDueDate INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Remove only the untouched built-in placeholder inserted by older app versions.
                // Any renamed, edited, or user-created business is preserved.
                db.execSQL("""
                    DELETE FROM businesses
                    WHERE id = 1
                      AND name = 'INSERC Store'
                      AND type = 'Tecnología y Comercio'
                      AND description = 'Negocio principal de servicios y venta comercial'
                      AND colorHex = '#2563EB'
                      AND iconKey = 'storefront'
                      AND inventoryValue = 0.0
                      AND createdAt = 1704067200000
                """.trimIndent())
            }
        }

        fun getDatabase(context: Context, scope: CoroutineScope): AppDatabase {
            // This check must run before consulting a cached instance or constructing Room.
            // Room must never create/open the original path before strict authorization.
            val authorizedFile = DatabaseAccessGate.requireAuthorizedDatabaseFile(context.applicationContext)
            val authorizedPath = authorizedFile.absolutePath
            INSTANCE?.let { existing ->
                check(INSTANCE_PATH == authorizedPath) {
                    "A different database generation is already open; close and quiesce it before switching"
                }
                return existing
            }
            return synchronized(this) {
                DatabaseAccessGate.requireNormalAccess()
                val currentAuthorizedFile = DatabaseAccessGate.requireAuthorizedDatabaseFile(context.applicationContext)
                check(currentAuthorizedFile.absolutePath == authorizedPath) {
                    "Authorized database changed during Room acquisition"
                }
                INSTANCE?.let { existing ->
                    check(INSTANCE_PATH == authorizedPath) {
                        "A different database generation is already open; close and quiesce it before switching"
                    }
                    return@synchronized existing
                }
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    authorizedPath
                )
                    .addMigrations(MIGRATION_7_8, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14)
                    // Deliberately do not use fallbackToDestructiveMigration: if a migration path is
                    // missing, Room must fail rather than silently erase financial records.
                    // Legacy-version recovery UX and migration coverage must be validated separately.
                    .addCallback(AppDatabaseCallback(scope))
                    .build()
                INSTANCE = instance
                INSTANCE_PATH = authorizedPath
                instance
            }
        }
        /**
         * Creates a brand-new schema only inside a unique private bootstrap workspace.
         * This is permitted solely when no legacy database or registered active copy exists.
         * It never creates or replaces the legacy database path.
         */
        /**
         * Opens a pristine JSON-staging database in a unique private workspace.
         * Unlike startup recovery, this deliberately coexists with the authorized
         * live Room instance. It never uses the singleton, never changes the gate,
         * and never installs the default-data callback.
         */
        internal fun openFreshDatabaseForIsolatedStaging(
            context: Context,
            databaseFile: File
        ): AppDatabase? {
            return try {
                val appContext = context.applicationContext
                val filesRoot = appContext.filesDir.canonicalFile
                val bootstrapRootRaw = File(filesRoot, "recovery/bootstrap")
                val workspaceRaw = databaseFile.parentFile ?: return null
                if (java.nio.file.Files.isSymbolicLink(bootstrapRootRaw.toPath()) ||
                    java.nio.file.Files.isSymbolicLink(workspaceRaw.toPath()) ||
                    java.nio.file.Files.isSymbolicLink(databaseFile.toPath())
                ) return null

                val bootstrapRoot = bootstrapRootRaw.canonicalFile
                val workspace = workspaceRaw.canonicalFile
                val candidate = databaseFile.canonicalFile
                val livePath = INSTANCE_PATH?.let { File(it).canonicalFile }
                if (!workspace.path.startsWith(bootstrapRoot.path + File.separator) ||
                    !workspace.name.matches(Regex("^[0-9a-fA-F-]{36}$")) ||
                    candidate.parentFile != workspace ||
                    candidate.name != "database.sqlite" ||
                    candidate.exists() ||
                    candidate == livePath
                ) return null
                if (!workspace.exists() && !workspace.mkdirs()) return null

                val staged = Room.databaseBuilder(
                    appContext,
                    AppDatabase::class.java,
                    candidate.absolutePath
                ).build()
                try {
                    staged.openHelper.writableDatabase
                    if (!candidate.isFile || candidate.length() <= 0L) {
                        staged.close()
                        candidate.delete()
                        return null
                    }
                    staged
                } catch (error: Exception) {
                    staged.close()
                    throw error
                }
            } catch (_: Exception) {
                databaseFile.delete()
                File(databaseFile.path + "-wal").delete()
                File(databaseFile.path + "-shm").delete()
                File(databaseFile.path + "-journal").delete()
                null
            }
        }

        internal fun isPrivateIsolatedStagingDatabase(context: Context, database: AppDatabase): Boolean {
            return try {
                val appContext = context.applicationContext
                val databasePath = database.openHelper.writableDatabase.path ?: return false
                val candidate = File(databasePath).canonicalFile
                val bootstrapRoot = File(appContext.filesDir, "recovery/bootstrap").canonicalFile
                val livePath = INSTANCE_PATH?.let { File(it).canonicalFile }
                !java.nio.file.Files.isSymbolicLink(candidate.toPath()) &&
                    candidate.path.startsWith(bootstrapRoot.path + File.separator) &&
                    candidate.name == "database.sqlite" &&
                    candidate.parentFile?.name?.matches(Regex("^[0-9a-fA-F-]{36}$")) == true &&
                    candidate != livePath
            } catch (_: Exception) {
                false
            }
        }

        internal fun createFreshDatabaseForRecovery(context: Context, databaseFile: File): Boolean {
            if (hasInstance() || DatabaseAccessGate.isNormalAccessAllowed()) return false
            return try {
                val filesRoot = context.applicationContext.filesDir.canonicalFile
                val bootstrapRootRaw = File(filesRoot, "recovery/bootstrap")
                val workspaceRaw = databaseFile.parentFile ?: return false
                if (java.nio.file.Files.isSymbolicLink(bootstrapRootRaw.toPath()) ||
                    java.nio.file.Files.isSymbolicLink(workspaceRaw.toPath()) ||
                    java.nio.file.Files.isSymbolicLink(databaseFile.toPath())
                ) return false

                val bootstrapRoot = bootstrapRootRaw.canonicalFile
                val workspace = workspaceRaw.canonicalFile
                val candidate = databaseFile.canonicalFile
                if (!workspace.path.startsWith(bootstrapRoot.path + File.separator) ||
                    !workspace.name.matches(Regex("^[0-9a-fA-F-]{36}$")) ||
                    candidate.parentFile != workspace ||
                    candidate.name != "database.sqlite" ||
                    candidate.exists()
                ) return false
                if (!workspace.exists() && !workspace.mkdirs()) return false

                val database = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    candidate.absolutePath
                ).build()
                try {
                    // Recovery workspaces must start with zero user records. The backup
                    // importer owns the complete dataset; seeding defaults here would
                    // create phantom accounts/categories or collide with restored IDs.
                    database.openHelper.writableDatabase
                } finally {
                    database.close()
                }
                candidate.isFile && candidate.length() > 0L
            } catch (_: Exception) {
                databaseFile.delete()
                File(databaseFile.path + "-wal").delete()
                File(databaseFile.path + "-shm").delete()
                File(databaseFile.path + "-journal").delete()
                false
            }
        }

    }

    private class AppDatabaseCallback(
        private val scope: CoroutineScope
    ) : RoomDatabase.Callback() {
        override fun onCreate(db: SupportSQLiteDatabase) {
            super.onCreate(db)
            INSTANCE?.let { database ->
                scope.launch(Dispatchers.IO) {
                    populateDefaultCategories(database.categoryDao())
                    populateDefaultAccounts(database.accountDao())
                }
            }
        }

        private suspend fun populateDefaultCategories(categoryDao: CategoryDao) {
            val defaultCategories = listOf(
                CategoryEntity(id = 1, name = "Salario", iconKey = "attach_money", isDefault = true, colorHex = "#10B981", type = "INCOME"),
                CategoryEntity(id = 2, name = "Comida", iconKey = "restaurant", isDefault = true, maxMonthlyBudget = 8000.0, colorHex = "#EF4444", type = "EXPENSE"),
                CategoryEntity(id = 3, name = "Transporte", iconKey = "directions_car", isDefault = true, maxMonthlyBudget = 2000.0, colorHex = "#F59E0B", type = "EXPENSE"),
                CategoryEntity(id = 4, name = "Ocio", iconKey = "sports_esports", isDefault = true, maxMonthlyBudget = 2000.0, colorHex = "#8B5CF6", type = "EXPENSE"),
                CategoryEntity(id = 5, name = "Salud", iconKey = "medical_services", isDefault = true, colorHex = "#EC4899", type = "EXPENSE"),
                CategoryEntity(id = 6, name = "Educación", iconKey = "school", isDefault = true, colorHex = "#3B82F6", type = "EXPENSE"),
                CategoryEntity(id = 7, name = "Servicios", iconKey = "receipt", isDefault = true, maxMonthlyBudget = 5000.0, colorHex = "#06B6D4", type = "EXPENSE"),
                CategoryEntity(id = 8, name = "Otros", iconKey = "category", isDefault = true, colorHex = "#6B7280", type = "EXPENSE"),
                CategoryEntity(id = 9, name = "Negocio", iconKey = "storefront", isDefault = true, colorHex = "#10B981", type = "INCOME"),
                CategoryEntity(id = 10, name = "Transferencia", iconKey = "swap_horiz", isDefault = true, colorHex = "#6366F1", type = "EXPENSE")
            )
            categoryDao.insertCategories(defaultCategories)
        }

        private suspend fun populateDefaultAccounts(accountDao: AccountDao) {
            val defaultAccounts = listOf(
                AccountEntity(
                    id = 1,
                    name = "Efectivo",
                    type = "CASH",
                    initialBalance = 0.0,
                    colorHex = "#4CAF50" // Verde
                ),
                AccountEntity(
                    id = 2,
                    name = "Cuenta bancaria",
                    type = "BANK",
                    initialBalance = 0.0,
                    colorHex = "#2196F3" // Azul
                ),
                AccountEntity(
                    id = 3,
                    name = "Tarjeta de débito",
                    type = "DEBIT",
                    initialBalance = 0.0,
                    colorHex = "#9C27B0" // Morado
                ),
                AccountEntity(
                    id = 4,
                    name = "Tarjeta de crédito",
                    type = "CREDIT",
                    initialBalance = 0.0,
                    colorHex = "#FF9800" // Naranja
                )
            )
            accountDao.insertAccounts(defaultAccounts)
        }
    }
}
