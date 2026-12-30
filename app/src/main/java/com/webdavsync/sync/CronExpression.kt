package com.webdavsync.sync

import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Strict 5-field cron parser (minute hour day-of-month month day-of-week).
 *
 * Supported syntax in every field: `*`, comma-separated lists, inclusive
 * ranges `a-b`, and steps `asterisk/step` or `a-b/step` (steps after a single
 * value are rejected as ambiguous). Numeric fields only; no names, `?`, `L`,
 * `W`, `#` or `@` macros. Ranges:
 * - minute 0..59, hour 0..23, day-of-month 1..31, month 1..12
 * - day-of-week 0..7 where 0 and 7 both mean Sunday (1=Monday .. 6=Saturday)
 *
 * Day-of-month + day-of-week follow Vixie cron star-flag semantics: a field
 * "has the star flag" when its raw text starts with `*` (so both `*` and
 * `star/2` have it). If BOTH fields are explicitly restricted (neither starts
 * with `*`) a date matches when EITHER field matches (OR); if either field has
 * the star flag BOTH fields must match (AND). Examples:
 * - `0 0 1 * 1`: both explicit -> 1st of month OR Monday.
 * - `0 9 star/2 * 1`: DOM starts with `*` (star flag), so both sets apply ->
 *   odd day-of-month AND Monday.
 * Month always must match.
 */
object CronExpression {
    data class Parsed(
        val minutes: Set<Int>,
        val hours: Set<Int>,
        val daysOfMonth: Set<Int>,
        val months: Set<Int>,
        /** 0 = Sunday, 1 = Monday .. 6 = Saturday. */
        val daysOfWeek: Set<Int>,
        /**
         * True when the raw day-of-month field does NOT start with `*` (Vixie
         * "explicitly restricted", no star flag). Note that `star/2` has the star
         * flag, so this is false even though it only matches a subset of days.
         */
        val domRestricted: Boolean,
        /**
         * True when the raw day-of-week field does NOT start with `*` (Vixie
         * "explicitly restricted", no star flag).
         */
        val dowRestricted: Boolean,
    ) {
        fun matchesDate(date: LocalDate): Boolean {
            if (date.monthValue !in months) return false
            val domMatch = date.dayOfMonth in daysOfMonth
            // java.time: Monday=1..Sunday=7; cron: Sunday=0, Monday=1..Saturday=6.
            val cronDow = date.dayOfWeek.value % 7
            val dowMatch = cronDow in daysOfWeek
            // Vixie: both explicit (no star flag) => OR; otherwise (either has
            // star flag, e.g. `*` or `star/2`) => AND.
            return if (domRestricted && dowRestricted) domMatch || dowMatch else domMatch && dowMatch
        }

        fun matchesTime(hour: Int, minute: Int): Boolean =
            hour in hours && minute in minutes

        fun matches(dateTime: LocalDateTime): Boolean =
            matchesDate(dateTime.toLocalDate()) && matchesTime(dateTime.hour, dateTime.minute)
    }

    data class ParseResult(val parsed: Parsed?, val errors: List<String>) {
        val ok: Boolean get() = parsed != null && errors.isEmpty()
    }

    /**
     * Every (month, day-of-month, cron day-of-week) triple that actually occurs
     * somewhere in the 400-year Gregorian cycle (146097 days, which includes
     * all leap-year and weekday alignments). Built lazily once so validation is
     * exact for Feb 29, century gaps and weekday intersections without a
     * per-call calendar scan.
     */
    private val possibleMonthDayDows: Set<Int> by lazy {
        val result = HashSet<Int>(3000)
        var date = LocalDate.of(2000, 1, 1)
        repeat(146_097) {
            val cronDow = date.dayOfWeek.value % 7
            result += date.monthValue * 1000 + date.dayOfMonth * 10 + cronDow
            date = date.plusDays(1)
        }
        result
    }

