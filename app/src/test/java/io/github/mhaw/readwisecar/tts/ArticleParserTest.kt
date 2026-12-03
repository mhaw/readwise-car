package io.github.mhaw.readwisecar.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArticleParserTest {

    private fun parse(body: String, title: String = "Title", author: String = "Author") =
        ArticleParser.toSpeechChunks("<html><body>$body</body></html>", title, author)

    private fun spoken(chunks: List<String>) = chunks.joinToString(" ")

    private fun words(text: String) = Regex("[A-Za-z0-9]+").findAll(text).map { it.value }.toList()

    private fun sentence(i: Int) = "Sentence number $i talks about something moderately interesting."

    private fun longArticle(paragraphs: Int = 40, sentencesPer: Int = 4) =
        (0 until paragraphs).joinToString("") { p ->
            "<p>" + (0 until sentencesPer).joinToString(" ") { s -> sentence(p * sentencesPer + s) } + "</p>"
        }

    @Test
    fun `first chunk starts with title and author`() {
        val chunks = parse("<p>Hello world, this is the body.</p>", title = "My Article", author = "Jane Doe")
        assertTrue(chunks.first().startsWith("My Article, by Jane Doe."))
        assertTrue(chunks.first().contains("Hello world, this is the body."))
    }

    @Test
    fun `chunk sizes ramp up from 240 to 550 to 1100`() {
        val chunks = parse(longArticle())
        assertTrue("expected several chunks, got ${chunks.size}", chunks.size >= 4)
        assertTrue("chunk 0 is ${chunks[0].length}", chunks[0].length <= 240)
        assertTrue("chunk 1 is ${chunks[1].length}", chunks[1].length <= 550)
        chunks.drop(2).forEachIndexed { i, c -> assertTrue("chunk ${i + 2} is ${c.length}", c.length <= 1100) }
        assertTrue("later chunks should be larger than the first", chunks[2].length > chunks[0].length)
    }

    @Test
    fun `no words are lost or reordered across chunks`() {
        val html = longArticle(paragraphs = 25)
        val expected = listOf("Title", "by", "Author") + words(html.replace(Regex("<[^>]+>"), " "))
        assertEquals(expected, words(spoken(parse(html))))
    }

    @Test
    fun `oversized punctuation-free sentence is split on word boundaries`() {
        val longRun = (1..200).joinToString(" ") { "word$it" }
        val chunks = parse("<p>$longRun</p>")
        assertEquals(listOf("Title", "by", "Author") + (1..200).map { "word$it" }, words(spoken(chunks)))
        val pieces = spoken(chunks).split(Regex("(?<=\\.)\\s+"))
        pieces.forEach { assertTrue("piece of ${it.length} chars exceeds Kokoro limit", it.length <= 360) }
    }

    @Test
    fun `long sentence with commas splits at clauses`() {
        val clauses = (1..30).joinToString(", ") { "clause number $it here" }
        val text = spoken(parse("<p>$clauses.</p>"))
        assertTrue(text.contains("clause number 1 here"))
        assertTrue(text.contains("clause number 30 here"))
        text.split(Regex("(?<=\\.)\\s+")).forEach { assertTrue(it.length <= 360) }
    }

    @Test
    fun `long code block is replaced with spoken notice`() {
        val text = spoken(parse("<p>Before code.</p><pre>val x = computeSomethingLong(a, b, c)</pre><p>After code.</p>"))
        assertTrue(text.contains("Code block skipped."))
        assertFalse(text.contains("computeSomethingLong"))
    }

    @Test
    fun `short code block is dropped silently`() {
        val text = spoken(parse("<p>Before code.</p><pre>x = 1</pre><p>After code.</p>"))
        assertFalse(text.contains("Code block skipped."))
        assertFalse(text.contains("x = 1"))
    }

    @Test
    fun `large table is replaced with spoken notice`() {
        val rows = (1..40).joinToString("") { "<tr><td>row $it</td><td>value $it</td></tr>" }
        val text = spoken(parse("<p>Intro paragraph.</p><table>$rows</table>"))
        assertTrue(text.contains("Table skipped."))
        assertFalse(text.contains("value 17"))
    }

    @Test
    fun `page chrome is stripped`() {
        val text = spoken(
            parse(
                "<nav><p>Home | About</p></nav><p>Real content here.</p>" +
                    "<aside><p>Related links</p></aside><footer><p>Copyright</p></footer>" +
                    "<script>alert('x')</script><figure><figcaption>Photo credit</figcaption></figure>"
            )
        )
        assertTrue(text.contains("Real content here."))
        listOf("Home", "Related", "Copyright", "alert", "Photo credit").forEach { assertFalse(it, text.contains(it)) }
    }

    @Test
    fun `nested blocks are read once`() {
        val text = spoken(parse("<ul><li><p>Nested item text.</p></li></ul><blockquote><p>Quoted text.</p></blockquote>"))
        assertEquals(1, Regex("Nested item text").findAll(text).count())
        assertEquals(1, Regex("Quoted text").findAll(text).count())
    }

    @Test
    fun `urls, citations and footnote markers are removed`() {
        val text = spoken(parse("<p>See https://example.com/page for more[12] details<sup>3</sup> today.</p>"))
        assertFalse(text.contains("http"))
        assertFalse(text.contains("[12]"))
        assertFalse(text.contains("3"))
        assertTrue(text.contains("for more details today."))
    }

    @Test
    fun `dashes become pauses`() {
        val text = spoken(parse("<p>First part—second part–third part.</p>"))
        assertTrue(text.contains("First part, second part, third part."))
    }

    @Test
    fun `headings get terminal punctuation`() {
        val text = spoken(parse("<h2>A Section Heading</h2><p>Body text.</p><h3>Question?</h3><p>More text.</p>"))
        assertTrue(text.contains("A Section Heading."))
        assertTrue(text.contains("Question?"))
        assertFalse(text.contains("Question?."))
    }

    @Test
    fun `heading starts a new chunk once current chunk is long enough`() {
        // ~3 paragraphs fill chunk 0, ~8 fill chunk 1, leaving ~8 (>=360 chars) in chunk 2 before the heading
        val body = (0 until 19).joinToString("") { "<p>${sentence(it)}</p>" } + "<h2>New Section</h2><p>Section body.</p>"
        val chunks = parse(body)
        val idx = chunks.indexOfFirst { it.startsWith("New Section.") }
        assertTrue("heading did not start a chunk: $chunks", idx >= 2)
        // The split must come from the heading rule, not from the size limit
        assertTrue(chunks[idx - 1].length >= 360)
        assertTrue(chunks[idx - 1].length + chunks[idx].length + 2 <= 1100)
    }

    @Test
    fun `falls back to body text when there are no block elements`() {
        val chunks = parse("<div>Just some loose text in a div.</div>")
        assertTrue(spoken(chunks).contains("Just some loose text in a div."))
    }

    @Test
    fun `fragments shorter than three characters are skipped`() {
        val text = spoken(parse("<p>OK</p><p>Real paragraph.</p>"))
        assertFalse(text.contains("OK"))
        assertTrue(text.contains("Real paragraph."))
    }

    @Test
    fun `empty article still yields the intro`() {
        assertEquals(listOf("Title, by Author."), parse(""))
    }
}
