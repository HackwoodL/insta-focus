package io.github.hackwoodl.instafocus.hook

import android.view.View
import android.view.ViewGroup
import io.github.hackwoodl.instafocus.XLog
import io.github.hackwoodl.instafocus.core.logic.InstaFeedMatcher
import java.util.concurrent.ConcurrentHashMap

object DiagnosticCollector {

    private val seenKeys = ConcurrentHashMap.newKeySet<String>()

    fun maybeDump(
        root: ViewGroup,
        fragClassName: String,
        originalName: String?,
        moduleName: String?,
        parentOriginalName: String?,
        method: String,
        match: InstaFeedMatcher.MatchResult
    ) {
        if (!HostBridgeClient.config.diagnosticEnabled) return
        val key = "$fragClassName|$originalName|$moduleName|$method|$match"
        if (!seenKeys.add(key)) return
        val rootId = entryNameOf(root) ?: "no_id"
        val childSummary = buildString {
            val limit = minOf(root.childCount, 8)
            for (i in 0 until limit) {
                val c = root.getChildAt(i) ?: continue
                if (i > 0) append(", ")
                append(c.javaClass.simpleName)
                val cid = entryNameOf(c)
                if (cid != null) append("(@id/$cid)")
            }
        }
        XLog.i("DIAG [$method] cls=$fragClassName orig=$originalName mod=$moduleName parent=$parentOriginalName match=$match root=${root.javaClass.simpleName}(@id/$rootId) children=[$childSummary]")
    }

    private fun entryNameOf(v: View): String? {
        if (v.id == View.NO_ID) return null
        return try {
            v.resources.getResourceEntryName(v.id)
        } catch (_: Throwable) {
            null
        }
    }
}
