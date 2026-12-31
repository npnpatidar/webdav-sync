package com.webdavsync.automation

/** Pure result sink abstraction so receiver result finishing is JVM-testable. */
interface AutomationResultSink {
    fun setResult(resultCode: Int, resultData: String?)
    fun finish()
}

/**
 * Delivers a broadcast result and finishes the pending result exactly once.
 * All Android PendingResult calls are routed through this helper so async
 * receivers never call receiver-level setResultCode/setResultData after
 * goAsync() (which throws IllegalStateException), and finish() never runs twice.
 */
class AutomationResultFinisher(private val sink: AutomationResultSink?) {
    var delivered: Boolean = false
        private set
    var finished: Boolean = false
        private set

    fun deliver(resultCode: Int, resultData: String?) {
        if (delivered || finished) return
        delivered = true
        runCatching { sink?.setResult(resultCode, resultData) }
    }

    fun finish() {
        if (finished) return
        finished = true
        runCatching { sink?.finish() }
    }
}

/**
 * Bounded key iteration helper; avoids materializing unbounded Bundle keys.
 * Android Parcel IPC already bounds a Bundle's serialized size, but callers
 * still check `Bundle.size()` with [exceedsLimit] BEFORE `Bundle.keySet()`
 * (which copies every key into a new Set) and map oversized bundles to
 * [overflowMarker] so strict parsers reject them with their limit error.
 */
object BoundedKeys {
    fun exceedsLimit(size: Int, limit: Int): Boolean = size > limit

    /** Small bounded map that exceeds [limit] entries and carries no raw data. */
    fun overflowMarker(limit: Int): Map<String, Any?> {
        val safeLimit = limit.coerceAtLeast(0)
        return (0..safeLimit).associate { "overflow_$it" to null }
    }

    fun <K> take(keys: Set<K>, limit: Int): List<K> = take(keys.iterator(), limit)

    fun <K> take(iterator: Iterator<K>, limit: Int): List<K> {
        if (limit <= 0) return emptyList()
        val out = ArrayList<K>(minOf(limit, 16))
        while (iterator.hasNext() && out.size < limit) {
            out.add(iterator.next())
        }
        return out
    }
}
