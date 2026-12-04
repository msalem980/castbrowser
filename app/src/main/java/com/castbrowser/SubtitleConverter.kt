package com.castbrowser

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** Turns SRT, ASS/SSA or WebVTT text into WebVTT, which is what the Cast receiver can show. */
object SubtitleConverter {

    /** UTF-8 if valid, otherwise the usual legacy code page (Arabic subtitles are often Windows-1256). */
    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, Charsets.UTF_16BE)
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            val fallback = if (Locale.getDefault().language == "ar" || looksArabic(bytes)) "windows-1256" else "windows-1252"
            String(bytes, Charset.forName(fallback))
        }
    }

    private fun looksArabic(bytes: ByteArray): Boolean {
        // In Windows-1256 most Arabic letters sit in 0xC1..0xED.
        var high = 0
        var arabicRange = 0
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v >= 0x80) { high++; if (v in 0xC1..0xED) arabicRange++ }
        }
        return high > 20 && arabicRange * 10 > high * 7
    }

    fun toVtt(raw: String): String {
        val text = raw.removePrefix("﻿").replace("\r\n", "\n").replace('\r', '\n')
        val t = text.trimStart()
        return when {
            t.startsWith("WEBVTT") -> text
            t.startsWith("[Script Info]") || t.contains("\nDialogue:") || t.startsWith("Dialogue:") -> assToVtt(text)
            else -> srtToVtt(text)
        }
    }

    private val srtTime = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")

    private fun srtToVtt(s: String): String {
        val sb = StringBuilder("WEBVTT\n\n")
        for (block in s.split(Regex("\n\\s*\n"))) {
            val lines = block.trim('\n').lines()
            val idx = lines.indexOfFirst { srtTime.containsMatchIn(it) }
            if (idx < 0) continue
            val g = srtTime.find(lines[idx])!!.groupValues
            val start = ms(g[1], g[2], g[3], g[4])
            val end = ms(g[5], g[6], g[7], g[8])
            val body = lines.drop(idx + 1).map { cleanSrt(it) }.filter { it.isNotBlank() }
            if (body.isEmpty()) continue
            sb.append(fmt(start)).append(" --> ").append(fmt(end)).append('\n')
            body.forEach { sb.append(it).append('\n') }
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun cleanSrt(line: String): String = line
        .replace(Regex("""\{\\[^}]*\}"""), "")
        .replace(Regex("""</?font[^>]*>""", RegexOption.IGNORE_CASE), "")
        .replace("-->", "->")

    private fun ms(h: String, m: String, s: String, frac: String): Long =
        ((h.toLong() * 60 + m.toLong()) * 60 + s.toLong()) * 1000 + frac.padEnd(3, '0').take(3).toLong()

    private fun fmt(t: Long): String {
        val h = t / 3_600_000
        val m = (t / 60_000) % 60
        val s = (t / 1000) % 60
        val ms = t % 1000
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", h, m, s, ms)
    }

    private data class Cue(val start: Long, val end: Long, val text: String)

    private val assTime = Regex("""(\d+):(\d{1,2}):(\d{1,2})[.:](\d{1,3})""")

    private fun assTimeMs(v: String): Long? {
        val g = assTime.find(v.trim())?.groupValues ?: return null
        // ASS uses centiseconds ("0:01:02.35")
        val frac = if (g[4].length == 2) g[4].toLong() * 10 else g[4].padEnd(3, '0').take(3).toLong()
        return ((g[1].toLong() * 60 + g[2].toLong()) * 60 + g[3].toLong()) * 1000 + frac
    }

    private fun assToVtt(s: String): String {
        var fields = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        val cues = ArrayList<Cue>()
        var inEvents = false
        for (rawLine in s.lines()) {
            val line = rawLine.trim()
            if (line.startsWith("[")) { inEvents = line.equals("[Events]", true); continue }
            if (!inEvents && !line.startsWith("Dialogue:")) continue
            if (line.startsWith("Format:", true)) {
                fields = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
                continue
            }
            if (!line.startsWith("Dialogue:")) continue
            val values = line.substringAfter(':').split(',', limit = fields.size)
            if (values.size < fields.size) continue
            val start = assTimeMs(values.getOrNull(fields.indexOf("start")) ?: continue) ?: continue
            val end = assTimeMs(values.getOrNull(fields.indexOf("end")) ?: continue) ?: continue
            val rawText = values[fields.indexOf("text").let { if (it < 0) fields.size - 1 else it }]
            if (rawText.contains("\\p1") || rawText.contains("\\p2")) continue // vector drawings, not text
            val text = rawText
                .replace(Regex("""\{[^}]*\}"""), "")
                .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
                .replace("-->", "->")
                .lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            if (text.isNotEmpty() && end > start) cues += Cue(start, end, text)
        }
        cues.sortBy { it.start }
        val sb = StringBuilder("WEBVTT\n\n")
        for (c in cues) sb.append(fmt(c.start)).append(" --> ").append(fmt(c.end)).append('\n').append(c.text).append("\n\n")
        return sb.toString()
    }
}
