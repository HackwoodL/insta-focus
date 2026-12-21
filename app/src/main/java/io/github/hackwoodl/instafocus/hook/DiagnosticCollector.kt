package io.github.hackwoodl.instafocus.hook

import android.view.View
import android.view.ViewGroup
import io.github.hackwoodl.instafocus.XLog
import io.github.hackwoodl.instafocus.core.logic.InstaFeedMatcher
import java.util.concurrent.ConcurrentHashMap

/**
 * 诊断辅助：仅在完整诊断日志（VERBOSE）模式且日志条数未达上限时输出单行摘要，
 * 按 XLog.policyGeneration() 去重并在切换日志策略或重置计数后允许重新采集，
 * 绝不使用多行拼接绕过 logMaxEntries 配额限制。
 */
object DiagnosticCollector {

    private val seenKeys = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var seenPolicyGen: Int = -1

    fun maybeDump(
        root: ViewGroup,
        fragClassName: String,
        originalName: String?,
        moduleName: String?,
        parentOriginalName: String?,
        method: String,
        match: InstaFeedMatcher.MatchResult
    ) {
        if (!HostBridgeClient.config.diagnosticEnabled || !XLog.isVerboseAvailable()) return
        try {
            val gen = XLog.policyGeneration()
            if (seenPolicyGen != gen) {
                synchronized(this) {
                    if (seenPolicyGen != gen) {
                        seenKeys.clear()
                        seenPolicyGen = gen
                    }
                }
            }
            val key = "$gen|$fragClassName|$originalName|$moduleName|$method|$match"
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
            val line = "DIAG [$method] cls=$fragClassName orig=$originalName mod=$moduleName " +
                "parent=$parentOriginalName match=$match root=${root.javaClass.simpleName}(@id/$rootId) " +
                "children=[$childSummary]"
            XLog.d(line.replace('\n', ' '))
        } catch (_: Throwable) {}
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
