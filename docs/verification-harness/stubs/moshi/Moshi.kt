package com.squareup.moshi

import java.io.IOException
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type

/* HARNESS-ONLY minimal stand-in for Moshi's Map<String, Any?> adapter (real Moshi 1.15.2 is used by Gradle). */
class JsonDataException(message: String) : RuntimeException(message)
class JsonEncodingException(message: String) : IOException(message)

abstract class JsonAdapter<T> {
    abstract fun fromJson(string: String): T?
    abstract fun toJson(value: T?): String
}

class Moshi private constructor() {
    class Builder { fun build(): Moshi = Moshi() }

    @Suppress("UNCHECKED_CAST")
    fun <T> adapter(type: Type): JsonAdapter<T> = object : JsonAdapter<T>() {
        override fun fromJson(string: String): T? {
            val v = MiniJson(string).parseDocument()
            if (type is ParameterizedType && (type.rawType == Map::class.java) && v != null && v !is Map<*, *>) {
                throw JsonDataException("Expected BEGIN_OBJECT")
            }
            return v as T?
        }
        override fun toJson(value: T?): String = MiniJson.write(value)
    }
}

object Types {
    @JvmStatic
    fun newParameterizedType(rawType: Type, vararg typeArguments: Type): ParameterizedType =
        object : ParameterizedType {
            override fun getActualTypeArguments(): Array<Type> = arrayOf(*typeArguments)
            override fun getRawType(): Type = rawType
            override fun getOwnerType(): Type? = null
        }
}

internal class MiniJson(private val s: String) {
    private var i = 0

    fun parseDocument(): Any? {
        skipWs()
        val v = parseValue()
        skipWs()
        if (i != s.length) throw JsonDataException("JSON document was not fully consumed.")
        return v
    }

    private fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
    private fun fail(msg: String): Nothing = throw JsonEncodingException("$msg at $i")

    private fun parseValue(): Any? {
        skipWs()
        if (i >= s.length) fail("Unexpected end")
        return when (val c = s[i]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> if (c == '-' || c.isDigit()) parseNumber() else fail("Unexpected char '$c'")
        }
    }

    private fun literal(word: String, v: Any?): Any? {
        if (!s.startsWith(word, i)) fail("Bad literal")
        i += word.length
        return v
    }

    private fun parseNumber(): Double {
        val st = i
        if (s[i] == '-') i++
        while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
        return s.substring(st, i).toDoubleOrNull() ?: fail("Bad number")
    }

    private fun parseString(): String {
        i++ // opening quote
        val sb = StringBuilder()
        while (true) {
            if (i >= s.length) fail("Unterminated string")
            val c = s[i++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (i >= s.length) fail("Bad escape")
                    when (val e = s[i++]) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                        'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                        '/' -> sb.append('/'); '\\' -> sb.append('\\'); '"' -> sb.append('"')
                        'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> fail("Bad escape \\$e")
                    }
                }
                else -> sb.append(c)
            }
        }
    }

    private fun parseArray(): List<Any?> {
        i++
        val out = ArrayList<Any?>()
        skipWs()
        if (i < s.length && s[i] == ']') { i++; return out }
        while (true) {
            out.add(parseValue())
            skipWs()
            if (i >= s.length) fail("Unterminated array")
            when (s[i++]) { ',' -> continue; ']' -> return out; else -> fail("Expected , or ]") }
        }
    }

    private fun parseObject(): Map<String, Any?> {
        i++
        val out = LinkedHashMap<String, Any?>()
        skipWs()
        if (i < s.length && s[i] == '}') { i++; return out }
        while (true) {
            skipWs()
            if (i >= s.length || s[i] != '"') fail("Expected name")
            val k = parseString()
            skipWs()
            if (i >= s.length || s[i++] != ':') fail("Expected :")
            out[k] = parseValue()
            skipWs()
            if (i >= s.length) fail("Unterminated object")
            when (s[i++]) { ',' -> continue; '}' -> return out; else -> fail("Expected , or }") }
        }
    }

    companion object {
        fun write(v: Any?): String = StringBuilder().also { write(it, v) }.toString()
        private fun write(sb: StringBuilder, v: Any?) {
            when (v) {
                null -> sb.append("null")
                is String -> quote(sb, v)
                is Boolean -> sb.append(v)
                is Number -> sb.append(v.toString())
                is Map<*, *> -> {
                    sb.append('{'); var first = true
                    for ((k, x) in v) { if (!first) sb.append(','); first = false; quote(sb, k.toString()); sb.append(':'); write(sb, x) }
                    sb.append('}')
                }
                is Iterable<*> -> {
                    sb.append('['); var first = true
                    for (x in v) { if (!first) sb.append(','); first = false; write(sb, x) }
                    sb.append(']')
                }
                else -> quote(sb, v.toString())
            }
        }
        private fun quote(sb: StringBuilder, s: String) {
            sb.append('"')
            for (c in s) when (c) {
                '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
            sb.append('"')
        }
    }
}
