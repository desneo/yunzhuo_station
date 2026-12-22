package com.yunzhuo.station.protocol

/**
 * 轻量级标准 INI 文本解析器与序列化辅助工具（支持 # 与 ; 注释）。
 */
object IniCodec {

    fun parse(content: String): Map<String, Map<String, String>> {
        val result = linkedMapOf<String, MutableMap<String, String>>()
        var section = ""
        content.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) return@forEach
            if (line.startsWith("[") && line.endsWith("]") && line.length >= 2) {
                section = line.substring(1, line.length - 1).trim()
                result.putIfAbsent(section, linkedMapOf())
            } else {
                val eq = line.indexOf('=')
                if (eq > 0) {
                    val key = line.substring(0, eq).trim()
                    val value = line.substring(eq + 1).trim()
                    if (key.isNotEmpty()) {
                        result.getOrPut(section) { linkedMapOf() }[key] = value
                    }
                }
            }
        }
        return result
    }

    fun formatLens(lens: AishengProtocol.LensMode): String =
        if (lens == AishengProtocol.LensMode.TELE) "tele" else "wide"

    fun parseLens(raw: String?): AishengProtocol.LensMode =
        if (raw.equals("tele", ignoreCase = true)) {
            AishengProtocol.LensMode.TELE
        } else {
            AishengProtocol.LensMode.WIDE
        }
}
