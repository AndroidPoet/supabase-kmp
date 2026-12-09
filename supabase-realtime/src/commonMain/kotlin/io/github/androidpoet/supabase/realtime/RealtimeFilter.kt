package io.github.androidpoet.supabase.realtime

/** DSL marker for [RealtimeFilter] so member operators don't leak into nested scopes. */
@DslMarker
public annotation class RealtimeFilterDsl

/**
 * Builds the server-side filter for a `postgres_changes` subscription without
 * hand-writing the `column=op.value` wire string (and getting the operator name
 * subtly wrong).
 *
 * Every condition you add must hold (they are joined with commas, which Realtime
 * reads as `AND`); wrap conditions in [not] to negate them. The operators are the
 * ones Realtime evaluates: `eq`, `neq`, `gt`, `gte`, `lt`, `lte`, `in`, `like`,
 * `ilike`, `match`, `imatch`, `is` and `isdistinct`. Use it via [realtimeFilter]
 * or the `onPostgresChange` overloads:
 *
 * ```
 * channel.onPostgresChange(
 *     table = "messages",
 *     filter = realtimeFilter {
 *         eq("room_id", roomId)
 *         not { isIn("status", listOf("draft", "archived")) }
 *     },
 * ) { json -> … }
 * ```
 *
 * **Escaping:** a string value containing `,`, `(`, `)`, `"` or `\`, or leading or
 * trailing whitespace, is wrapped in double quotes PostgREST-style so the server
 * reads it as one value. Column names are passed through verbatim.
 */
@RealtimeFilterDsl
public class RealtimeFilter {
    private val conditions = mutableListOf<String>()
    private var negated = false

    private fun set(column: String, op: String, value: String) {
        require(column.isNotBlank()) { "filter column must not be blank" }
        val not = if (negated) "not." else ""
        conditions += "$column=$not$op.$value"
    }

    public fun eq(column: String, value: String): Unit = set(column, "eq", quoted(value))

    public fun eq(column: String, value: Number): Unit = set(column, "eq", value.toString())

    public fun eq(column: String, value: Boolean): Unit = set(column, "eq", value.toString())

    public fun neq(column: String, value: String): Unit = set(column, "neq", quoted(value))

    public fun neq(column: String, value: Number): Unit = set(column, "neq", value.toString())

    public fun neq(column: String, value: Boolean): Unit = set(column, "neq", value.toString())

    public fun gt(column: String, value: Number): Unit = set(column, "gt", value.toString())

    public fun gte(column: String, value: Number): Unit = set(column, "gte", value.toString())

    public fun lt(column: String, value: Number): Unit = set(column, "lt", value.toString())

    public fun lte(column: String, value: Number): Unit = set(column, "lte", value.toString())

    /** `column > value` for text-typed values such as timestamps (`"2026-01-01T00:00:00Z"`). */
    public fun gt(column: String, value: String): Unit = set(column, "gt", quoted(value))

    /** `column >= value` for text-typed values such as timestamps. */
    public fun gte(column: String, value: String): Unit = set(column, "gte", quoted(value))

    /** `column < value` for text-typed values such as timestamps. */
    public fun lt(column: String, value: String): Unit = set(column, "lt", quoted(value))

    /** `column <= value` for text-typed values such as timestamps. */
    public fun lte(column: String, value: String): Unit = set(column, "lte", quoted(value))

    /** `column IN (…)` — e.g. `isIn("status", listOf("open", "pending"))`. Duplicates are dropped. */
    public fun isIn(column: String, values: List<String>) {
        require(values.isNotEmpty()) { "isIn needs at least one value" }
        set(column, "in", values.distinct().joinToString(",", "(", ")") { quoted(it) })
    }

    /** `column LIKE pattern` (case-sensitive; `%` matches any run of characters). */
    public fun like(column: String, pattern: String): Unit = set(column, "like", quoted(pattern))

    /** `column ILIKE pattern` (case-insensitive [like]). */
    public fun ilike(column: String, pattern: String): Unit = set(column, "ilike", quoted(pattern))

    /** `column ~ regex` (case-sensitive POSIX regular expression). */
    public fun matches(column: String, regex: String): Unit = set(column, "match", quoted(regex))

    /** `column ~* regex` (case-insensitive POSIX regular expression). */
    public fun imatches(column: String, regex: String): Unit = set(column, "imatch", quoted(regex))

    /** `column IS NULL`. */
    public fun isNull(column: String): Unit = set(column, "is", "null")

    /** `column IS true` / `column IS false`. Unlike [eq], never matches a `NULL`. */
    public fun isExactly(column: String, value: Boolean): Unit = set(column, "is", value.toString())

    /** `column IS DISTINCT FROM value` — like [neq], but a `NULL` column counts as different. */
    public fun isDistinctFrom(column: String, value: String): Unit = set(column, "isdistinct", quoted(value))

    /** `column IS DISTINCT FROM value` — like [neq], but a `NULL` column counts as different. */
    public fun isDistinctFrom(column: String, value: Number): Unit = set(column, "isdistinct", value.toString())

    /** Negates every condition added inside [block], e.g. `not { isNull("deleted_at") }`. */
    public fun not(block: RealtimeFilter.() -> Unit) {
        check(!negated) { "not { } cannot be nested" }
        negated = true
        try {
            block()
        } finally {
            negated = false
        }
    }

    /** The built filter (`column=op.value`, comma-joined when there are several), or `null` if empty. */
    public fun build(): String? = conditions.takeIf { it.isNotEmpty() }?.joinToString(",")

    private companion object {
        private val RESERVED = charArrayOf(',', '(', ')', '"', '\\')

        // Mirrors realtime-js: the server splits conditions on commas outside quotes
        // and parentheses, so a value carrying any of those must be quoted.
        fun quoted(value: String): String =
            if (value.any { it in RESERVED } || value != value.trim()) {
                "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            } else {
                value
            }
    }
}

/** Builds a `postgres_changes` filter string. See [RealtimeFilter]. */
public inline fun realtimeFilter(block: RealtimeFilter.() -> Unit): String? =
    RealtimeFilter().apply(block).build()
