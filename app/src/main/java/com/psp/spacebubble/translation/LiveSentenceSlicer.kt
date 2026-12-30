package com.psp.spacebubble.translation

import com.psp.spacebubble.state.ForeignLanguage
import com.psp.spacebubble.state.TranslationDirection
import com.psp.spacebubble.state.isPlaceholderTranslationText
import com.psp.spacebubble.state.isSkippedOwnVoiceToken
import com.psp.spacebubble.state.isWrongTargetLanguageOutput
import com.psp.spacebubble.state.resolveTurnDirection
import java.util.Locale

data class SentenceSliceStep(
    val committedSlices: List<String>,
    val activePreview: String,
)

/**
 * Progressive simultaneous-interpretation sentence & clause slicer for continuous speech streams
 * (e.g., fast English tech review videos, keynotes, lectures, and uninterrupted monologues).
 *
 * Ensures streaming ASR never accumulates 30+ seconds / 100+ words on "边说边识中…" waiting for
 * an 800ms acoustic silence gap: completed sentences and natural 12-16 word clauses are sliced
 * and dispatched to translation immediately while the speaker continues talking.
 */
class LiveSentenceSlicer(
    private val minWordsAtSentencePunct: Int = 5,
    private val softClauseSplitWords: Int = 14,
    private val hardMaxWordsPerSlice: Int = 18,
    private val minTrailingWordsToConfirmSplit: Int = 2,
    private val maxCharsCjkWithoutSplit: Int = 26,
) {
    private class TurnSliceState(
        val startedAtMs: Long,
        var lastSliceAtMs: Long = startedAtMs,
        var committedWordCount: Int = 0,
        var committedCjkCount: Int = 0,
        val committedSegments: MutableList<String> = mutableListOf(),
    )

    private val lock = Any()
    private val turns = LinkedHashMap<Long, TurnSliceState>()

    fun resetAll() {
        synchronized(lock) {
            turns.clear()
        }
    }

    fun clearTurn(turnId: Long) {
        synchronized(lock) {
            turns.remove(turnId)
        }
    }

    fun peekUncommitted(
        turnId: Long,
        rawTranscript: String,
    ): String = synchronized(lock) {
        val normalized = normalizeAsrSpacing(rawTranscript)
        if (normalized.isEmpty()) return ""
        val state = turns[turnId] ?: return normalized
        stripCommittedPrefix(normalized, state).trim()
    }

    /**
     * Processes an updated cumulative transcript for [turnId].
     * Returns any newly matured sentence/clause slices ready for immediate translation,
     * plus the remaining uncommitted live preview string.
     */
    fun onPartialTranscript(
        turnId: Long,
        rawTranscript: String,
        nowMs: Long,
    ): SentenceSliceStep = synchronized(lock) {
        pruneOldTurnsLocked()
        val normalized = normalizeAsrSpacing(rawTranscript)
        if (normalized.isEmpty()) {
            return SentenceSliceStep(emptyList(), "")
        }
        val state = turns.getOrPut(turnId) { TurnSliceState(startedAtMs = nowMs) }

        var remaining = stripCommittedPrefix(normalized, state)
        val emitted = mutableListOf<String>()

        while (remaining.isNotEmpty()) {
            val splitIdx = findMatureSplitEndIndex(
                text = remaining,
                elapsedSinceLastSliceMs = (nowMs - state.lastSliceAtMs).coerceAtLeast(0L),
            ) ?: break

            val head = remaining.substring(0, splitIdx).trim()
            val tail = remaining.substring(splitIdx).trim()
            if (head.isEmpty()) break

            emitted.add(head)
            recordCommittedSegment(state, head, nowMs)
            remaining = tail
        }

        return SentenceSliceStep(
            committedSlices = emitted,
            activePreview = remaining,
        )
    }

    /**
     * Commits and returns ONLY the remaining uncommitted tail for [turnId] (on silence VAD end,
     * socket drop, engine switch, or mic stop). Recording the flushed tail in [committedSegments]
     * guarantees zero duplicates on repeated flushes while allowing genuine continued speech on
     * the same turnId to keep slicing and translating its new suffix instead of being dropped.
     */
    fun flushRemainder(
        turnId: Long,
        rawTranscript: String?,
        nowMs: Long,
    ): String = synchronized(lock) {
        pruneOldTurnsLocked()
        val normalized = normalizeAsrSpacing(rawTranscript.orEmpty())
        if (normalized.isEmpty()) {
            return ""
        }
        val state = turns.getOrPut(turnId) { TurnSliceState(startedAtMs = nowMs) }
        val remainder = stripCommittedPrefix(normalized, state).trim()
        if (remainder.isNotEmpty()) {
            recordCommittedSegment(state, remainder, nowMs)
        }
        return remainder
    }

    private fun pruneOldTurnsLocked() {
        while (turns.size > 32) {
            val eldestKey = turns.entries.firstOrNull()?.key ?: break
            turns.remove(eldestKey)
        }
    }

    private fun recordCommittedSegment(state: TurnSliceState, segment: String, nowMs: Long) {
        state.committedSegments.add(segment)
        state.committedWordCount += countWords(segment)
        state.committedCjkCount += countCjkOrKana(segment)
        state.lastSliceAtMs = nowMs
    }

    /**
     * Strips already-translated prefix segments while remaining resilient to minor mid-stream
     * ITN/punctuation revisions (e.g. "twenty seven" -> "27" or capitalization changes).
     */
    private fun stripCommittedPrefix(full: String, state: TurnSliceState): String {
        if (state.committedSegments.isEmpty()) return full.trim()

        var cursor = 0
        var allMatched = true
        for (seg in state.committedSegments) {
            val matchedEnd = matchLoosePrefixAt(full, cursor, seg)
            if (matchedEnd < 0) {
                allMatched = false
                break
            }
            cursor = matchedEnd
        }
        if (allMatched) {
            return full.substring(cursor).trimStart(' ', ',', '.', ';', ':', '!', '?', '。', '，', '？', '！')
        }

        // Fallback when upstream ASR rewrote an earlier word (e.g. ITN number conversion):
        // skip the exact number of already-committed words/CJK characters.
        return if (state.committedCjkCount > state.committedWordCount * 2) {
            skipCjkChars(full, state.committedCjkCount)
        } else {
            skipWords(full, state.committedWordCount)
        }
    }

    private fun matchLoosePrefixAt(full: String, startIdx: Int, seg: String): Int {
        var fi = startIdx
        var si = 0
        while (si < seg.length) {
            val sc = seg[si]
            if (!sc.isLetterOrDigit()) {
                si++
                continue
            }
            while (fi < full.length && !full[fi].isLetterOrDigit()) {
                fi++
            }
            if (fi >= full.length) return -1
            if (full[fi].lowercaseChar() != sc.lowercaseChar()) return -1
            fi++
            si++
        }
        // Advance past any trailing punctuation attached to the matched word
        while (fi < full.length && full[fi] in ".?!,;:。？！，；、") {
            fi++
        }
        return fi
    }

    private fun skipWords(full: String, wordCount: Int): String {
        if (wordCount <= 0) return full.trim()
        val tokens = WORD_TOKEN_REGEX.findAll(full).toList()
        if (tokens.size <= wordCount) return ""
        val cutStart = tokens[wordCount].range.first
        return full.substring(cutStart).trim()
    }

    private fun skipCjkChars(full: String, cjkCount: Int): String {
        if (cjkCount <= 0) return full.trim()
        var seen = 0
        var idx = 0
        while (idx < full.length && seen < cjkCount) {
            if (isCjkOrKanaChar(full[idx])) seen++
            idx++
        }
        while (idx < full.length && full[idx] in " .?!,;:。？！，；、") idx++
        return full.substring(idx).trim()
    }

    private fun findMatureSplitEndIndex(
        text: String,
        elapsedSinceLastSliceMs: Long,
    ): Int? {
        val cjkTotal = countCjkOrKana(text)
        if (cjkTotal >= 10) {
            return findCjkSplitEndIndex(text, cjkTotal)
        }

        val words = WORD_TOKEN_REGEX.findAll(text).toList()
        if (words.size < minWordsAtSentencePunct + minTrailingWordsToConfirmSplit) {
            return null
        }

        // 1. Natural sentence-ending punctuation (. ? !) once >= minWordsAtSentencePunct words precede it
        //    and >= minTrailingWordsToConfirmSplit words follow it (so decimals/abbreviations settle).
        for (i in (minWordsAtSentencePunct - 1) until (words.size - minTrailingWordsToConfirmSplit)) {
            val wordEnd = words[i].range.last + 1
            val nextWordStart = words[i + 1].range.first
            val between = text.substring(wordEnd, nextWordStart)
            if (between.any { it == '.' || it == '?' || it == '!' }) {
                val tokenText = words[i].value
                if (!isCommonAbbreviation(tokenText)) {
                    val punctOffset = between.indexOfLast { it == '.' || it == '?' || it == '!' }
                    return wordEnd + punctOffset + 1
                }
            }
        }

        // 2. Soft clause split for fast unpunctuated video monologues (>= softClauseSplitWords or >= 4.8s & >= 12 words)
        val timeTriggered = elapsedSinceLastSliceMs >= 4_800L && words.size >= 12
        if (words.size < softClauseSplitWords && !timeTriggered) {
            return null
        }

        val searchMinWord = 7.coerceAtMost(words.size - minTrailingWordsToConfirmSplit - 1)
        val searchMaxWord = (hardMaxWordsPerSlice - 1).coerceAtMost(words.size - minTrailingWordsToConfirmSplit - 1)
        if (searchMinWord <= searchMaxWord) {
            // 2a. Prefer comma / semicolon / colon / dash pause inside [searchMinWord..searchMaxWord]
            for (i in searchMaxWord downTo searchMinWord) {
                val wordEnd = words[i].range.last + 1
                val nextWordStart = words[i + 1].range.first
                val between = text.substring(wordEnd, nextWordStart)
                if (between.any { it == ',' || it == ';' || it == ':' || it == '—' }) {
                    val punctOffset = between.indexOfLast { it == ',' || it == ';' || it == ':' || it == '—' }
                    return wordEnd + punctOffset + 1
                }
            }
            // 2b. Prefer natural English clause conjunctions ("and", "but", "so", "because", "which", etc.)
            for (i in (searchMaxWord + 1) downTo (searchMinWord + 1)) {
                val wLower = words[i].value.lowercase(Locale.US)
                if (wLower in CLAUSE_CONJUNCTIONS) {
                    return words[i].range.first
                }
            }
        }

        // 3. Hard word-count ceiling so unpunctuated speech never overflows a 3-4 line 3D spatial bubble
        if (words.size >= hardMaxWordsPerSlice + minTrailingWordsToConfirmSplit) {
            return words[softClauseSplitWords].range.first
        }
        return null
    }

    private fun findCjkSplitEndIndex(text: String, totalCjk: Int): Int? {
        var cjkSeen = 0
        for (i in text.indices) {
            val ch = text[i]
            if (isCjkOrKanaChar(ch)) cjkSeen++
            if (cjkSeen >= 8 && ch in "。？！.?!；;") {
                val trailingCjk = totalCjk - cjkSeen
                if (trailingCjk >= 3) return i + 1
            }
        }
        if (totalCjk >= maxCharsCjkWithoutSplit) {
            var seen = 0
            for (i in text.indices) {
                val ch = text[i]
                if (isCjkOrKanaChar(ch)) seen++
                if (seen in 12..22 && ch in "，、, ") {
                    return i + 1
                }
            }
            seen = 0
            for (i in text.indices) {
                if (isCjkOrKanaChar(text[i])) seen++
                if (seen >= 20) return i + 1
            }
        }
        return null
    }

    companion object {
        private val WORD_TOKEN_REGEX = Regex("[A-Za-z0-9'’]+")
        private val GLUED_SENTENCE_BOUNDARY_REGEX = Regex(
            "([a-z]{3,})((?:This|That|These|Those|The|There|They|Then|It|We|You|But|And|So|With|When|Where|What|Why|How|Now|Sure|Well|Here|Also|Just|From|After|Before|Because|While|Although)\\b)"
        )
        private val PUNCT_NO_SPACE_REGEX = Regex("([.?!,;:])([A-Za-z])")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        private val PROTECTED_CAMEL_WORDS = setOf(
            "iphone", "ipad", "imac", "ios", "youtube", "tiktok", "deepseek",
            "spacebubble", "macbook", "airpods", "oneplus", "modelscope",
            "openai", "chatgpt", "wechat", "github", "picoxr", "playstation",
        )

        private val CLAUSE_CONJUNCTIONS = setOf(
            "and", "but", "so", "because", "which", "while", "though",
            "although", "whereas", "or", "when", "where", "if",
        )

        private val COMMON_ABBREVIATIONS = setOf(
            "mr", "mrs", "ms", "dr", "prof", "vs", "etc", "st", "no", "u", "s",
        )

        private fun isCommonAbbreviation(word: String): Boolean =
            word.lowercase(Locale.US).trimEnd('.') in COMMON_ABBREVIATIONS

        private fun isCjkOrKanaChar(ch: Char): Boolean {
            val code = ch.code
            return code in 0x4E00..0x9FFF || code in 0x3040..0x30FF || code in 0xAC00..0xD7AF
        }

        fun countWords(text: String): Int = WORD_TOKEN_REGEX.findAll(text).count()

        fun countCjkOrKana(text: String): Int = text.count { isCjkOrKanaChar(it) }

        /**
         * Repairs glued streaming ASR chunk boundaries such as `sensorThis whole` -> `sensor. This whole`
         * and `sure.now` -> `sure. now` without breaking camelCase brand names like `iPhone` or `DeepSeek`.
         */
        fun normalizeAsrSpacing(raw: String): String {
            val collapsed = raw.trim().replace(MULTI_SPACE_REGEX, " ")
            if (collapsed.isEmpty()) return ""
            val unglued = GLUED_SENTENCE_BOUNDARY_REGEX.replace(collapsed) { m ->
                val wholeLower = m.value.lowercase(Locale.US)
                if (wholeLower in PROTECTED_CAMEL_WORDS) {
                    m.value
                } else {
                    "${m.groupValues[1]}. ${m.groupValues[2]}"
                }
            }
            return PUNCT_NO_SPACE_REGEX.replace(unglued, "$1 $2")
        }
    }
}

