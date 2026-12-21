import java.io.File

plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
    id("org.jetbrains.kotlin.jvm") version "1.9.24" apply false
}

// 解析根目录 config.ini（支持 # 与 ; 注释），供 :app 注入 BuildConfig 默认值
fun parseIniConfig(file: File): Map<String, Map<String, String>> {
    val result = linkedMapOf<String, MutableMap<String, String>>()
    if (!file.exists()) return result
    var section = ""
    file.readLines(Charsets.UTF_8).forEach { rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) return@forEach
        if (line.startsWith("[") && line.endsWith("]")) {
            section = line.substring(1, line.length - 1).trim()
            result.putIfAbsent(section, linkedMapOf())
        } else {
            val idx = line.indexOf('=')
            if (idx > 0) {
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                result.getOrPut(section) { linkedMapOf() }[key] = value
            }
        }
    }
    return result
}

extra["stationIni"] = parseIniConfig(file("config.ini"))
