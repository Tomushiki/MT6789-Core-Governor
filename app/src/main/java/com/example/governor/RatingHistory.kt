package com.example.governor

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** [changed] marks that throttle settings were changed since the previous point. */
data class ScorePoint(val timeMs: Long, val score: Int, val changed: Boolean)

/** Last [MAX] scores, each measured over its own usage window, kept in a small JSON file. */
class RatingHistory(private val file: File) {
    private val _points = MutableStateFlow(load())
    val points: StateFlow<List<ScorePoint>> = _points.asStateFlow()

    @Synchronized fun add(p: ScorePoint) { _points.value = (_points.value + p).takeLast(MAX); save() }
    @Synchronized fun clear() { _points.value = emptyList(); file.delete() }

    private fun save() {
        try {
            val a = JSONArray()
            for (p in _points.value) a.put(JSONObject().put("t", p.timeMs).put("s", p.score).put("c", p.changed))
            file.writeText(a.toString())
        } catch (_: Exception) {}
    }

    private fun load(): List<ScorePoint> = try {
        val a = JSONArray(file.readText())
        (0 until a.length()).map { a.getJSONObject(it).let { o -> ScorePoint(o.getLong("t"), o.getInt("s"), o.optBoolean("c")) } }
    } catch (_: Exception) { emptyList() }

    companion object { const val MAX = 120 }
}
