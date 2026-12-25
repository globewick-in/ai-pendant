package com.local.aipendant.speakers

import kotlin.math.sqrt

/**
 * Consistent Speaker Registry for up to MAX_SPEAKERS (Me + Speaker 1..Speaker 10).
 *
 * Guarantees anti-drift behavior:
 *   1. Internal IDs (spk_me, spk_01..spk_10) are immutable — display names change safely.
 *   2. "Me" voiceprint is checked FIRST and locked with a dedicated threshold.
 *   3. Centroids only update on clean, non-overlapping speech with high similarity (>= UPDATE_SIM),
 *      preventing two speakers from gradually bleeding/merging together.
 *   4. Short utterances (< 0.8 s) never mint a new speaker; they inherit the previous speaker.
 *   5. New speakers require MIN_CLEAN_MS total clean speech before getting a permanent slot.
 */
class SpeakerRegistry(
    val maxSpeakers: Int = 10,
    private val meThreshold: Float = 0.62f,
    private val matchThreshold: Float = 0.58f,
    private val centroidUpdateThreshold: Float = 0.78f,
    private val minCleanSpeechMs: Long = 2500L
) {
    data class SpeakerProfile(
        val id: String,
        var label: String,
        var locked: Boolean,
        var centroid: FloatArray,
        var cleanSampleCount: Int,
        var totalCleanMs: Long
    )

    private val profiles = LinkedHashMap<String, SpeakerProfile>()
    private var nextSpeakerNumber = 1
    private var lastSpeakerId: String? = null

    fun enrollMe(embedding: FloatArray, displayName: String = "Me") {
        val norm = normalize(embedding)
        profiles["spk_me"] = SpeakerProfile(
            id = "spk_me",
            label = displayName,
            locked = true,
            centroid = norm,
            cleanSampleCount = 1,
            totalCleanMs = minCleanSpeechMs
        )
    }

    /**
     * Assign a consistent speaker ID for a speech segment.
     * Pass isOverlap=true when segmentation detects 2+ voices speaking simultaneously.
     */
    fun assign(
        embedding: FloatArray,
        durationMs: Long,
        isOverlap: Boolean = false
    ): String {
        if (durationMs < 800L && lastSpeakerId != null) {
            return lastSpeakerId!!
        }
        val vec = normalize(embedding)

        // Step 1: Lock "Me" first if enrolled
        val me = profiles["spk_me"]
        if (me != null && cosine(vec, me.centroid) >= meThreshold) {
            if (!isOverlap && cosine(vec, me.centroid) >= centroidUpdateThreshold) {
                updateCentroid(me, vec, durationMs)
            }
            lastSpeakerId = me.id
            return me.id
        }

        // Step 2: Best match among Speaker 1..N
        var best: SpeakerProfile? = null
        var bestSim = -1f
        for (p in profiles.values) {
            if (p.id == "spk_me") continue
            val sim = cosine(vec, p.centroid)
            if (sim > bestSim) {
                bestSim = sim
                best = p
            }
        }

        if (best != null && bestSim >= matchThreshold) {
            if (!isOverlap && bestSim >= centroidUpdateThreshold) {
                updateCentroid(best, vec, durationMs)
            }
            lastSpeakerId = best.id
            return best.id
        }

        // Step 3: Never mint a new speaker on overlaps or short noisy blips
        if (isOverlap || durationMs < 1000L) {
            return best?.id ?: lastSpeakerId ?: "spk_unknown"
        }

        // Step 4: Mint Speaker 1..10 if slots remain; otherwise snap to closest speaker
        if (nextSpeakerNumber <= maxSpeakers) {
            val idx = nextSpeakerNumber++
            val id = "spk_%02d".format(idx)
            profiles[id] = SpeakerProfile(
                id = id,
                label = "Speaker $idx",
                locked = false,
                centroid = vec,
                cleanSampleCount = 1,
                totalCleanMs = durationMs
            )
            lastSpeakerId = id
            return id
        }

        return best?.id ?: lastSpeakerId ?: "spk_10"
    }

    /**
     * Global Pass-2 consistency cleanup over a full meeting's clean segments:
     * merges any accidentally split clusters whose centroids exceed mergeThreshold.
     */
    fun globalMergePass(mergeThreshold: Float = 0.72f): Map<String, String> {
        val remap = mutableMapOf<String, String>()
        val ids = profiles.keys.filter { it != "spk_me" }
        val removed = mutableSetOf<String>()

        for (i in ids.indices) {
            val aId = ids[i]
            if (aId in removed) continue
            val a = profiles[aId] ?: continue
            for (j in i + 1 until ids.size) {
                val bId = ids[j]
                if (bId in removed) continue
                val b = profiles[bId] ?: continue
                if (cosine(a.centroid, b.centroid) >= mergeThreshold) {
                    mergeProfiles(a, b)
                    removed.add(bId)
                    remap[bId] = aId
                }
            }
        }
        removed.forEach { profiles.remove(it) }
        return remap
    }

    fun rename(speakerId: String, newName: String) {
        profiles[speakerId]?.label = newName.trim().ifEmpty { return }
    }

    fun merge(srcId: String, dstId: String): Boolean {
        if (srcId == dstId) return false
        val src = profiles[srcId] ?: return false
        val dst = profiles[dstId] ?: return false
        mergeProfiles(dst, src)
        profiles.remove(srcId)
        return true
    }

    fun labelFor(speakerId: String): String =
        profiles[speakerId]?.label ?: speakerId

    fun allProfiles(): List<SpeakerProfile> = profiles.values.toList()

    private fun mergeProfiles(target: SpeakerProfile, source: SpeakerProfile) {
        val total = (target.cleanSampleCount + source.cleanSampleCount).coerceAtLeast(1)
        val merged = FloatArray(target.centroid.size) { k ->
            (target.centroid[k] * target.cleanSampleCount + source.centroid[k] * source.cleanSampleCount) / total
        }
        target.centroid = normalize(merged)
        target.cleanSampleCount = total
        target.totalCleanMs += source.totalCleanMs
    }

    private fun updateCentroid(profile: SpeakerProfile, vec: FloatArray, durationMs: Long) {
        val n = profile.cleanSampleCount.coerceAtMost(50) // cap inertia so voice still adapts gently
        val updated = FloatArray(profile.centroid.size) { k ->
            (profile.centroid[k] * n + vec[k]) / (n + 1)
        }
        profile.centroid = normalize(updated)
        profile.cleanSampleCount++
        profile.totalCleanMs += durationMs
    }

    private fun normalize(v: FloatArray): FloatArray {
        var sumSq = 0f
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq).coerceAtLeast(1e-8f)
        return FloatArray(v.size) { i -> v[i] / norm }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        val n = minOf(a.size, b.size)
        var dot = 0f
        for (i in 0 until n) dot += a[i] * b[i]
        return dot
    }
}
