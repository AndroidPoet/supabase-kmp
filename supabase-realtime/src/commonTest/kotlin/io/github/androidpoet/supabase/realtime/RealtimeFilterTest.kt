package io.github.androidpoet.supabase.realtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RealtimeFilterTest {
    @Test
    fun test_eq_string_buildsWireFilter() {
        assertEquals("room_id=eq.abc", realtimeFilter { eq("room_id", "abc") })
    }

    @Test
    fun test_eq_number_buildsWireFilter() {
        assertEquals("room_id=eq.42", realtimeFilter { eq("room_id", 42) })
    }

    @Test
    fun test_eq_boolean_buildsWireFilter() {
        assertEquals("is_active=eq.true", realtimeFilter { eq("is_active", true) })
    }

    @Test
    fun test_comparisonOperators_buildWireFilters() {
        assertEquals("age=gt.18", realtimeFilter { gt("age", 18) })
        assertEquals("age=gte.18", realtimeFilter { gte("age", 18) })
        assertEquals("age=lt.65", realtimeFilter { lt("age", 65) })
        assertEquals("age=lte.65", realtimeFilter { lte("age", 65) })
        assertEquals("role=neq.admin", realtimeFilter { neq("role", "admin") })
    }

    @Test
    fun test_isIn_buildsParenthesizedList() {
        assertEquals("status=in.(open,pending)", realtimeFilter { isIn("status", listOf("open", "pending")) })
    }

    @Test
    fun test_noOperator_returnsNull() {
        assertNull(realtimeFilter { })
    }

    @Test
    fun test_blankColumn_throws() {
        assertFailsWith<IllegalArgumentException> { realtimeFilter { eq("", "x") } }
    }

    @Test
    fun test_severalConditions_joinWithCommaAsAnd() {
        val filter =
            realtimeFilter {
                gt("amount", 100)
                isIn("status", listOf("open", "pending"))
            }

        assertEquals("amount=gt.100,status=in.(open,pending)", filter)
    }

    @Test
    fun test_patternAndIsOperators_buildWireFilters() {
        assertEquals("title=like.%foo%", realtimeFilter { like("title", "%foo%") })
        assertEquals("title=ilike.%FOO%", realtimeFilter { ilike("title", "%FOO%") })
        assertEquals("code=match.^A", realtimeFilter { matches("code", "^A") })
        assertEquals("code=imatch.^a", realtimeFilter { imatches("code", "^a") })
        assertEquals("deleted_at=is.null", realtimeFilter { isNull("deleted_at") })
        assertEquals("done=is.true", realtimeFilter { isExactly("done", true) })
        assertEquals("owner=isdistinct.me", realtimeFilter { isDistinctFrom("owner", "me") })
        assertEquals("rank=isdistinct.3", realtimeFilter { isDistinctFrom("rank", 3) })
    }

    @Test
    fun test_stringComparison_buildsWireFilter() {
        assertEquals("created_at=gte.2026-01-01", realtimeFilter { gte("created_at", "2026-01-01") })
    }

    @Test
    fun test_not_negatesOnlyConditionsInsideBlock() {
        val filter =
            realtimeFilter {
                eq("room_id", 7)
                not { isIn("status", listOf("draft", "archived")) }
            }

        assertEquals("room_id=eq.7,status=not.in.(draft,archived)", filter)
    }

    @Test
    fun test_nestedNot_throws() {
        assertFailsWith<IllegalStateException> {
            realtimeFilter { not { not { isNull("a") } } }
        }
    }

    @Test
    fun test_reservedCharacters_areQuoted() {
        assertEquals("name=eq.\"a,b\"", realtimeFilter { eq("name", "a,b") })
        assertEquals("name=eq.\"say \\\"hi\\\"\"", realtimeFilter { eq("name", "say \"hi\"") })
        assertEquals("name=eq.\" padded\"", realtimeFilter { eq("name", " padded") })
        assertEquals("tag=in.(\"x,y\",z)", realtimeFilter { isIn("tag", listOf("x,y", "z")) })
    }

    @Test
    fun test_isIn_dropsDuplicatesAndRejectsEmpty() {
        assertEquals("s=in.(a,b)", realtimeFilter { isIn("s", listOf("a", "b", "a")) })
        assertFailsWith<IllegalArgumentException> { realtimeFilter { isIn("s", emptyList()) } }
    }
}
