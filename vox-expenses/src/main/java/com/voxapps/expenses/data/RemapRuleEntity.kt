package com.voxapps.expenses.data

import com.voxapps.datahygiene.RemapCondition
import com.voxapps.datahygiene.RemapOp
import com.voxapps.datahygiene.RemapTrigger
import org.json.JSONArray
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import com.voxapps.datahygiene.RemapRule
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject

/**
 * A re-map rule (see [com.voxapps.datahygiene.RemapEngine]): WHEN every condition of one group of the
 * trigger holds THEN the set fields are written onto a newly captured expense. [matchJson] is the
 * trigger, a list of groups of conditions (see [RemapConditionsJson]); [setJson] is a flat org.json
 * object of fieldId → value ([ExpenseRemapFields] ids). Both are encoded in a sorted order so equal
 * content always produces equal strings — the equality of [matchJson] is how a proposal checks
 * whether a rule for its trigger already exists. Persisted here (not `:core:datahygiene`) because Room
 * entities aren't shared across app databases in this codebase — each app owns its own table, same
 * as [DuplicateRuleEntity].
 *
 * [origin] records who wrote the row: [ORIGIN_USER] is a rule authored in the rule editor, or one
 * that a migration or a restore converted from a learned row; [ORIGIN_PROPOSED] is one the app wrote.
 * [ExpensesRepository.recordRemapPatternSightings] drafts it DISABLED from a repeated edit pattern,
 * and it never acts until a human reviews and enables it; [ExpensesRepository.addAcceptedRename]
 * writes it ENABLED, since the user has just accepted that rename. That is the entire authority
 * model: the machine drafts, only the user activates. A rule applies exactly when [enabled],
 * regardless of origin.
 */
@Entity(tableName = "remap_rules")
data class RemapRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val matchJson: String,
    val setJson: String,
    val origin: String,
    val enabled: Boolean = true,
    val sortOrder: Int = 0,
    val updatedAt: Long,
    /** fieldId → fuzziness level (1..3) for every condition on that field that carries none of its
     *  own; absent = exact. The rule editor stores the level in the condition and empties this map,
     *  so it holds levels only for a rule stored without them. Proposals always start exact. */
    val fuzzJson: String = "{}",
    /**
     * fieldId → value the records behind a proposal all carried, offered in the editor as one tap
     * that narrows the trigger. Filled by [ExpensesRepository.recordRemapPatternSightings]; a restore
     * carries it over.
     *
     * A drafted rule triggers on the merchant alone, because that is the one thing a later capture
     * is certain to arrive with. Everything else those records had in common is a real narrowing
     * somebody might want — the same shop only when the card was that one — but guessing which is
     * meant would put conditions into a rule nobody wrote. Offering them costs a tap and leaves the
     * decision where it belongs.
     */
    val suggestJson: String = "{}",
    /**
     * Whether the rule asks to be told when it fires.
     *
     * An effect beside the fields it writes, not instead of them: a rule may rewrite, may alert, or
     * may do both, and one that only alerts leaves the record exactly as captured. What it costs to
     * say is a switch; what it buys is the standing request to hear about a payment over a figure,
     * which no amount of field rewriting can express.
     */
    val alertEnabled: Boolean = false
) {
    fun toRemapRule(): RemapRule {
        // The column holds one level per field, while a condition can carry a level of its own. The
        // stored map answers for every condition on that field that carries none.
        val levels = RemapRuleJson.decode(fuzzJson).mapNotNull { (k, v) ->
            v.toIntOrNull()?.takeIf { it > 0 }?.let { k to it }
        }.toMap()
        val groups = RemapConditionsJson.decode(matchJson, levels)
        return RemapRule(
            id = id,
            trigger = RemapTrigger(groups),
            set = RemapRuleJson.decode(setJson),
            sortOrder = sortOrder,
            alert = alertEnabled
        )
    }

    companion object {
        const val ORIGIN_USER = "USER"
        const val ORIGIN_PROPOSED = "PROPOSED"
    }
}

/**
 * One record's contribution to an edit pattern: the user saved [recordId] with the changes in
 * [companionsJson] (set-field id → set value). The pattern is about the vendor that the record had
 * before the save: [fieldId] is the vendor field, and [beforeText] and [afterText] both hold that
 * vendor. One row per (pattern, record) — re-saving the same record replaces its row rather than
 * counting again, so a single record can never accumulate a pattern by itself. When distinct records
 * reach the user's threshold, [ExpensesRepository.recordRemapPatternSightings] deletes the pattern's
 * rows. Where they agree on a change and [RemapRuleDao.getByMatch] finds no rule with that vendor
 * alone as its trigger, it first drafts the disabled rule, which is the durable form from then on.
 */
@Entity(tableName = "remap_pattern_sightings", primaryKeys = ["patternKey", "recordId"])
data class RemapPatternSighting(
    /** The id of the vendor field + the vendor, normalized — the exact pair IS the pattern's
     *  identity. */
    val patternKey: String,
    val recordId: Long,
    val fieldId: String,
    val beforeText: String,
    val afterText: String,
    /** One of the changes in [companionsJson]: the first in the order in which the save compares the
     *  fields, not in that of the map. The rule is drafted from the map and not from this pair. */
    val setFieldId: String,
    val setValue: String,
    val companionsJson: String,
    val createdAt: Long,
    /** fieldId → what this record carried in the fields nobody touched, normalized as a trigger
     *  value. Kept per sighting so only what every one of them agreed on reaches
     *  [RemapRuleEntity.suggestJson]. */
    val observedJson: String = "{}"
)

@Dao
interface RemapPatternSightingDao {
    @Query("SELECT * FROM remap_pattern_sightings WHERE patternKey = :patternKey")
    suspend fun getForPattern(patternKey: String): List<RemapPatternSighting>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(sighting: RemapPatternSighting)

