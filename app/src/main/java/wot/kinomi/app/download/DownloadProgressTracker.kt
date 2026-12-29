package wot.kinomi.app.download

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

object DownloadProgressTracker {
    data class PlayerDownloadSnapshot(
        val fraction: Float?,
        val spans: List<Pair<Float, Float>> = emptyList()
    )

    private class HlsState(
        val totalSegments: Int
    ) {
        val completedIndices: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val priorityQueue = ConcurrentLinkedDeque<Int>()
    }

    private val hlsStates = ConcurrentHashMap<String, HlsState>()

    fun initHls(downloadId: String, totalVideoSegments: Int, alreadyDoneIndices: Collection<Int> = emptyList()) {
        val state = HlsState(totalVideoSegments.coerceAtLeast(1))
        state.completedIndices.addAll(alreadyDoneIndices)
        hlsStates[downloadId] = state
    }

    fun markHlsSegmentDone(downloadId: String, segIndex: Int) {
        hlsStates[downloadId]?.completedIndices?.add(segIndex)
    }

    fun clearHls(downloadId: String) {
        hlsStates.remove(downloadId)
    }

    fun requestSegmentPriority(downloadId: String, segIndex: Int) {
        val st = hlsStates[downloadId] ?: return
        if (segIndex in st.completedIndices) return
        for (offset in 2 downTo 0) {
            val target = segIndex + offset
            if (target in 0 until st.totalSegments && target !in st.completedIndices) {
                st.priorityQueue.remove(target)
                st.priorityQueue.addFirst(target)
            }
        }
    }

    fun popNextSegment(downloadId: String, pendingIndices: MutableSet<Int>): Int? {
        val st = hlsStates[downloadId]
        if (st != null) {
            while (true) {
                val prio = st.priorityQueue.pollFirst() ?: break
                if (pendingIndices.remove(prio)) {
                    return prio
                }
            }
        }
        val first = pendingIndices.firstOrNull() ?: return null
        pendingIndices.remove(first)
        return first
    }

    fun getPlayerSnapshot(downloadId: String): PlayerDownloadSnapshot? {
        val item = DownloadStore.getById(downloadId) ?: return null
        if (item.status == DownloadStatus.COMPLETED) {
            return PlayerDownloadSnapshot(fraction = 1f, spans = listOf(0f to 1f))
        }
        val hls = hlsStates[downloadId]
        if (hls != null && hls.totalSegments > 0) {
            val done = hls.completedIndices.toList()
            val spans = mergeContiguousSpans(done, hls.totalSegments)
            val frac = (done.size.toFloat() / hls.totalSegments.toFloat()).coerceIn(0f, 1f)
            return PlayerDownloadSnapshot(fraction = frac, spans = spans)
        }
        val frac = when {
            item.totalBytes > 0L -> (item.downloadedBytes.toFloat() / item.totalBytes.toFloat()).coerceIn(0f, 1f)
            item.progress > 0f -> item.progress.coerceIn(0f, 1f)
            else -> null
        } ?: return null
        return PlayerDownloadSnapshot(fraction = frac, spans = listOf(0f to frac))
    }

    fun mergeContiguousSpans(indices: Collection<Int>, totalCount: Int): List<Pair<Float, Float>> {
        if (indices.isEmpty() || totalCount <= 0) return emptyList()
        val sorted = indices.asSequence().filter { it in 0 until totalCount }.distinct().sorted().toList()
        if (sorted.isEmpty()) return emptyList()
        val totalF = totalCount.toFloat()
        val spans = mutableListOf<Pair<Float, Float>>()
        var runStart = sorted[0]
        var runEnd = sorted[0]
        for (i in 1 until sorted.size) {
            val cur = sorted[i]
            if (cur == runEnd + 1) {
                runEnd = cur
            } else {
                spans.add((runStart.toFloat() / totalF).coerceIn(0f, 1f) to ((runEnd + 1).toFloat() / totalF).coerceIn(0f, 1f))
                runStart = cur
                runEnd = cur
            }
        }
        spans.add((runStart.toFloat() / totalF).coerceIn(0f, 1f) to ((runEnd + 1).toFloat() / totalF).coerceIn(0f, 1f))
        return spans
    }
}
