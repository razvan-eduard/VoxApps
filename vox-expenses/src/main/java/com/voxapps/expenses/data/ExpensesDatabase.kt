package com.voxapps.expenses.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.migration.Migration
import com.voxapps.attachments.AttachmentDao
import com.voxapps.datahygiene.CategoryFallback
import com.voxapps.datahygiene.NameCasing
import com.voxapps.attachments.AttachmentEntity
import com.voxapps.attachments.AttachmentSource
import com.voxapps.fieldmemory.LearnedFieldCorrection
import com.voxapps.fieldmemory.LearnedFieldCorrectionDao
import com.voxapps.ipc.PendingLlmRequestDao
import com.voxapps.ipc.PendingLlmRequestEntity
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities = [Expense::class, Category::class, ExpenseLineItem::class, SpendingLimit::class,
        ExpenseTombstone::class, PendingLlmRequestEntity::class,
        AttachmentEntity::class, DuplicateRuleEntity::class, com.voxapps.suggestions.FieldSuggestion::class,
        LearnedFieldCorrection::class, RemapRuleEntity::class, RemapPatternSighting::class,
        RecurringPayment::class, BankAccount::class, AccountBudget::class, Recipient::class],
    version = 43,
    exportSchema = false
)
@TypeConverters(ExpensesConverters::class)
abstract class ExpensesDatabase : RoomDatabase() {
    abstract fun expenseDao(): ExpenseDao
    abstract fun categoryDao(): CategoryDao
    abstract fun expenseLineItemDao(): ExpenseLineItemDao
    abstract fun spendingLimitDao(): SpendingLimitDao
    abstract fun recurringPaymentDao(): RecurringPaymentDao
    abstract fun bankAccountDao(): BankAccountDao
    abstract fun accountBudgetDao(): AccountBudgetDao
    abstract fun recipientDao(): RecipientDao
    abstract fun remapRuleDao(): RemapRuleDao
    abstract fun remapPatternSightingDao(): RemapPatternSightingDao
    abstract fun pendingLlmRequestDao(): PendingLlmRequestDao
    abstract fun attachmentDao(): AttachmentDao
    abstract fun duplicateRuleDao(): DuplicateRuleDao
    abstract fun fieldSuggestionDao(): com.voxapps.suggestions.FieldSuggestionDao
    abstract fun learnedFieldCorrectionDao(): LearnedFieldCorrectionDao

