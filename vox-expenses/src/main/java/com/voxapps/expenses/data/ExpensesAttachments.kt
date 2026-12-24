package com.voxapps.expenses.data

/** Shared constants for the generic per-expense attachments feature (see :core:attachments) — kept
 *  in one place since the dir name/authority/record-type tag need to match exactly wherever they're
 *  used. The photo that `Expense.receiptImageName` names lives in its own `filesDir/receipts/` dir
 *  (not [DIR], which holds manually-added attachments and the pages of a scan). That field caches the
 *  filename for cheap reads — but the photo's row in the shared `attachments` table (tagged
 *  [com.voxapps.attachments.AttachmentSource.SCANNED]) is what the deletion logic keys off of for
 *  reference-counted cleanup. See [ExpensesRepository.deleteAttachmentsFor]. */
object ExpensesAttachments {
    const val DIR = "attachments"
    /** The receipt photo store under `filesDir` — [DIR]'s sibling. */
    const val RECEIPTS_DIR = "receipts"
    const val FILE_PROVIDER_AUTHORITY = "com.voxapps.expenses.fileprovider"
    const val RECORD_TYPE = "expense"
}
