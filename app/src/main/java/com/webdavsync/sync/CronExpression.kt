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
 * Day-of-month + day-of-week follow standard Vixie semantics: a field is
 * "restricted" when its raw text is not literally `*`. If both are restricted
 * a calendar date matches when EITHER matches; if only one is restricted only
 * that field must match; if neither is restricted every date matches. Month
 * always must match.
 */
object CronExpression {
    data class Parsed(
        val minutes: Set<Int>,
        val hours: Set<Int>,
        val daysOfMonth: Set<Int>,
        val months: Set<Int>,
        /** 0 = Sunday, 1 = Monday .. 6 = Saturday. */
        val daysOfWeek: Set<Int>,
        val domRestricted: Boolean,
        val dowRestricted: Boolean,
    ) {
        fun matchesDate(date: LocalDate): Boolean {
            if (date.monthValue !in months) return false
            val domMatch = date.dayOfMonth in daysOfMonth
            // java.time: Monday=1..Sunday=7; cron: Sunday=0, Monday=1..Saturday=6.
            val cronDow = date.dayOfWeek.value % 7
            val dowMatch = cronDow in daysOfWeek
            return when {
                domRestricted && dowRestricted -> domMatch || dowMatch
                domRestricted -> domMatch
                dowRestricted -> dowMatch
                else -> true
            }
        }

        fun matchesTime(hour: Int, minute: Int): Boolean =
            hour in hours && minute in minutes

        fun matches(dateTime: LocalDateTime): Boolean =
            matchesDate(dateTime.toLocalDate()) && matchesTime(dateTime.hour, dateTime.minute)
    }

    data class ParseResult(val parsed: Parsed?, val errors: List<String>) {
        val ok: Boolean get() = parsed != null && errors.isEmpty()
    }

    fun parse(expression: String): ParseResult {
        val trimmed = expression.trim()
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
        val domRestricted = fields[2] != "*"
        val dowRestricted = fields[4] != "*"

        // With Vixie OR semantics an impossible DOM+month pair is only an
        // error when day-of-week is unrestricted (otherwise DOW can match).
        if (domRestricted && !dowRestricted) {
            val possible = month.any { m ->
                dom.any { d -> d <= maxDaysInMonth(m) }
            }
            if (!possible) {
                errors += "Cron day-of-month ${dom.joinToString(",")} never occurs in month(s) " +
                    "${month.joinToString(",")} (no calendar date can match)"
            }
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

    /** February allows day 29 (leap years); caller handles the bounded search. */
    private fun maxDaysInMonth(month: Int): Int = when (month) {
        2 -> 29
        4, 6, 9, 11 -> 30
        else -> 31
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