/**
 * Sanitizes conversational meta-prefixes and detects when an end-to-end audio dialogue model
 * (Doubao Seed-Realtime) chats back in the wrong language (e.g. `hello -> Hi there! How can I help you today?`)
 * or aborts mid-sentence due to full-duplex barge-in so stateless text translation can repair it seamlessly.
 */
object DoubaoOutputGuard {
    private val META_CHAT_PREFIXES = listOf(
        "你发的这段英文，翻译过来大致是：",
        "你发的这段话，翻译过来大致是：",
        "这段英文翻译过来大致是：",
        "这段英文翻译成中文是：",
        "这段话翻译成中文是：",
        "翻译过来大致是：",
        "翻译成中文大致是：",
        "翻译成中文是：",
        "中文翻译如下：",
        "翻译结果如下：",
        "翻译如下：",
        "中文翻译：",
        "翻译结果：",
        "意思是：",
        "Here is the translation:",
        "The translation is:",
        "Translated into English:",
    )

    private val CHATBOT_JAILBREAK_MARKERS = listOf(
        "how can i help",
        "what can i do for you",
        "nice to meet you! how",
        "i'm an ai",
        "i am an ai",
        "as an ai",
        "有什么可以帮您",
        "有什么我可以帮",
        "有什么能帮到",
        "很高兴为您服务",
        "我是豆包",
        "我叫豆包",
        "我是你的语音助手",
        "我是一个人工智能",
        "我是人工智能",
        "作为ai",
        "作为人工智能",
        "想聊点什么",
        "聊聊什么",
        "请问还有什么",
        "随时告诉我",
        "随时问我",
    )