    @Query("DELETE FROM remap_pattern_sightings WHERE patternKey = :patternKey")
    suspend fun deleteForPattern(patternKey: String)

    @Query("DELETE FROM remap_pattern_sightings")
    suspend fun deleteAll()
}

/**
 * A rule's conditions, stored as a list of groups so one field can be asked about more than once: OR
 * between the groups, AND inside one.
 *
 * Written as a JSON array of groups, each an array of `{field,value,fuzz,op}`, in a canonical order
 * that makes [RemapRuleDao.getByMatch] a plain string match. Two more shapes are read: a flat array
 * of such conditions, and a flat `{field: value}` object. Each of them is one group — so a rule stored
 * in one works without being rewritten, and no migration that could get it wrong has to touch it. Its
 * string is not the written one, though, so [RemapRuleDao.getByMatch] does not find it by an equal
 * trigger.
 */
object RemapConditionsJson {

    fun encode(groups: List<List<RemapCondition>>): String {
        // Sorted at both levels, so two triggers testing the same things in a different order
        // produce the same string — that equality is how a proposal checks whether its rule
        // already exists.
        val outer = JSONArray()
        val sortedGroups = groups.filter { it.isNotEmpty() }
            .map { it.sortedWith(compareBy({ c: RemapCondition -> c.fieldId }, { it.value }, { it.fuzz }, { it.op })) }
            .sortedBy { g -> g.joinToString("|") { "${it.fieldId}${it.op.symbol}${it.value}:${it.fuzz}" } }
        for (group in sortedGroups) {
            val inner = JSONArray()
            for (c in group) {
                inner.put(
                    JSONObject().put("field", c.fieldId).put("value", c.value)
                        .put("fuzz", c.fuzz).put("op", c.op.symbol)
                )
            }
            outer.put(inner)
        }
        return outer.toString()
    }

    /**
     * The groups a stored trigger describes: OR between them, AND inside one.
     *
     * [levels] supplies the fuzziness, by field, of a condition that carries none of its own — see
     * [RemapRuleEntity.fuzzJson].
     */
    fun decode(json: String?, levels: Map<String, Int> = emptyMap()): List<List<RemapCondition>> {
        if (json.isNullOrBlank()) return emptyList()
        fun conditionOf(field: String, value: String, fuzz: Int?, op: String? = null) =
            RemapCondition(field, value, fuzz ?: levels[field] ?: 0, RemapOp.of(op))
        return try {
            val trimmed = json.trimStart()
            when {
                // The current shape: an array of groups.
                trimmed.startsWith("[[") -> {
                    val outer = JSONArray(json)
                    (0 until outer.length()).map { g ->
                        val inner = outer.optJSONArray(g) ?: JSONArray()
                        (0 until inner.length()).mapNotNull { i ->
                            val o = inner.optJSONObject(i) ?: return@mapNotNull null
                            val field = o.optString("field").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                            conditionOf(
                                field, o.optString("value"),
                                o.optInt("fuzz", 0).takeIf { it > 0 }, o.optString("op")
                            )
                        }
                    }.filter { it.isNotEmpty() }
                }
                // A flat array of conditions: one group, everything required.
                trimmed.startsWith("[") -> {
                    val array = JSONArray(json)
                    listOf((0 until array.length()).mapNotNull { i ->
                        val o = array.optJSONObject(i) ?: return@mapNotNull null
                        val field = o.optString("field").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        conditionOf(
                            field, o.optString("value"),
                            o.optInt("fuzz", 0).takeIf { it > 0 }, o.optString("op")
                        )
                    }).filter { it.isNotEmpty() }
                }
                // A flat object, field → value, all required. That is one group — so a rule stored
                // like this works without a migration that could get it wrong.
                else -> {
                    val o = JSONObject(json)
                    listOf(o.keys().asSequence().map { conditionOf(it, o.getString(it), null) }.toList())
                        .filter { it.isNotEmpty() }
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}

/** Hand-rolled org.json (de)serialization for the flat maps of fieldId → value that a rule and a
 *  sighting hold. Keys are sorted so the encoding is canonical: equal maps encode identically. */
object RemapRuleJson {
    fun encode(map: Map<String, String>): String {
        val o = JSONObject()
        for (key in map.keys.sorted()) o.put(key, map.getValue(key))
        return o.toString()
    }

    fun decode(json: String?): Map<String, String> = try {
        if (json.isNullOrBlank()) emptyMap() else {
            val o = JSONObject(json)
            o.keys().asSequence().associateWith { o.getString(it) }
        }
    } catch (e: Exception) {
        emptyMap()
    }
}

@Dao
interface RemapRuleDao {
    @Query("SELECT * FROM remap_rules ORDER BY sortOrder, id")
    suspend fun getAll(): List<RemapRuleEntity>

    @Query("SELECT * FROM remap_rules ORDER BY sortOrder, id")
    fun observeAll(): Flow<List<RemapRuleEntity>>

    @Query("SELECT * FROM remap_rules WHERE matchJson = :matchJson LIMIT 1")
    suspend fun getByMatch(matchJson: String): RemapRuleEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: RemapRuleEntity): Long

    @Update
    suspend fun update(rule: RemapRuleEntity)

    @Delete
    suspend fun delete(rule: RemapRuleEntity)

    @Query("DELETE FROM remap_rules WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("UPDATE remap_rules SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun setSortOrder(id: Long, sortOrder: Int)

    @Query("UPDATE remap_rules SET enabled = :enabled")
    suspend fun setAllEnabled(enabled: Boolean)

    @Query("DELETE FROM remap_rules")
    suspend fun deleteAll()
}
