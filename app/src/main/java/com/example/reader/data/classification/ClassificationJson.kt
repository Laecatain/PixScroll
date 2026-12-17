package com.example.reader.data.classification

import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Reader
import java.io.Writer

internal const val MAX_ROWS = 50_000
private const val MAX_BYTES = 32 * 1024 * 1024
private const val MAX_STRING = 16_384
internal const val MAX_JSON_OBJECTS = 500_000

private class LimitedInput(input: InputStream) : FilterInputStream(input) {
    private var remaining = MAX_BYTES
    override fun read(): Int = super.read().also { if (it >= 0 && --remaining < 0) tooLarge() }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
        super.read(bytes, offset, minOf(length, remaining + 1)).also {
            if (it > 0) remaining -= it
            if (remaining < 0) tooLarge()
        }
}

private class LimitedOutput(output: OutputStream, private val overflow: () -> Nothing) : FilterOutputStream(output) {
    private var remaining = MAX_BYTES
    override fun write(value: Int) { reserve(1); out.write(value) }
    override fun write(bytes: ByteArray, offset: Int, length: Int) { reserve(length); out.write(bytes, offset, length) }
    private fun reserve(length: Int) { remaining -= length; if (remaining < 0) overflow() }
}

private fun tooLarge(): Nothing = invalidClassification("Classification JSON exceeds 32 MiB")

/** A fixed-schema streaming reader, including strict traversal of ignored fields. */
internal class ClassificationJson(input: InputStream) {
    private val reader: Reader = InputStreamReader(LimitedInput(input), Charsets.UTF_8.newDecoder()).buffered()
    private var ch = reader.read()
    private var depth = 0
    private var objectCount = 0

    init { if (ch == 0xfeff) advance() }

    fun finish() { whitespace(); requireJson(ch == -1) }

    fun obj(member: (String) -> Unit) {
        if (++objectCount > MAX_JSON_OBJECTS) invalidClassification("Too many JSON objects")
        val seen = hashSetOf<String>()
        container('{', '}') {
            val key = string()
            if (!seen.add(key)) invalidClassification("Duplicate JSON object member")
            if (seen.size > 128) invalidClassification("Too many JSON object members")
            expect(':')
            member(key)
        }
    }

    fun array(limit: Int, element: () -> Unit) {
        var count = 0
        container('[', ']') {
            if (++count > limit) invalidClassification("Classification JSON array exceeds its limit")
            element()
        }
    }

    private fun container(open: Char, close: Char, entry: () -> Unit) {
        if (++depth > 24) invalidClassification("Classification JSON is nested too deeply")
        expect(open)
        whitespace()
        if (ch != close.code) {
            while (true) {
                entry()
                whitespace()
                if (ch == close.code) break
                expect(',')
            }
        }
        expect(close)
        depth--
    }

    fun optionalString(): String? {
        whitespace()
        return if (ch == 'n'.code) { literal("null"); null } else string()
    }

    /** Read a previously ignored hint without rejecting legacy values of another JSON type. */
    fun matchesString(expected: String): Boolean {
        whitespace()
        if (ch == '"'.code) return string() == expected
        skip()
        return false
    }

    fun string(max: Int = MAX_STRING): String {
        expect('"')
        val value = StringBuilder()
        while (ch != '"'.code) {
            requireJson(ch >= 0x20)
            val code = if (ch == '\\'.code) {
                advance()
                when (val escape = ch) {
                    '"'.code, '\\'.code, '/'.code -> { advance(); escape }
                    'b'.code -> { advance(); 8 }
                    'f'.code -> { advance(); 12 }
                    'n'.code -> { advance(); 10 }
                    'r'.code -> { advance(); 13 }
                    't'.code -> { advance(); 9 }
                    'u'.code -> {
                        var codePoint = 0
                        repeat(4) {
                            advance()
                            codePoint = codePoint * 16 + (hexDigit() ?: invalidClassification("Invalid JSON escape"))
                        }
                        advance()
                        codePoint
                    }
                    else -> invalidClassification("Invalid JSON escape")
                }
            } else ch.also { advance() }
            if (value.length == max) invalidClassification("Classification string exceeds its limit")
            value.append(code.toChar())
        }
        advance()
        val result = value.toString()
        requireJson(validUtf16(result))
        return result
    }

    private fun hexDigit(): Int? = when (ch) {
        in '0'.code..'9'.code -> ch - '0'.code
        in 'a'.code..'f'.code -> ch - 'a'.code + 10
        in 'A'.code..'F'.code -> ch - 'A'.code + 10
        else -> null
    }

    fun long(): Long = number().toLongOrNull() ?: invalidClassification("Expected a JSON integer")

    private fun number(): String {
        whitespace()
        return buildString {
            fun take() {
                if (length == 128) invalidClassification("JSON number is too long")
                append(ch.toChar()); advance()
            }
            fun digits() {
                requireJson(ch in '0'.code..'9'.code)
                while (ch in '0'.code..'9'.code) take()
            }
            if (ch == '-'.code) take()
            if (ch == '0'.code) take() else digits()
            if (ch == '.'.code) { take(); digits() }
            if (ch == 'e'.code || ch == 'E'.code) {
                take()
                if (ch == '+'.code || ch == '-'.code) take()
                digits()
            }
        }
    }

    fun skip() {
        whitespace()
        when (ch) {
            '{'.code -> obj { skip() }
            '['.code -> array(MAX_ROWS) { skip() }
            '"'.code -> string()
            't'.code -> literal("true")
            'f'.code -> literal("false")
            'n'.code -> literal("null")
            else -> number()
        }
    }

    private fun literal(value: String) { for (char in value) { requireJson(ch == char.code); advance() } }
    private fun expect(char: Char) { whitespace(); requireJson(ch == char.code); advance() }
    private fun whitespace() { while (ch == 32 || ch == 9 || ch == 10 || ch == 13) advance() }
    private fun advance() { ch = reader.read() }
}

internal fun requireJson(ok: Boolean) { if (!ok) invalidClassification("Invalid classification JSON") }

private fun validUtf16(value: String): Boolean {
    var i = 0
    while (i < value.length) {
        val char = value[i++]
        if (char.isHighSurrogate()) {
            if (i == value.length || !value[i++].isLowSurrogate()) return false
        } else if (char.isLowSurrogate()) return false
    }
    return true
}

internal fun jsonWriter(output: OutputStream, overflow: () -> Nothing = ::tooLarge): Writer =
    OutputStreamWriter(LimitedOutput(output, overflow), Charsets.UTF_8.newEncoder()).buffered()

internal fun Writer.jsonString(value: String) {
    write('"'.code)
    for (char in value) {
        when (char) {
            '"', '\\' -> { write('\\'.code); write(char.code) }
            in '\u0000'..'\u001f' -> { write("\\u00"); write(char.code.toString(16).padStart(2, '0')) }
            else -> write(char.code)
        }
    }
    write('"'.code)
}

internal fun Writer.jsonIdentity(identity: VideoIdentity) {
    write("\"mediaKey\":"); jsonString(identity.mediaKey)
    write(",\"name\":"); jsonString(identity.stamp.name)
    write(",\"path\":"); jsonString(identity.stamp.path)
    write(",\"size\":${identity.stamp.size},\"dateModified\":${identity.stamp.dateModified}")
}

internal fun <T> Writer.jsonArray(items: Iterable<T>, render: Writer.(T) -> Unit) {
    write('['.code)
    var first = true
    for (item in items) {
        if (!first) write(','.code)
        first = false
        render(item)
    }
    write(']'.code)
}