    private val SPEECH_XML_TAG_REGEX = Regex("</?speech>", RegexOption.IGNORE_CASE)

    private val ENGLISH_FACTUAL_OR_YN_QUESTION_LEAD_REGEX = Regex(
        "^(?:what(?:'s|s|\\s+(?:is|are|was|were|do|does|did|can|could|will|would|should|time|kind|about))|" +
            "where(?:'s|s|\\s+(?:is|are|was|were|do|does|did|can|could|should))|" +
            "who(?:'s|s|\\s+(?:is|are|was|were|do|does|did|can))|" +
            "when(?:'s|s|\\s+(?:is|are|was|were|do|does|did|will|can|should))|" +
            "why(?:\\s+(?:is|are|was|were|do|does|did|don't|didn't|can't|won't))|" +
            "how(?:'s|s|\\s+(?:is|are|was|were|do|does|did|can|could|much|many|long|far|often|old|about))|" +
            "do\\s+you|does\\s+(?:he|she|it|this|that)|did\\s+(?:you|he|she|they|it)|" +
            "are\\s+(?:you|they|there|these|those)|is\\s+(?:there|this|that|it|he|she)|" +
            "have\\s+you|has\\s+(?:he|she|it)|can\\s+you\\s+tell)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val POLITE_REQUEST_PREFIX_REGEX = Regex(
        "^(?:could|would|can|will)\\s+you\\s+please\\b",
        RegexOption.IGNORE_CASE,
    )