    private const val PARSE_CACHE_MAX = 32
    private val parseCache = object : LinkedHashMap<String, ParseResult>(PARSE_CACHE_MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ParseResult>?): Boolean =
            size > PARSE_CACHE_MAX
    }

    fun parse(expression: String): ParseResult {
        val trimmed = expression.trim()
        synchronized(parseCache) {
            parseCache[trimmed]?.let { return it }
        }
        val result = parseUncached(trimmed)
        synchronized(parseCache) {
            parseCache[trimmed] = result
        }
        return result
    }

    private fun parseUncached(trimmed: String): ParseResult {
        if (trimmed.isEmpty()) {
            return ParseResult(null, listOf("Cron expression must not be blank"))
        }
        val fields = trimmed.split(Regex("\\s+"))
        if (fields.size != 5) {
            return ParseResult(
                null,
                listOf(
                    "Cron expression must have exactly 5 fields " +
                        "(minute hour day-of-month month day-of-week), got ${fields.size}",
                ),
            )
        }
        val errors = mutableListOf<String>()
        val minute = parseField("minute", fields[0], 0, 59, errors)
        val hour = parseField("hour", fields[1], 0, 23, errors)
        val dom = parseField("day-of-month", fields[2], 1, 31, errors)
        val month = parseField("month", fields[3], 1, 12, errors)
        val rawDow = parseField("day-of-week", fields[4], 0, 7, errors)
        if (errors.isNotEmpty()) return ParseResult(null, errors)

        val dow = rawDow.map { if (it == 7) 0 else it }.toSortedSet()
        // Vixie star flag: a field that starts with '*' (including */step) is
        // considered unrestricted for the OR/AND rule. Both-explicit => OR.
        val domRestricted = !fields[2].startsWith("*")
        val dowRestricted = !fields[4].startsWith("*")

        if (!dateCanMatch(month, dom, dow, domRestricted, dowRestricted)) {
            errors += "Cron day-of-month ${dom.joinToString(",")} never occurs in month(s) " +
                "${month.joinToString(",")} with day-of-week ${dow.joinToString(",")} " +
                "(no calendar date can match)"
        }
        if (errors.isNotEmpty()) return ParseResult(null, errors)
        return ParseResult(
            Parsed(
                minutes = minute.toSortedSet(),
                hours = hour.toSortedSet(),
                daysOfMonth = dom.toSortedSet(),
                months = month.toSortedSet(),
                daysOfWeek = dow,
                domRestricted = domRestricted,
                dowRestricted = dowRestricted,
            ),
            emptyList(),
        )
    }

    fun validate(expression: String): List<String> = parse(expression).errors

    /**
     * True when at least one real Gregorian date can satisfy [parsed]'s month,
     * day-of-month/day-of-week rule and (when non-empty) ISO [isoWeekdays]
     * (1=Mon..7=Sun). Uses a precomputed 400-year cycle table, so leap-day and
     * weekday contradictions are exact and cheap.
     */
    fun hasPossibleDate(parsed: Parsed, isoWeekdays: Set<Int> = emptySet()): Boolean =
        dateCanMatch(
            months = parsed.months,
            dom = parsed.daysOfMonth,
            dow = parsed.daysOfWeek,
            domRestricted = parsed.domRestricted,
            dowRestricted = parsed.dowRestricted,
            isoWeekdays = isoWeekdays,
        )

    private fun dateCanMatch(
        months: Set<Int>,
        dom: Set<Int>,
        dow: Set<Int>,
        domRestricted: Boolean,
        dowRestricted: Boolean,
        isoWeekdays: Set<Int> = emptySet(),
    ): Boolean {
        for (key in possibleMonthDayDows) {
            val month = key / 1000
            if (month !in months) continue
            val day = (key % 1000) / 10
            val cronDow = key % 10
            if (isoWeekdays.isNotEmpty()) {
                val iso = if (cronDow == 0) 7 else cronDow
                if (iso !in isoWeekdays) continue
            }
            val domMatch = day in dom
            val dowMatch = cronDow in dow
            val matches = if (domRestricted && dowRestricted) domMatch || dowMatch else domMatch && dowMatch
            if (matches) return true
        }
        return false
    }

    private fun parseField(
        name: String,
        field: String,
        min: Int,
        max: Int,
        errors: MutableList<String>,
    ): Set<Int> {
        val result = sortedSetOf<Int>()
        if (field.isEmpty()) {
            errors += "$name: field must not be empty"
            return result
        }
        for (token in field.split(',')) {
            if (token.isEmpty()) {
                errors += "$name: empty list item in '$field'"
                continue
            }
            val slashParts = token.split('/')
            if (slashParts.size > 2) {
                errors += "$name: invalid step syntax '$token'"
                continue
            }
            val base = slashParts[0]
            val hasStep = slashParts.size == 2
            var step = 1
            if (hasStep) {
                val rawStep = slashParts[1]
                if (rawStep.isEmpty() || !rawStep.all { it.isDigit() }) {
                    errors += "$name: invalid step '$rawStep' in '$token' (expected a positive integer)"
                    continue
                }
                step = rawStep.toIntOrNull() ?: Int.MAX_VALUE
                val span = max - min + 1
                if (step !in 1..span) {
                    errors += "$name: step $rawStep out of range 1..$span in '$token'"
                    continue
                }
            }
            val lo: Int
            val hi: Int
            when {
                base == "*" -> {
                    lo = min
                    hi = max
                }
                base.contains('-') -> {
                    val bounds = base.split('-')
                    if (bounds.size != 2 || bounds.any { it.isEmpty() || !it.all { c -> c.isDigit() } }) {
                        errors += "$name: invalid range '$base' in '$token'"
                        continue
                    }
                    val a = bounds[0].toIntOrNull()
                    val b = bounds[1].toIntOrNull()
                    if (a == null || b == null) {
                        errors += "$name: invalid range '$base' in '$token'"
                        continue
                    }
                    if (a < min || a > max || b < min || b > max) {
                        errors += "$name: range '$base' out of bounds $min..$max in '$token'"
                        continue
                    }
                    if (a > b) {
                        errors += "$name: range start must be <= end in '$token'"
                        continue
                    }
                    lo = a
                    hi = b
                }
                base.all { it.isDigit() } -> {
                    if (hasStep) {
                        errors += "$name: step requires * or a range (a-b/step) in '$token'"
                        continue
                    }
                    val value = base.toIntOrNull()
                    if (value == null || value !in min..max) {
                        errors += "$name: value '$base' out of bounds $min..$max in '$token'"
                        continue
                    }
                    lo = value
                    hi = value
                }
                else -> {
                    errors += "$name: invalid value '$base' in '$token' (numeric values, ranges, lists and */step only)"
                    continue
                }
            }
            var v = lo
            while (v <= hi) {
                result += v
                v += step
            }
        }
        return result
    }
}
