package com.voxapps.expenses.data

import com.voxapps.docread.ReceiptTotalRegexParser
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

/** Whether money left the account (a purchase/payment/transfer sent) or arrived (a refund, an
 *  incoming transfer, or a top-up) — every record is one or the other, defaulting to [OUTGOING]
 *  since that's overwhelmingly the common case for an expense tracker. */
enum class TransactionDirection { OUTGOING, INCOMING }

/**
 * A single expense. [totalAmount] is the only mandatory field.
 * [receiptImageName] stores the filename of the receipt photo in internal storage (filesDir/
 * receipts/) — kept here as a denormalized pointer for cheap reads (thumbnails, edit screen,
 * export/import, P2P sync), but the file's actual lifetime is owned by a corresponding
 * [com.voxapps.attachments.AttachmentEntity] row (recordType = [ExpensesAttachments.RECORD_TYPE],
 * source = [com.voxapps.attachments.AttachmentSource.SCANNED]) that [ExpensesRepository.addExpense]
 * inserts alongside this field — deletion of the record goes through that row's reference-counted
 * cleanup ([ExpensesRepository.deleteAttachmentsFor]), the same guarded path its other attachments
 * take, rather than a bespoke column-based check. A sync writes the name alone: neither the file nor
 * an attachment row comes with it.
 * [isStub] marks a record that nothing finished reading, so the user can retry or edit it manually: a
 * scan whose reply could not be used, kept with its photos (and their sibling raw-OCR-text files)
 * rather than lost, or a spoken expense whose text waits in [comments]. Not detected via
 * [title]/[totalAmount] matching, since [title] is a localized string captured at creation time and
 * would silently stop matching after a language change.
 * [createdAt] is the insertion timestamp of the device that made the record, distinct from [dateTime]
 * (the user-editable transaction date) — used by the import's "replace, not merge" logic to tell which
 * rows already existed when a backup was taken (safe to replace) from ones created since (must
 * survive). A value of 0 is older than every backup, so such a row is always safe to replace.
 * [uid]/[updatedAt] back the peer-to-peer sync merge (see :core:datahygiene's merge helper) — [uid]
 * is a stable cross-device identity generated once at creation (unlike [id], a local Room sequence
 * that means nothing on another phone), and [updatedAt] is bumped on every field-level edit so two
 * devices can resolve a conflicting edit by last-write-wins.
 * [source]/[manuallyEdited] feed [dataScore] (see ExpenseDataScore.kt) — which of two duplicate
 * candidates has the better data, for picking a merge winner instead of always trusting whichever
 * record arrived first.
 */
@Entity(
    tableName = "expenses",
    // (archivedAt, dateTime) serves the main list's shape — WHERE archivedAt IS NULL ordered by
    // dateTime — as one ordered walk instead of a scan-and-sort.
    indices = [Index("categoryId"), Index(value = ["uid"], unique = true), Index("archivedAt", "dateTime")]
)
data class Expense(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uid: String = UUID.randomUUID().toString(),
    val title: String? = null,
    val totalAmount: Double,
    // Invoice-only extras (see ReceiptTotalRegexParser): the balance carried from before this
    // document and the invoice's OWN charges. Null on every non-invoice record; [totalAmount] is
    // the grand total (largest labelled figure — what actually gets paid). The own-charges column is
    // named totalToPayAmount, though the grand total is what gets paid; only the Kotlin name says
    // what it holds.
    val previousBalanceAmount: Double? = null,
    @ColumnInfo(name = "totalToPayAmount") val invoiceOwnAmount: Double? = null,
    /**
     * The document's own three figures: what it charges before tax, the tax on it, and the total it
     * already carries in [totalAmount]. Null where the document did not separate them — most
     * receipts do not — and never derived, so their presence is what tells the edit screen there is
     * a breakdown worth showing.
     */
    val netAmount: Double? = null,
    val vatAmount: Double? = null,
    val currencyCode: String,
    val vendor: String? = null,
    /**
     * The account this went through, or the card it was made with — see [BankAccount].
     *
     * The only thing a record says about where the money came from. There is no bank beside it: a
     * bank is the name of an account, so the bank of a record is the name of the account it points
     * at, read through [com.voxapps.expenses.domain.accounts.BankAccountTree.bankNameFor] rather
     * than stored twice. Null is ordinary — a payment in cash went through nothing.
     */
    val bankAccountId: Long? = null,
    /**
     * Who this paid, where the record is a bank transaction — see [Recipient].
     *
     * The pointer IS the transaction flag: a record with a recipient is a transaction, one without
     * is not, and no second flag exists to disagree with it. The counterparty's name is the row's,
     * read through the link rather than stored twice — the same rule [bankAccountId] follows for
     * the bank. Null is the ordinary case: a shop purchase has a vendor, not a recipient.
     */
    val recipientId: Long? = null,
    /**
     * Where each field's value came from, as `field:origin` pairs — see
     * [com.voxapps.recordflow.FieldOrigin] and [ExpenseOrigins].
     *
     * Written by whatever made the record, because that is the only moment it is known. A field
     * missing from here has no claim attached to it, which is the ordinary case for a record typed
     * by hand: nothing about it needs explaining.
     */
    val originsJson: String? = null,
    val location: String? = null,
    val dateTime: Long,
    val comments: String? = null,
    @ColumnInfo(name = "categoryId") val categoryId: Long? = null,
    val direction: TransactionDirection = TransactionDirection.OUTGOING,
    val receiptImageName: String? = null,
    val isStub: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val source: ExpenseSource = ExpenseSource.MANUAL,
    val manuallyEdited: Boolean = false,

    /**
     * Which paired device this record arrived from, or null for one made here.
     *
     * Stamped when a peer-to-peer sync merge INSERTS the row, and no later merge rewrites it — an
     * update from the peer changes what the record says, not where it came from, and the stamp itself
     * never travels on the sync wire. A restore puts back the one that the backup holds.
     * [originDeviceName] is the peer's self-declared display name at stamp time, denormalized so lists
     * and filters need no registry lookup.
     */
    val originDeviceId: String? = null,
    val originDeviceName: String? = null,

    /**
     * When this record was put out of the way, or null while it is part of the ledger.
     *
     * Archiving is the answer to a record that should stop counting without being destroyed: it
     * leaves every list, every total and every budget, and it keeps everything it said. The moment
     * rather than a flag, because the archive can be set to empty itself after a while and "a while"
     * has to be measured from something.
     */
    val archivedAt: Long? = null
)