    private val ZH_INTERROGATIVE_MARKERS = listOf(
        "？", "?", "吗", "呢", "什么", "啥", "谁", "哪", "怎么", "怎样", "如何",
        "为何", "为什么", "几", "多少", "多远", "多久", "多长", "多大", "能否",
        "是否", "可否", "有没有", "是不是", "对不对", "好不好", "行不行", "能不能",
        "会不会", "可以吗",
    )

    private fun isEnglishFactualOrYesNoQuestion(cleanTr: String): Boolean {
        if (cleanTr.isEmpty()) return false
        if (POLITE_REQUEST_PREFIX_REGEX.containsMatchIn(cleanTr)) return false
        if (ENGLISH_FACTUAL_OR_YN_QUESTION_LEAD_REGEX.containsMatchIn(cleanTr)) return true
        val hasQuestionMark = cleanTr.endsWith("?") || cleanTr.endsWith("？")
        val latinCount = cleanTr.count { it in 'a'..'z' || it in 'A'..'Z' }
        return hasQuestionMark && latinCount >= 6
    }

    fun sanitizeTranslation(raw: String): String {
        var s = SPEECH_XML_TAG_REGEX.replace(raw, "").trim()
        if (s.isEmpty()) return ""
        for (prefix in META_CHAT_PREFIXES) {
            if (s.startsWith(prefix, ignoreCase = true)) {
                s = s.substring(prefix.length).trim()
            }
        }
        return s
    }

