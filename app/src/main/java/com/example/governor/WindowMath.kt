package com.example.governor

/**
 * v5.5.2: allocation-free mean of the newest [count] samples of [values] (oldest to newest, Double sum).
 * Matches `values.takeLast(count).average()` exactly, without the toList()/takeLast() copies or an iterator.
 * Fewer samples than [count] averages all of them; an empty list (or count <= 0) returns NaN like average() does.
 */
internal fun averageOfLast(values: List<Float>, count: Int): Double {
    val size = values.size
    val n = if (count < size) count else size
    if (n <= 0) return Double.NaN
    var sum = 0.0
    var i = size - n
    while (i < size) {
        sum += values[i]
        i++
    }
    return sum / n
}

/** First index in ascending [sorted] whose value is >= [key] (size when none). */
internal fun lowerBoundLong(sorted: List<Long>, key: Long): Int {
    var lo = 0
    var hi = sorted.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (sorted[mid] < key) lo = mid + 1 else hi = mid
    }
    return lo
}

/** First index in ascending [sorted] whose value is > [key] (size when none). */
internal fun upperBoundLong(sorted: List<Long>, key: Long): Int {
    var lo = 0
    var hi = sorted.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (sorted[mid] <= key) lo = mid + 1 else hi = mid
    }
    return lo
}

/**
 * v5.5.3: the part of an ascending [sorted] ladder inside [minKhz]..[maxKhz] inclusive, as a read-only view (no copy).
 * Same result as `sorted.filter { it in minKhz..maxKhz }`: an empty range (min > max) or no match gives an empty list.
 */
internal fun ladderInRange(sorted: List<Long>, minKhz: Long, maxKhz: Long): List<Long> {
    if (minKhz > maxKhz || sorted.isEmpty()) return emptyList()
    val lo = lowerBoundLong(sorted, minKhz)
    val hi = upperBoundLong(sorted, maxKhz)
    return if (lo >= hi) emptyList() else sorted.subList(lo, hi)
}
