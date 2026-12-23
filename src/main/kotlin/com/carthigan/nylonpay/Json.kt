package com.carthigan.nylonpay

import java.util.TreeMap

internal object Json {

    fun serialize(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> value.toString()
        is Double, is Float -> {
            val d = (value as Number).toDouble()
            if (d.isFinite() && d == d.toLong().toDouble()) {
                d.toLong().toString()
            } else {
                d.toString()
            }
        }
        is Number -> value.toString()
        is String -> buildString {
            append('"')
            for (ch in value) {
                when {
                    ch == '\\' -> append("\\\\")
                    ch == '"' -> append("\\\"")
                    ch == '\n' -> append("\\n")
                    ch == '\r' -> append("\\r")
                    ch == '\t' -> append("\\t")
                    ch == '\b' -> append("\\b")
                    ch == '\u000C' -> append("\\f")
                    ch.code < 0x20 -> append("\\u%04x".format(ch.code))
                    else -> append(ch)
                }
            }
            append('"')
        }
        is Map<*, *> -> {
            val sorted = TreeMap<String, Any?>(compareBy { it })
            value.forEach { (k, v) -> if (k != null) sorted[k.toString()] = v }
            sorted.entries.joinToString(",", "{", "}") { (k, v) ->
                "${serialize(k)}:${serialize(v)}"
            }
        }
        is Collection<*> -> value.joinToString(",", "[", "]") { serialize(it) }
        is Array<*> -> value.joinToString(",", "[", "]") { serialize(it) }
        else -> serialize(value.toString())
    }

    fun parse(json: String): Map<String, Any?> {
        val parser = Parser(tokenize(json))
        return parser.parseObject()
    }

    private class Parser(private val tokens: List<String>) {
        var pos = 0

        fun parseObject(): Map<String, Any?> {
            if (pos < tokens.size && tokens[pos] == "{") pos++
            val map = linkedMapOf<String, Any?>()
            while (pos < tokens.size && tokens[pos] != "}") {
                val rawKey = tokens[pos++]
                val key = if (rawKey.startsWith("\"") && rawKey.endsWith("\"") && rawKey.length >= 2) {
                    unescapeString(rawKey.substring(1, rawKey.length - 1))
                } else {
                    rawKey
                }
                if (pos < tokens.size && tokens[pos] == ":") pos++
                map[key] = parseValue()
                if (pos < tokens.size && tokens[pos] == ",") pos++
            }
            if (pos < tokens.size && tokens[pos] == "}") pos++
            return map
        }

        fun parseValue(): Any? {
            if (pos >= tokens.size) return null
            return when (val token = tokens[pos]) {
                "{" -> { pos++; parseObject() }
                "[" -> { pos++; parseArray() }
                "null" -> { pos++; null }
                "true" -> { pos++; true }
                "false" -> { pos++; false }
                else -> {
                    pos++
                    if (token.startsWith("\"") && token.endsWith("\"") && token.length >= 2) {
                        unescapeString(token.substring(1, token.length - 1))
                    } else {
                        token.toLongOrNull() ?: token.toDoubleOrNull() ?: token
                    }
                }
            }
        }

        private fun unescapeString(raw: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < raw.length) {
                if (raw[i] == '\\' && i + 1 < raw.length) {
                    when (raw[i + 1]) {
                        '"' -> { sb.append('"'); i += 2 }
                        '\\' -> { sb.append('\\'); i += 2 }
                        '/' -> { sb.append('/'); i += 2 }
                        'b' -> { sb.append('\b'); i += 2 }
                        'f' -> { sb.append('\u000C'); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'u' -> {
                            if (i + 5 < raw.length) {
                                val hex = raw.substring(i + 2, i + 6)
                                hex.toIntOrNull(16)?.let { sb.append(it.toChar()) } ?: sb.append("\\u$hex")
                                i += 6
                            } else {
                                sb.append(raw[i]); i++
                            }
                        }
                        else -> { sb.append(raw[i + 1]); i += 2 }
                    }
                } else {
                    sb.append(raw[i]); i++
                }
            }
            return sb.toString()
        }

        fun parseArray(): List<Any?> {
            if (pos < tokens.size && tokens[pos] == "[") pos++
            val list = mutableListOf<Any?>()
            while (pos < tokens.size && tokens[pos] != "]") {
                list.add(parseValue())
                if (pos < tokens.size && tokens[pos] == ",") pos++
            }
            if (pos < tokens.size && tokens[pos] == "]") pos++
            return list
        }
    }

    private fun tokenize(json: String): List<String> {
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < json.length) {
            when (json[i]) {
                ' ', '\t', '\n', '\r' -> i++
                '{', '}', '[', ']', ',', ':' -> { tokens.add(json[i].toString()); i++ }
                '"' -> {
                    val sb = StringBuilder()
                    sb.append('"')
                    i++
                    while (i < json.length && json[i] != '"') {
                        if (json[i] == '\\') {
                            sb.append(json[i])
                            i++
                            if (i < json.length) { sb.append(json[i]); i++ }
                        } else {
                            sb.append(json[i])
                            i++
                        }
                    }
                    if (i < json.length) { sb.append('"'); i++ }
                    tokens.add(sb.toString())
                }
                else -> {
                    val sb = StringBuilder()
                    while (i < json.length && json[i] !in " ,:{}[]\"\t\n\r") {
                        sb.append(json[i]); i++
                    }
                    tokens.add(sb.toString())
                }
            }
        }
        return tokens
    }
}