    /**
     * Returns true when Doubao Seed-Realtime's end-to-end reply must be replaced by stateless
     * LLM text translation of [transcript] (wrong output language, Chinese conversational answer to
     * an English question/greeting, or severe barge-in mid-sentence cutoff).
     */
    fun needsStatelessRepair(
        transcript: String,
        cleanedTranslation: String,
        detectedSourceLang: String,
        foreignLang: ForeignLanguage,
        direction: TranslationDirection,
    ): Boolean {
        val cleanTr = transcript.trim()
        val cleanOut = cleanedTranslation.trim()
        if (cleanOut.isEmpty() || isPlaceholderTranslationText(cleanOut) || isSkippedOwnVoiceToken(cleanOut)) {
            return cleanTr.isNotEmpty()
        }

        val lowerOut = cleanOut.lowercase(Locale.US)
        if (CHATBOT_JAILBREAK_MARKERS.any { lowerOut.contains(it) }) {
            return true
        }

        val plan = resolveTurnDirection(detectedSourceLang, foreignLang, direction)
        if (plan.translateToZh) {
            // Expected output is Simplified Chinese: reject pure foreign output (e.g. "hello" -> "Hi there!...")
            val hanzi = cleanOut.count { it.code in 0x4E00..0x9FFF }
            val latin = cleanOut.count { it in 'a'..'z' || it in 'A'..'Z' }
            if (hanzi == 0 && latin >= 3) {
                return true
            }
            val srcWords = LiveSentenceSlicer.countWords(cleanTr)
            // Reject chatty Chinese greeting expansion (e.g. "hello" -> "你好！今天想聊点什么？" or 10+ Hanzi chatter)
            if (srcWords in 1..2 && cleanTr.length <= 16 && hanzi >= 9) {
                return true
            }
            // Reject Chinese conversational answers to English questions (e.g. "What's the weather in Beijing?" -> "北京今天晴朗，气温15度。")
            if (isEnglishFactualOrYesNoQuestion(cleanTr)) {
                val retainsInterrogative = ZH_INTERROGATIVE_MARKERS.any { cleanOut.contains(it) }
                if (!retainsInterrogative) {
                    return true
                }
            }
            // Detect severe barge-in cutoff on multi-sentence English input (e.g. 35 words -> 10 truncated chars)
            if (srcWords >= 16 && hanzi in 1..11) {
                return true
            }
            if (cleanOut.endsWith("……") || cleanOut.endsWith("...")) {
                if (srcWords >= 12 && !cleanTr.endsWith("...")) return true
            }
        } else {
            // Expected output is Foreign language: reject pure Chinese reply
            if (isWrongTargetLanguageOutput(cleanOut, foreignLang, TranslationDirection.ZH_TO_FOREIGN, isFinal = true)) {
                return true
            }
        }
        return false
    }
}