    companion object {
        @Volatile private var instance: ExpensesDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expense_line_items ADD COLUMN netAmount REAL")
                db.execSQL("ALTER TABLE expense_line_items ADD COLUMN vatAmount REAL")
                db.execSQL("ALTER TABLE expense_line_items ADD COLUMN grossAmount REAL")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN receiptImageName TEXT")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN isStub INTEGER NOT NULL DEFAULT 0")
            }
        }

        // Fills in 0, deliberately, not System.currentTimeMillis(): a MERGE import deletes the rows
        // whose createdAt is not after the backup's exported_at, and 0 <= any real one, so the rows it
        // finds stay replaceable. With "now" they would count as newer than a backup taken ahead of
        // the upgrade, and a restore of that backup would add their copies beside them (see the
        // exported_at comment in ExpensesExportImportHandler's import()).
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE spending_limits ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        // Backs the peer-to-peer sync merge (see Expense's doc comment): every existing row needs a
        // distinct stable uid, not the shared '' the ADD COLUMN default leaves behind. SQLite has no
        // UUID() builtin, so this generates a v4-shaped id per row directly in SQL — randomblob()/
        // random() are re-evaluated for every row an unfiltered UPDATE touches, unlike a Kotlin-side
        // loop this needs no separate SELECT-then-N-UPDATEs round trip.
        private const val SQL_GENERATE_UUID = """
            lower(hex(randomblob(4))) || '-' || lower(hex(randomblob(2))) || '-4' ||
            substr(lower(hex(randomblob(2))), 2) || '-' ||
            substr('89ab', abs(random()) % 4 + 1, 1) || substr(lower(hex(randomblob(2))), 2) ||
            '-' || lower(hex(randomblob(6)))
        """

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN uid TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE expenses ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE expenses SET uid = $SQL_GENERATE_UUID WHERE uid = ''")
                db.execSQL("UPDATE expenses SET updatedAt = createdAt WHERE updatedAt = 0")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_expenses_uid ON expenses(uid)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS expense_tombstones (uid TEXT NOT NULL PRIMARY KEY, deletedAt INTEGER NOT NULL)"
                )
            }
        }

        // Without this column a row can only be an outgoing expense, so this backfill is exact rather
        // than a best-effort guess.
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN direction TEXT NOT NULL DEFAULT 'OUTGOING'")
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS merchant_category_memory (" +
                        "vendorKey TEXT NOT NULL PRIMARY KEY, " +
                        "categoryId INTEGER NOT NULL, " +
                        "consecutiveCount INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
            }
        }

        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS pending_llm_requests (" +
                        "requestId TEXT NOT NULL PRIMARY KEY, " +
                        "payloadJson TEXT NOT NULL, " +
                        "targetPackage TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "attemptCount INTEGER NOT NULL, " +
                        "lastAttemptAt INTEGER NOT NULL)"
                )
            }
        }

        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS attachments (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "recordType TEXT NOT NULL, " +
                        "recordId INTEGER NOT NULL, " +
                        "fileName TEXT NOT NULL, " +
                        "source TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_attachments_recordType_recordId ON attachments(recordType, recordId)"
                )
            }
        }

        // Seeds two default rules into the rule engine's table: both ask for the same amount,
        // currency and direction inside the time window, one for a matching title on top and the
        // other for a matching vendor, each compared fuzzily — see ExpenseRuleFields for what each
        // fieldId means. Each is an AND rule, and the two are OR'd together unless the user sets the
        // combinator of the rule set to AND.
        private fun seedDefaultDuplicateRules(db: SupportSQLiteDatabase) {
            db.execSQL(
                "INSERT INTO duplicate_rules (name, fieldIds, combinator, enabled, sortOrder, appliesAutomatically, fuzzyMatchEnabled) VALUES " +
                    "('Same amount & title', 'totalAmount,currencyCode,direction,dateTime,title', 'AND', 1, 0, 1, 1)"
            )
            db.execSQL(
                "INSERT INTO duplicate_rules (name, fieldIds, combinator, enabled, sortOrder, appliesAutomatically, fuzzyMatchEnabled) VALUES " +
                    "('Same amount & vendor', 'totalAmount,currencyCode,direction,dateTime,vendor', 'AND', 1, 1, 1, 1)"
            )
        }

        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS duplicate_rules (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "name TEXT NOT NULL, " +
                        "fieldIds TEXT NOT NULL, " +
                        "combinator TEXT NOT NULL, " +
                        "enabled INTEGER NOT NULL, " +
                        "sortOrder INTEGER NOT NULL)"
                )
            }
        }

        // Adds two switches to each rule: whether it applies automatically at insert time, on top of
        // the manual and the scheduled check, and whether its string fields fuzzy-match.
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE duplicate_rules ADD COLUMN appliesAutomatically INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE duplicate_rules ADD COLUMN fuzzyMatchEnabled INTEGER NOT NULL DEFAULT 1")
                // MIGRATION_10_11 creates the table empty, and the seed names both columns added here,
                // so this is the first step of the chain that can run it. Only into an empty table: one
                // that holds rules is left as it is, so none is doubled.
                val cursor = db.query("SELECT COUNT(*) FROM duplicate_rules")
                val isEmpty = cursor.use { it.moveToFirst() && it.getInt(0) == 0 }
                if (isEmpty) seedDefaultDuplicateRules(db)
            }
        }

        // Feeds Expense.dataScore() (see ExpenseDataScore.kt) — which of two duplicate candidates has
        // the better data, for picking a merge winner instead of always trusting whichever record
        // arrived first. The rows it finds get MANUAL/false: a record of unknown source ranks with the
        // typed ones, and none of them counts as edited by hand.
        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN source TEXT NOT NULL DEFAULT 'MANUAL'")
                db.execSQL("ALTER TABLE expenses ADD COLUMN manuallyEdited INTEGER NOT NULL DEFAULT 0")
            }
        }

        // One row per expense with the values that a rescan proposes for its fields. MIGRATION_26_27
        // moves these rows into field_suggestions, one per field, and drops this table.
        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS pending_field_suggestions (" +
                        "expenseId INTEGER NOT NULL PRIMARY KEY, " +
                        "title TEXT, vendor TEXT, bank TEXT, totalAmount REAL, currencyCode TEXT, " +
                        "category TEXT, location TEXT, dateTime INTEGER)"
                )
            }
        }

        // The line items that a rescan proposes, kept beside the other proposed fields and reviewed
        // like them. Written straight to the record they would not show on an ExpenseEditScreen that is
        // already open, since it holds its line items as a local snapshot.
        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE pending_field_suggestions ADD COLUMN itemsJson TEXT")
            }
        }

        // Lets several photos captured/picked in one burst/selection be tied together as a single
        // multi-page document (see AttachmentEntity's doc comment). The rows it finds get a null
        // groupId, which means "a group of one".
        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE attachments ADD COLUMN groupId TEXT")
                db.execSQL("ALTER TABLE attachments ADD COLUMN groupOrder INTEGER NOT NULL DEFAULT 0")
            }
        }

        // Lets a line-items rescan suggestion remember which attachment group (if any) triggered it,
        // so dismissing the suggestion can also remove the scan that produced it instead of leaving
        // the photos permanently attached with no suggestion left to apply them from.
        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE pending_field_suggestions ADD COLUMN sourceGroupId TEXT")
            }
        }

        // No schema change. A scanned receipt's file lifetime is tracked by a row in `attachments`
        // (source=SCANNED), same as every other attachment, and Expense.receiptImageName is a
        // denormalized pointer beside it. Adds that row for each expense that names a receipt, so its
        // file gets the same reference-counted delete protection.
        private val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "INSERT INTO attachments (recordType, recordId, fileName, source, createdAt) " +
                        "SELECT '${ExpensesAttachments.RECORD_TYPE}', id, receiptImageName, " +
                        "'${AttachmentSource.SCANNED}', createdAt FROM expenses WHERE receiptImageName IS NOT NULL"
                )
            }
        }

        // Backs the word-level correction memory (see LearnedFieldCorrection in :core:fieldmemory);
        // pending_field_suggestions gains a comments column because a correction can target the
        // comments field, for which the table has none.
        private val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS learned_field_corrections (" +
                        "garbageKey TEXT NOT NULL PRIMARY KEY, " +
                        "fix TEXT NOT NULL, " +
                        "consecutiveCount INTEGER NOT NULL, " +
                        "quarantined INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL("ALTER TABLE pending_field_suggestions ADD COLUMN comments TEXT")
            }
        }

        // The re-map rule engine's table (see RemapRuleEntity) absorbs merchant_category_memory:
        // every learned vendor→category row becomes a LEARNED rule with match={vendor} and
        // set={categoryId}, count carried, so nothing the user taught is forgotten. The row
        // transform runs in Kotlin with org.json doing the encoding — vendorKey is free text, and
        // JSON-escaping it in SQL string functions is exactly the kind of almost-right that
        // corrupts one row in a thousand.
        private val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS remap_rules (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "name TEXT NOT NULL, " +
                        "matchJson TEXT NOT NULL, " +
                        "setJson TEXT NOT NULL, " +
                        "origin TEXT NOT NULL, " +
                        "consecutiveCount INTEGER NOT NULL, " +
                        "enabled INTEGER NOT NULL, " +
                        "sortOrder INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                val cursor = db.query("SELECT vendorKey, categoryId, consecutiveCount, updatedAt FROM merchant_category_memory")
                cursor.use {
                    while (it.moveToNext()) {
                        val vendorKey = it.getString(0)
                        val match = org.json.JSONObject().put("vendor", vendorKey).toString()
                        val set = org.json.JSONObject().put("categoryId", it.getLong(1).toString()).toString()
                        db.execSQL(
                            "INSERT INTO remap_rules (name, matchJson, setJson, origin, consecutiveCount, enabled, sortOrder, updatedAt) " +
                                "VALUES (?, ?, ?, 'LEARNED', ?, 1, 0, ?)",
                            arrayOf(vendorKey, match, set, it.getInt(2), it.getLong(3))
                        )
                    }
                }
                db.execSQL("DROP TABLE merchant_category_memory")
            }
        }

        // Per-match-field fuzziness for re-map rules (see RemapRuleEntity.fuzzJson). The rules it
        // finds get '{}', i.e. exact matching.
        private val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE remap_rules ADD COLUMN fuzzJson TEXT NOT NULL DEFAULT '{}'")
            }
        }

        /**
         * A category for records nothing classified, and it becomes the fallback.
         *
         * Every capture with no opinion about its category takes the fallback, so whatever holds
         * that role is stamped on a great many records that have nothing to do with it — and
         * afterwards a stamped record cannot be told from one that genuinely belongs there. A
         * fallback naming its own emptiness is the only one that stays honest at that volume.
         *
         * It takes the role unconditionally, including from a category that already held it: any
         * category with a meaning of its own is the wrong answer to "nothing chose one". Position -1
         * so it also wins the ordering fallback where no category carries the star, and grey rather
         * than a hue because it is the absence of a category rather than one more of them. Moving the
         * star elsewhere is one tap in Categories.
         */
        private fun seedUncategorised(db: SupportSQLiteDatabase) {
            // Exactly one carries the star, and a moment with none is as illegal as a moment with
            // two — which is why the statements come as a set from the one place that defines what
            // a fallback category is.
            CategoryFallback.seedStatements(createdAt = System.currentTimeMillis())
                .forEach { db.execSQL(it) }
        }

        /**
         * The bank leaves the record entirely — see [BankAccount].
         *
         * A record points at the account it went through, and the bank is that account's name; a
         * column beside the pointer is the same answer written a second time, in a place that can
         * disagree with the first. MIGRATION_38_39 links each record that carries a name and no
         * account, but only where exactly one account has that name: a record that it leaves unlinked
         * loses the name here, and so does one whose account has another name or none.
         *
         * SQLite cannot drop a column here, so the table is rebuilt: every column but that one,
         * copied across, and both indices put back exactly as Room declares them.
         */
        private val MIGRATION_39_40 = object : Migration(39, 40) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE expenses_new (id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, uid TEXT NOT NULL, title TEXT, totalAmount REAL NOT NULL, previousBalanceAmount REAL, totalToPayAmount REAL, netAmount REAL, vatAmount REAL, currencyCode TEXT NOT NULL, vendor TEXT, bankAccountId INTEGER, originsJson TEXT, location TEXT, dateTime INTEGER NOT NULL, comments TEXT, categoryId INTEGER, direction TEXT NOT NULL, receiptImageName TEXT, isStub INTEGER NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, source TEXT NOT NULL, manuallyEdited INTEGER NOT NULL, archivedAt INTEGER)" )
                db.execSQL("INSERT INTO expenses_new (id, uid, title, totalAmount, previousBalanceAmount, totalToPayAmount, netAmount, vatAmount, currencyCode, vendor, bankAccountId, originsJson, location, dateTime, comments, categoryId, direction, receiptImageName, isStub, createdAt, updatedAt, source, manuallyEdited, archivedAt) SELECT id, uid, title, totalAmount, previousBalanceAmount, totalToPayAmount, netAmount, vatAmount, currencyCode, vendor, bankAccountId, originsJson, location, dateTime, comments, categoryId, direction, receiptImageName, isStub, createdAt, updatedAt, source, manuallyEdited, archivedAt FROM expenses")
                db.execSQL("DROP TABLE expenses")
                db.execSQL("ALTER TABLE expenses_new RENAME TO expenses")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_expenses_categoryId ON expenses (categoryId)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_expenses_uid ON expenses (uid)")
            }
        }

        /**
         * Transactions gain their counterparty: a `recipients` list (see [Recipient]) and a pointer
         * on the record. The pointer is the whole flag — an expense with a recipientId IS a
         * transaction — so nothing else is added to `expenses`, on the same store-the-link,
         * derive-the-name principle the previous migration enforced for banks.
         */
        private val MIGRATION_40_41 = object : Migration(40, 41) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS recipients (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "name TEXT NOT NULL, " +
                        "bankName TEXT, " +
                        "iban TEXT, " +
                        "createdAt INTEGER NOT NULL, " +
                        "autoCreated INTEGER NOT NULL, " +
                        "archived INTEGER NOT NULL)"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_recipients_iban ON recipients (iban)")
                db.execSQL("ALTER TABLE expenses ADD COLUMN recipientId INTEGER")
            }
        }

        /** The index the main list's shape wants: archivedAt IS NULL, ordered by dateTime — one
         *  ordered walk instead of a scan-and-sort, and the same walk a paging window steps. */
        private val MIGRATION_41_42 = object : Migration(41, 42) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_expenses_archivedAt_dateTime " +
                        "ON expenses (archivedAt, dateTime)"
                )
            }
        }

        /**
         * Record provenance and provenance-aware budgets — see [Expense.originDeviceId] and
         * [SpendingLimit.ownDeviceOnly]. The rows it finds get a null origin, which reads as "made
         * here", and the limits it finds get own-device-only, which counts every one of those rows.
         */
        private val MIGRATION_42_43 = object : Migration(42, 43) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN originDeviceId TEXT")
                db.execSQL("ALTER TABLE expenses ADD COLUMN originDeviceName TEXT")
                db.execSQL("ALTER TABLE spending_limits ADD COLUMN ownDeviceOnly INTEGER NOT NULL DEFAULT 1")
            }
        }

        /**
         * A bank stops being a thing of its own: it is the name of an account whose number may not
         * be known yet — see [BankAccount].
         *
         * Two halves. The number stops being required, which SQLite can only do by rebuilding the
         * table; then every bank a record ever named becomes the account it always was, and the
         * records that named it point at it. Linking only where exactly one account carries that
         * name, because two accounts at one bank is a real ambiguity and picking either would file
         * half the records against the wrong one — the same rule the reader itself follows.
         */
        private val MIGRATION_38_39 = object : Migration(38, 39) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE bank_accounts_new (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "digits TEXT, " +
                        "kind TEXT, " +
                        "parentId INTEGER, " +
                        "label TEXT, " +
                        "currencyCode TEXT NOT NULL, " +
                        "bankName TEXT, " +
                        "icon TEXT, " +
                        "createdAt INTEGER NOT NULL, " +
                        "autoCreated INTEGER NOT NULL, " +
                        "archived INTEGER NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO bank_accounts_new (id, digits, kind, parentId, label, currencyCode, " +
                        "bankName, icon, createdAt, autoCreated, archived) " +
                        "SELECT id, digits, kind, parentId, label, currencyCode, bankName, icon, " +
                        "createdAt, autoCreated, archived FROM bank_accounts"
                )
                db.execSQL("DROP TABLE bank_accounts")
                db.execSQL("ALTER TABLE bank_accounts_new RENAME TO bank_accounts")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_bank_accounts_digits ON bank_accounts (digits)")

                val now = System.currentTimeMillis()
                // The currency of the newest record naming that bank: the account has to have one,
                // and what its own records were written in is the only evidence there is.
                db.execSQL(
                    "INSERT INTO bank_accounts (digits, kind, parentId, label, currencyCode, bankName, " +
                        "icon, createdAt, autoCreated, archived) " +
                        "SELECT NULL, NULL, NULL, NULL, " +
                        "COALESCE((SELECT x.currencyCode FROM expenses x " +
                        "  WHERE LOWER(TRIM(x.bank)) = LOWER(TRIM(e.bank)) ORDER BY x.dateTime DESC LIMIT 1), ''), " +
                        "TRIM(e.bank), NULL, $now, 1, 0 " +
                        "FROM (SELECT DISTINCT bank FROM expenses " +
                        "      WHERE bank IS NOT NULL AND TRIM(bank) != '') e " +
                        "WHERE NOT EXISTS (SELECT 1 FROM bank_accounts a " +
                        "  WHERE a.parentId IS NULL AND LOWER(TRIM(a.bankName)) = LOWER(TRIM(e.bank)))"
                )
                db.execSQL(
                    "UPDATE expenses SET bankAccountId = (" +
                        "  SELECT a.id FROM bank_accounts a " +
                        "  WHERE a.parentId IS NULL AND LOWER(TRIM(a.bankName)) = LOWER(TRIM(expenses.bank))) " +
                        "WHERE bankAccountId IS NULL AND bank IS NOT NULL AND TRIM(bank) != '' " +
                        "AND (SELECT COUNT(*) FROM bank_accounts a " +
                        "     WHERE a.parentId IS NULL AND LOWER(TRIM(a.bankName)) = LOWER(TRIM(expenses.bank))) = 1"
                )
            }
        }

        /** Records put out of the way rather than destroyed — see [Expense.archivedAt]. */
        private val MIGRATION_37_38 = object : Migration(37, 38) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN archivedAt INTEGER")
            }
        }

        /** Where a record's fields came from — see [Expense.originsJson]. */
        private val MIGRATION_36_37 = object : Migration(36, 37) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN originsJson TEXT")
            }
        }

        /** A card that has been replaced is kept and stopped being offered — see
         *  [BankAccount.archived]. */
        private val MIGRATION_35_36 = object : Migration(35, 36) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE bank_accounts ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** What there is to spend on an account, per currency it holds — see [AccountBudget]. */
        private val MIGRATION_34_35 = object : Migration(34, 35) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS account_budgets (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "accountId INTEGER NOT NULL, " +
                        "currencyCode TEXT NOT NULL, " +
                        "amount REAL NOT NULL, " +
                        "mode TEXT NOT NULL, " +
                        "period TEXT NOT NULL, " +
                        "startedAt INTEGER NOT NULL, " +
                        "reconciledAt INTEGER, " +
                        "reconciledRemaining REAL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_account_budgets_accountId_currencyCode " +
                        "ON account_budgets(accountId, currencyCode)"
                )
            }
        }

        /** Whether a rule asks to be told when it fires — see [RemapRuleEntity.alertEnabled]. */
        private val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE remap_rules ADD COLUMN alertEnabled INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** What a proposal's records had in common besides the merchant, kept so the editor can
         *  offer it — see [RemapRuleEntity.suggestJson]. */
        private val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE remap_rules ADD COLUMN suggestJson TEXT NOT NULL DEFAULT '{}'")
                db.execSQL("ALTER TABLE remap_pattern_sightings ADD COLUMN observedJson TEXT NOT NULL DEFAULT '{}'")
            }
        }

        /**
         * Cards and accounts money moves through, and the link from a record to one.
         *
         * The digits are unique: two rows for one card would let the same account collect records
         * under both, and nothing downstream could tell they were the same. See [BankAccount] for
         * why a card is held by its tail rather than in full, and for the one optional level of
         * nesting a card may sit at under an account.
         */
        private val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS bank_accounts (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "digits TEXT NOT NULL, " +
                        "kind TEXT NOT NULL, " +
                        "parentId INTEGER, " +
                        "label TEXT, " +
                        "currencyCode TEXT NOT NULL, " +
                        "bankName TEXT, " +
                        "icon TEXT, " +
                        "createdAt INTEGER NOT NULL, " +
                        "autoCreated INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_bank_accounts_digits ON bank_accounts(digits)")
                db.execSQL("ALTER TABLE expenses ADD COLUMN bankAccountId INTEGER")
            }
        }

        /** A category may carry a short piece of text identifying it — see [Category.icon]. */
        private val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE categories ADD COLUMN icon TEXT")
            }
        }

        /**
         * The fallback category and the casing of every category name, applied a second time.
         *
         * Over an unchanged table neither step changes anything: the insert is conditional on the
         * row's absence, the star goes to the same row, and a cased name cases to itself. A star that
         * the user moved goes back to the seeded category — see [CategoryFallback.seedStatements].
         */
        private val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                seedUncategorised(db)
                titleCaseCategories(db)
            }
        }

        private val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                seedUncategorised(db)
                titleCaseCategories(db)
            }
        }

        /**
         * Existing names take the shape new ones are written in.
         *
         * In Kotlin rather than SQL because SQLite's `upper`/`lower` only know ASCII, and every
         * Romanian name carrying a diacritic would come back mangled — a category renamed wrongly is
         * worse than one cased inconsistently. A name that would collide with one already there is
         * left as it is: merging two categories moves records between them, which is the auto-merge
         * screen's job and not something a migration should do behind someone's back.
         */
        private fun titleCaseCategories(db: SupportSQLiteDatabase) {
            val renames = mutableListOf<Pair<Long, String>>()
            db.query("SELECT id, name FROM categories").use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val name = cursor.getString(1) ?: continue
                    val cased = NameCasing.titleCased(name) ?: continue
                    if (cased != name) renames += id to cased
                }
            }
            for ((id, cased) in renames) {
                val taken = db.query("SELECT COUNT(*) FROM categories WHERE name = ?", arrayOf<Any>(cased))
                    .use { it.moveToFirst() && it.getInt(0) > 0 }
                if (!taken) db.execSQL("UPDATE categories SET name = ? WHERE id = ?", arrayOf<Any>(cased, id))
            }
        }

        private val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                seedUncategorised(db)
            }
        }

        /**
         * The per-expense suggestion row becomes one row per suggested field.
         *
         * Carried across rather than dropped: a rescan someone has not looked at yet is exactly the
         * thing this table exists to hold, and losing it on an upgrade would lose the photographs'
         * only remaining purpose too — the source tag is what ties a suggestion to them, so that they
         * can go with it. Every column becomes a key, `NULL`s excepted; a row that holds nothing but
         * its id carries nothing over.
         */
        private val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS field_suggestions (" +
                        "recordId INTEGER NOT NULL, fieldKey TEXT NOT NULL, value TEXT, " +
                        "sourceTag TEXT, PRIMARY KEY(recordId, fieldKey))"
                )
                val columns = listOf(
                    "title" to "title", "vendor" to "vendor", "bank" to "bank",
                    "totalAmount" to "totalAmount", "currencyCode" to "currencyCode",
                    "category" to "category", "location" to "location",
                    "dateTime" to "dateTime", "comments" to "comments", "itemsJson" to "items"
                )
                for ((column, key) in columns) {
                    db.execSQL(
                        "INSERT OR REPLACE INTO field_suggestions (recordId, fieldKey, value, sourceTag) " +
                            "SELECT expenseId, '" + key + "', CAST(" + column + " AS TEXT), sourceGroupId " +
                            "FROM pending_field_suggestions WHERE " + column + " IS NOT NULL"
                    )
                }
                db.execSQL("DROP TABLE IF EXISTS pending_field_suggestions")
            }
        }

        private val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS recurring_payments (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "vendorKey TEXT NOT NULL, vendorLabel TEXT NOT NULL, " +
                        "frequency TEXT NOT NULL, interval INTEGER NOT NULL, " +
                        "dueDayOfMonth INTEGER NOT NULL, expectedAmount REAL, currency TEXT, " +
                        "categoryId INTEGER, lastSeenAt INTEGER NOT NULL, " +
                        "occurrences INTEGER NOT NULL, missedCycles INTEGER NOT NULL, " +
                        "confirmedAt INTEGER, notifiedForDueAt INTEGER, " +
                        "dismissed INTEGER NOT NULL, createdAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_recurring_payments_vendorKey ON recurring_payments (vendorKey)")
            }
        }

        /** The net and the tax that a document states, beside its total — see [Expense.netAmount]. */
        private val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN netAmount REAL")
                db.execSQL("ALTER TABLE expenses ADD COLUMN vatAmount REAL")
            }
        }

        /**
         * The fallback category — see [Category.isDefault]. The lowest-positioned category gets the
         * flag, so an install that has categories has a fallback without anybody visiting Settings.
         */
        private val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE categories ADD COLUMN isDefault INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "UPDATE categories SET isDefault = 1 WHERE id = " +
                        "(SELECT id FROM categories ORDER BY position ASC, id ASC LIMIT 1)"
                )
            }
        }

        // Invoice-only extra totals (see Expense.previousBalanceAmount/invoiceOwnAmount).
        private val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN previousBalanceAmount REAL")
                db.execSQL("ALTER TABLE expenses ADD COLUMN totalToPayAmount REAL")
            }
        }

        // Keeps the USER rules, and turns a LEARNED one with a streak of 3 or more into a plain USER
        // rule, which applies whatever its streak was. One with a shorter streak is dropped, and the
        // streak column goes too. Table rebuilt (SQLite can't drop a column here), also shedding the
        // DEFAULT clause of fuzzJson so the table matches the entity declaration exactly. Creates the
        // table that proposals are drafted from as well (see RemapPatternSighting).
        private val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS remap_rules_new (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "name TEXT NOT NULL, " +
                        "matchJson TEXT NOT NULL, " +
                        "setJson TEXT NOT NULL, " +
                        "origin TEXT NOT NULL, " +
                        "enabled INTEGER NOT NULL, " +
                        "sortOrder INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL, " +
                        "fuzzJson TEXT NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO remap_rules_new (id, name, matchJson, setJson, origin, enabled, sortOrder, updatedAt, fuzzJson) " +
                        "SELECT id, name, matchJson, setJson, 'USER', enabled, sortOrder, updatedAt, fuzzJson " +
                        "FROM remap_rules WHERE origin = 'USER' OR consecutiveCount >= 3"
                )
                db.execSQL("DROP TABLE remap_rules")
                db.execSQL("ALTER TABLE remap_rules_new RENAME TO remap_rules")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS remap_pattern_sightings (" +
                        "patternKey TEXT NOT NULL, " +
                        "recordId INTEGER NOT NULL, " +
                        "fieldId TEXT NOT NULL, " +
                        "beforeText TEXT NOT NULL, " +
                        "afterText TEXT NOT NULL, " +
                        "setFieldId TEXT NOT NULL, " +
                        "setValue TEXT NOT NULL, " +
                        "companionsJson TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "PRIMARY KEY(patternKey, recordId))"
                )
            }
        }

        fun get(context: Context): ExpensesDatabase = instance ?: synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }

        private fun build(context: Context): ExpensesDatabase {
            System.loadLibrary("sqlcipher")
            val factory = SupportOpenHelperFactory(DbKey.getOrCreatePassphrase(context))
            return Room.databaseBuilder(context, ExpensesDatabase::class.java, "vox-expenses.db")
                .openHelperFactory(factory)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26, MIGRATION_26_27, MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30, MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37, MIGRATION_37_38, MIGRATION_38_39, MIGRATION_39_40, MIGRATION_40_41, MIGRATION_41_42, MIGRATION_42_43)
                // A brand-new install never runs a Migration (Room creates the full current schema
                // directly from the @Entity annotations) — this seeds the same default rules for that
                // path too, so a fresh install and an upgraded one both start with working duplicate
                // protection instead of only the latter getting it.
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        super.onCreate(db)
                        seedDefaultDuplicateRules(db)
                        // Same reason: a first record with nothing to classify it should land
                        // somewhere that says so, not on whichever category was created first.
                        seedUncategorised(db)
                    }
                })
                .build()
        }
    }
}
