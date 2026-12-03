package io.github.mhaw.readwisecar.tts

import org.jsoup.Jsoup

object ArticleParser {
    private val urlRegex = Regex("https?://\\S+")
    private val citationRegex = Regex("\\[\\d+\\]")
    private val multiSpaceRegex = Regex("\\s+")
    private val blockSelector = "h1, h2, h3, h4, p, li, blockquote"
    private val headingTags = setOf("h1", "h2", "h3", "h4")

    // Progressive ramp-up for instant playback start & zero CPU underruns on Kokoro-82M:
    // Chunk 0 (<=240 chars): synthesizes in ~1s, plays ~10-12s
    // Chunk 1 (<=550 chars): synthesizes in ~3-4s while chunk 0 plays
    // Chunks 2+ (<=1,100 chars): ~50s sections (~10 sections per 9-min article), ~7s synth time
    private const val FIRST_CHUNK_MAX_CHARS = 240
    private const val SECOND_CHUNK_MAX_CHARS = 550
    private const val CHAPTER_MAX_CHARS = 1100
    private const val HEADING_SPLIT_MIN_CHARS = 360
    // Keep individual sentences comfortably below Kokoro-82M's 510-phoneme ceiling
    private const val MAX_SENTENCE_CHARS = 360

    private fun limitForChunk(chunkCountSoFar: Int): Int = when (chunkCountSoFar) {
        0 -> FIRST_CHUNK_MAX_CHARS
        1 -> SECOND_CHUNK_MAX_CHARS
        else -> CHAPTER_MAX_CHARS
    }

    private fun splitOversizedSentence(sentence: String): List<String> {
        val clean = sentence.trim()
        if (clean.length <= MAX_SENTENCE_CHARS) return listOf(clean)

        val pieces = mutableListOf<String>()
        val clauseBuf = StringBuilder()
        // Leave room for the "." appended when a piece is flushed
        val bufLimit = MAX_SENTENCE_CHARS - 1
        for (clause in clean.split(Regex("(?<=[,;:])\\s+"))) {
            if (clauseBuf.isNotEmpty() && clauseBuf.length + clause.length + 1 > bufLimit) {
                pieces.add(clauseBuf.toString().trim().let { if (it.last() !in setOf('.', '!', '?')) "$it." else it })
                clauseBuf.clear()
            }
            if (clause.length <= bufLimit) {
                if (clauseBuf.isNotEmpty()) clauseBuf.append(' ')
                clauseBuf.append(clause)
            } else {
                // Hard wrap long punctuation-free spans on word boundaries
                for (word in clause.split(' ')) {
                    if (clauseBuf.isNotEmpty() && clauseBuf.length + word.length + 1 > bufLimit) {
                        pieces.add(clauseBuf.toString().trim() + ".")
                        clauseBuf.clear()
                    }
                    if (clauseBuf.isNotEmpty()) clauseBuf.append(' ')
                    clauseBuf.append(word)
                }
            }
        }
        val tail = clauseBuf.toString().trim()
        if (tail.isNotEmpty()) pieces.add(tail)
        return pieces
    }

    fun toSpeechChunks(html: String, title: String, author: String): List<String> {
        val doc = Jsoup.parse(html)
        doc.select("script, style, nav, footer, aside, figcaption, sup, noscript, svg, iframe, form").remove()

        // Replace code blocks and large data tables with brief spoken placeholders
        doc.select("pre").forEach { el ->
            if (el.text().trim().length >= 20) {
                el.replaceWith(org.jsoup.nodes.Element("p").text("Code block skipped."))
            } else {
                el.remove()
            }
        }
        doc.select("table").forEach { el ->
            if (el.text().trim().length >= 300) {
                el.replaceWith(org.jsoup.nodes.Element("p").text("Table skipped."))
            }
        }

        // Skip outer wrapper tags (e.g. <li> or <blockquote> containing inner <p>) to avoid duplicate reads
        val leafBlocks = doc.select(blockSelector).filter { el ->
            el.select(blockSelector).size == 1
        }
        val rawEntries = if (leafBlocks.isNotEmpty()) {
            leafBlocks.map { it.tagName().lowercase() to it.text() }
        } else {
            listOf("p" to doc.body().text())
        }

        val chunks = mutableListOf<String>()
        val current = StringBuilder("$title, by $author.")

        fun flushCurrent() {
            val built = current.toString().trim()
            if (built.isNotEmpty()) {
                chunks.add(built)
                current.clear()
            }
        }

        fun appendSentence(sentence: String) {
            for (part in splitOversizedSentence(sentence)) {
                val limit = limitForChunk(chunks.size)
                if (current.isNotEmpty() && current.length + part.length + 1 > limit) {
                    flushCurrent()
                }
                if (current.isNotEmpty()) current.append(' ')
                current.append(part)
            }
        }

        fun appendWithLimit(segment: String) {
            val sentences = segment.split(Regex("(?<=[.!?])\\s+"))
            val hasOversized = sentences.any { it.length > MAX_SENTENCE_CHARS }
            val limit = limitForChunk(chunks.size)
            if (!hasOversized) {
                if (current.isNotEmpty() && current.length + segment.length + 2 > limit) {
                    flushCurrent()
                }
                val activeLimit = limitForChunk(chunks.size)
                if (segment.length <= activeLimit) {
                    if (current.isNotEmpty()) current.append("\n\n")
                    current.append(segment)
                    return
                }
            }
            for (sentence in sentences) {
                if (sentence.isNotBlank()) appendSentence(sentence)
            }
        }

        for ((tag, raw) in rawEntries) {
            var text = raw
                .replace(urlRegex, "")
                .replace(citationRegex, "")
                .replace("—", ", ")
                .replace("–", ", ")
                .replace(multiSpaceRegex, " ")
                .trim()

            if (text.length < 3) continue

            val isHeading = tag in headingTags
            if (isHeading && text.last() !in setOf('.', '!', '?', ':')) {
                text = "$text."
            }

            if (isHeading && chunks.isNotEmpty() && current.length >= HEADING_SPLIT_MIN_CHARS) {
                flushCurrent()
            }

            appendWithLimit(text)
        }

        flushCurrent()
        return chunks
    }
}
