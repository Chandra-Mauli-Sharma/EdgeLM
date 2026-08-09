package ai.edgelm.runtime

import android.graphics.Color
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/**
 * A small Markdown → Spannable renderer for chat bubbles.
 *
 * Hand-rolled rather than pulling in Markwon: we need one function, the models emit a
 * narrow subset of Markdown, and a full CommonMark parser is a large dependency to carry
 * into a runtime whose whole pitch is not shipping things apps don't need.
 *
 * Two constraints shape it, and both come from STREAMING — this is re-rendered on every
 * token, not once at the end:
 *
 *  1. It must be cheap. Everything is a single pass with no regex backtracking over the
 *     whole document, so a few KB re-parsed 60 times a second is still nothing.
 *  2. It must degrade gracefully on half-written syntax. Mid-stream you constantly see a
 *     lone `**` or an unterminated fence. Unmatched markers are left as literal text
 *     rather than swallowing the rest of the message — otherwise the bubble visibly
 *     "flips" to bold as the model types the second asterisk.
 */
object Markdown {

    /** Colours the caller's theme supplies, so this file owns no palette. */
    data class Opts(
        val codeBg: Int,
        val codeFg: Int,
        val accent: Int,
        val muted: Int,
    )

    fun render(src: String, o: Opts): CharSequence {
        val out = SpannableStringBuilder()
        val lines = src.split("\n")
        var i = 0
        var inFence = false
        var fenceStart = -1

        while (i < lines.size) {
            val line = lines[i]

            // ---- fenced code blocks ------------------------------------------------
            if (line.trimStart().startsWith("```")) {
                if (!inFence) {
                    inFence = true
                    fenceStart = out.length
                } else {
                    inFence = false
                    codeBlock(out, fenceStart, o)
                }
                i++
                continue
            }
            if (inFence) {
                out.append(line).append('\n')
                i++
                continue
            }

            // ---- block level -------------------------------------------------------
            val trimmed = line.trimStart()
            when {
                // Headings: size instead of "# " so the marker doesn't survive into the text.
                trimmed.startsWith("#") -> {
                    val level = trimmed.takeWhile { it == '#' }.length.coerceAtMost(6)
                    val body = trimmed.drop(level).trimStart()
                    val start = out.length
                    inline(out, body, o)
                    val scale = when (level) { 1 -> 1.32f; 2 -> 1.20f; 3 -> 1.10f; else -> 1.04f }
                    out.setSpan(RelativeSizeSpan(scale), start, out.length, SPAN)
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, SPAN)
                }
                // Bullets: real • and a hanging indent, so wrapped lines line up.
                trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ") -> {
                    val start = out.length
                    out.append("•  ")
                    inline(out, trimmed.drop(2), o)
                    out.setSpan(LeadingMarginSpan.Standard(0, 44), start, out.length, SPAN)
                }
                // Ordered lists keep their numbers; only the indent is added.
                ORDERED.matches(trimmed) -> {
                    val start = out.length
                    inline(out, trimmed, o)
                    out.setSpan(LeadingMarginSpan.Standard(0, 44), start, out.length, SPAN)
                }
                trimmed.startsWith("> ") -> {
                    val start = out.length
                    inline(out, trimmed.drop(2), o)
                    out.setSpan(ForegroundColorSpan(o.muted), start, out.length, SPAN)
                    out.setSpan(LeadingMarginSpan.Standard(28, 28), start, out.length, SPAN)
                }
                // A horizontal rule as a row of box-drawing characters — cheaper than a
                // custom span and looks right in a monospace-adjacent bubble.
                trimmed == "---" || trimmed == "***" || trimmed == "___" -> {
                    val start = out.length
                    out.append("────────────")
                    out.setSpan(ForegroundColorSpan(o.muted), start, out.length, SPAN)
                }
                else -> inline(out, line, o)
            }
            if (i < lines.size - 1) out.append('\n')
            i++
        }
        // An unterminated fence is the normal mid-stream state — style what's there so far.
        if (inFence && fenceStart >= 0) codeBlock(out, fenceStart, o)
        return out
    }

    private const val SPAN = Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
    private val ORDERED = Regex("""^\d+\.\s.*""")

    private fun codeBlock(out: SpannableStringBuilder, start: Int, o: Opts) {
        if (start >= out.length) return
        out.setSpan(TypefaceSpan("monospace"), start, out.length, SPAN)
        out.setSpan(BackgroundColorSpan(o.codeBg), start, out.length, SPAN)
        out.setSpan(ForegroundColorSpan(o.codeFg), start, out.length, SPAN)
        out.setSpan(RelativeSizeSpan(0.92f), start, out.length, SPAN)
    }

    /**
     * Inline spans: `code`, **bold**, *italic*, ~~strike~~, [text](url).
     *
     * Scans once, left to right. A marker with no partner is emitted literally — that's the
     * graceful-degradation rule, and it's why this doesn't use regex: a regex that matched
     * unbalanced markers would reformat the whole tail of a streaming message.
     */
    private fun inline(out: SpannableStringBuilder, s: String, o: Opts) {
        var i = 0
        while (i < s.length) {
            val c = s[i]

            // `code` — checked first so markers inside code stay literal.
            if (c == '`') {
                val end = s.indexOf('`', i + 1)
                if (end > i) {
                    val start = out.length
                    out.append(s, i + 1, end)
                    out.setSpan(TypefaceSpan("monospace"), start, out.length, SPAN)
                    out.setSpan(BackgroundColorSpan(o.codeBg), start, out.length, SPAN)
                    out.setSpan(ForegroundColorSpan(o.accent), start, out.length, SPAN)
                    i = end + 1
                    continue
                }
            }

            // **bold** / __bold__
            if ((c == '*' || c == '_') && i + 1 < s.length && s[i + 1] == c) {
                val marker = "$c$c"
                val end = s.indexOf(marker, i + 2)
                if (end > i + 1) {
                    val start = out.length
                    inline(out, s.substring(i + 2, end), o)
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, SPAN)
                    i = end + 2
                    continue
                }
            }

            // *italic* / _italic_ — require a non-space after the marker so a lone asterisk
            // in prose ("2 * 3") isn't treated as emphasis.
            if ((c == '*' || c == '_') && i + 1 < s.length && !s[i + 1].isWhitespace()) {
                val end = s.indexOf(c, i + 1)
                if (end > i + 1) {
                    val start = out.length
                    inline(out, s.substring(i + 1, end), o)
                    out.setSpan(StyleSpan(Typeface.ITALIC), start, out.length, SPAN)
                    i = end + 1
                    continue
                }
            }

            // ~~strikethrough~~
            if (c == '~' && i + 1 < s.length && s[i + 1] == '~') {
                val end = s.indexOf("~~", i + 2)
                if (end > i + 1) {
                    val start = out.length
                    inline(out, s.substring(i + 2, end), o)
                    out.setSpan(StrikethroughSpan(), start, out.length, SPAN)
                    i = end + 2
                    continue
                }
            }

            // [label](url) — the label is shown, accented. Not made clickable: this is a
            // local runtime console and a model-authored URL is not something to hand a
            // one-tap launcher to.
            if (c == '[') {
                val close = s.indexOf(']', i + 1)
                if (close > i && close + 1 < s.length && s[close + 1] == '(') {
                    val paren = s.indexOf(')', close + 2)
                    if (paren > close) {
                        val start = out.length
                        inline(out, s.substring(i + 1, close), o)
                        out.setSpan(ForegroundColorSpan(o.accent), start, out.length, SPAN)
                        i = paren + 1
                        continue
                    }
                }
            }

            out.append(c)
            i++
        }
    }
}
