package com.example.telegramalramrelay.domain

class ReplyEchoSuppressorTracker(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    private data class SuppressedReplyEntry(
        val id: Long,
        val notificationKey: String,
        val packageName: String,
        val senderTitle: String,
        val originalTexts: List<String>,
        val replyText: String,
        val sentAtMillis: Long
    )

    private val lock = Any()
    private val entries = ArrayList<SuppressedReplyEntry>()
    private var nextId = 1L

    fun recordReplySent(
        notificationKey: String,
        packageName: String,
        senderTitle: String,
        originalText: String,
        rawNotificationText: String = "",
        replyText: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Long {
        val cleanOriginals = listOf(originalText, rawNotificationText)
            .map(::normalizeText)
            .filter { it.isNotEmpty() }
            .distinct()
        val cleanReply = normalizeText(replyText)

        synchronized(lock) {
            pruneExpiredLocked(nowMillis)
            val id = nextId++
            entries.add(
                SuppressedReplyEntry(
                    id = id,
                    notificationKey = notificationKey.trim(),
                    packageName = packageName.trim(),
                    senderTitle = senderTitle.trim(),
                    originalTexts = cleanOriginals,
                    replyText = cleanReply,
                    sentAtMillis = nowMillis
                )
            )
            while (entries.size > maxEntries) {
                entries.removeAt(0)
            }
            return id
        }
    }

    fun cancelRecord(recordId: Long) {
        if (recordId <= 0L) return
        synchronized(lock) {
            entries.removeAll { it.id == recordId }
        }
    }

    fun shouldSuppress(
        notificationKey: String,
        packageName: String,
        title: String,
        candidateText: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        val cleanKey = notificationKey.trim()
        val cleanPkg = packageName.trim()
        val cleanTitle = title.trim()
        val normalizedCandidate = normalizeText(candidateText)
        val strippedCandidate = stripAnyLeadingSenderPrefix(normalizedCandidate)

        synchronized(lock) {
            pruneExpiredLocked(nowMillis)
            for (i in entries.indices.reversed()) {
                val entry = entries[i]
                val sameKey = entry.notificationKey.isNotEmpty() &&
                    cleanKey.isNotEmpty() &&
                    entry.notificationKey == cleanKey
                val samePackageAndTitle = entry.packageName.equals(cleanPkg, ignoreCase = true) &&
                    isMatchingTitle(entry.senderTitle, cleanTitle)

                if (!sameKey && !samePackageAndTitle) continue

                if (normalizedCandidate.isEmpty()) return true
                if (matchesText(normalizedCandidate, strippedCandidate, entry.replyText)) return true
                if (entry.originalTexts.any { matchesText(normalizedCandidate, strippedCandidate, it) }) {
                    return true
                }
            }
            return false
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    private fun pruneExpiredLocked(nowMillis: Long) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val age = nowMillis - entry.sentAtMillis
            if (age >= windowMs || entry.sentAtMillis > nowMillis + 60_000L) {
                iterator.remove()
            }
        }
    }

    private fun isMatchingTitle(recordedTitle: String, candidateTitle: String): Boolean {
        if (recordedTitle.isEmpty() || candidateTitle.isEmpty()) return false
        return recordedTitle.equals(candidateTitle, ignoreCase = true) ||
            NotificationTextExtractor.isSameSenderAsTitle(recordedTitle, candidateTitle)
    }

    private fun normalizeText(text: String): String {
        return text.trim().replace(WHITESPACE_REGEX, " ")
    }

    private fun stripAnyLeadingSenderPrefix(normalized: String): String {
        val colonIdx = normalized.indexOf(':')
        if (colonIdx !in 1..30) return normalized
        val prefix = normalized.substring(0, colonIdx).trim()
        if (prefix.isEmpty()) return normalized
        if (prefix.equals("http", ignoreCase = true) ||
            prefix.equals("https", ignoreCase = true) ||
            prefix.all { it.isDigit() }
        ) {
            return normalized
        }
        val after = normalized.substring(colonIdx + 1).trim()
        return after.ifEmpty { normalized }
    }

    private fun matchesText(
        normalizedCandidate: String,
        strippedCandidate: String,
        expectedNormalized: String
    ): Boolean {
        if (expectedNormalized.isEmpty()) return false
        if (normalizedCandidate.equals(expectedNormalized, ignoreCase = true) ||
            strippedCandidate.equals(expectedNormalized, ignoreCase = true)
        ) {
            return true
        }

        val candBase = stripTrailingEllipsisIfPresent(normalizedCandidate)
        if (candBase != null && candBase.length >= MIN_TRUNCATED_PREFIX_LEN &&
            expectedNormalized.startsWith(candBase, ignoreCase = true)
        ) {
            return true
        }

        val strippedBase = stripTrailingEllipsisIfPresent(strippedCandidate)
        if (strippedBase != null && strippedBase.length >= MIN_TRUNCATED_PREFIX_LEN &&
            expectedNormalized.startsWith(strippedBase, ignoreCase = true)
        ) {
            return true
        }

        val expectedBase = stripTrailingEllipsisIfPresent(expectedNormalized)
        if (expectedBase != null && expectedBase.length >= MIN_TRUNCATED_PREFIX_LEN &&
            (normalizedCandidate.startsWith(expectedBase, ignoreCase = true) ||
                strippedCandidate.startsWith(expectedBase, ignoreCase = true))
        ) {
            return true
        }

        return false
    }

    private fun stripTrailingEllipsisIfPresent(text: String): String? {
        val trimmed = text.trimEnd()
        return when {
            trimmed.endsWith("...") -> trimmed.dropLast(3).trimEnd()
            trimmed.endsWith("…") -> trimmed.dropLast(1).trimEnd()
            else -> null
        }
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 15_000L
        const val DEFAULT_MAX_ENTRIES = 50
        private const val MIN_TRUNCATED_PREFIX_LEN = 12
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}

object ReplyEchoSuppressor {
    private val tracker = ReplyEchoSuppressorTracker()

    fun recordReplySent(
        notificationKey: String,
        packageName: String,
        senderTitle: String,
        originalText: String,
        rawNotificationText: String = "",
        replyText: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Long {
        return tracker.recordReplySent(
            notificationKey = notificationKey,
            packageName = packageName,
            senderTitle = senderTitle,
            originalText = originalText,
            rawNotificationText = rawNotificationText,
            replyText = replyText,
            nowMillis = nowMillis
        )
    }

    fun cancelRecord(recordId: Long) {
        tracker.cancelRecord(recordId)
    }

    fun shouldSuppress(
        notificationKey: String,
        packageName: String,
        title: String,
        candidateText: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        return tracker.shouldSuppress(
            notificationKey = notificationKey,
            packageName = packageName,
            title = title,
            candidateText = candidateText,
            nowMillis = nowMillis
        )
    }

    fun clear() {
        tracker.clear()
    }
}
