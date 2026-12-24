package com.voxapps.schema

/**
 * Marks a data class as the output shape a satellite's extraction parser expects (e.g. Expenses'
 * `ExpenseParseResultParser.Parsed`) — a KSP processor (`:core:schema-processor`) generates a
 * structural field schema (names, types, nullability) from it at compile time. The prompt itself
 * stays hand-authored, its field list as well as its domain reasoning (e.g. the distributive/
 * cumulative disambiguation rules): no code reads the generated field list, which is there to compare
 * the prompt and the parser by. Expenses and Calendar read the generated version alone, and send it
 * as `VoxSatelliteSchema.fieldSchemaVersion`. Notes marks its `Note` entity, which is not the shape
 * its model answers in, and nothing reads what is generated from it.
 *
 * [version] mirrors `models.json`'s `schema_version` convention: bump it whenever this class's field
 * shape changes. The processor stamps the bumped value into the generated schema so a stale cache is
 * diagnosable — informational only, it does not drive any automatic cache invalidation.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class VoxExtractionSchema(val version: Int)
