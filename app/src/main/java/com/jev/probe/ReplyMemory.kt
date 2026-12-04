package com.jev.probe

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.UUID

internal data class MemoryEntry(val id: String, val label: String, val note: String)

internal object ReplyMemory {
    const val NAME_LIMIT = 40
    const val NOTE_LIMIT = 120_000

    private val searchWords = Regex("[a-z0-9]{2,}|\\p{IsHan}+")
    private val referenceToPast = Regex("上次|之前|上回|照旧|老地方|老样子|往常|记得.*吗|来着")
    private val concreteDetail = Regex("[周星期礼拜][一二三四五六日天]|[年月日点号]|南门|北门|见面|地址|约在|老地方")

    private fun availableFor(app: String, binding: ChatBinding?): Boolean =
        binding == null || binding.app == app

    fun matchName(
        title: String,
        app: String,
        entries: Map<String, MemoryEntry>,
        bindings: Map<String, ChatBinding>,
        chosen: String? = null,
        enabled: (String) -> Boolean = { bindings[it]?.automatic != false },
    ): String? {
        if (chosen != null && chosen in entries) return chosen.takeIf(enabled)
        if (title.isBlank()) return null
        val localMatches = entries.values.filter { entry ->
            val binding = bindings[entry.id]
            availableFor(app, binding) && (binding?.title ?: ChatFrame.header(entry.label)) == title
        }
        val matched = if (localMatches.isNotEmpty()) localMatches.singleOrNull() else entries.values.singleOrNull { entry ->
            ChatFrame.header(entry.label) == title
        }
        return matched?.id?.takeIf(enabled)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("reply_memory", Context.MODE_PRIVATE)
    private fun options(context: Context) = context.getSharedPreferences("reply_memory_options", Context.MODE_PRIVATE)

    fun autoMatchEnabled(context: Context, id: String, binding: ChatBinding?): Boolean =
        options(context).getBoolean(id, binding?.automatic ?: true)

    fun setAutoMatchEnabled(context: Context, id: String, enabled: Boolean) {
        options(context).edit().putBoolean(id, enabled).apply()
    }

    fun entries(context: Context): Map<String, MemoryEntry> = prefs(context).all.mapNotNull { (id, value) ->
        when (value) {
            is String -> MemoryEntry(id, id, value)
            is Set<*> -> {
                val fields = value.filterIsInstance<String>()
                val label = fields.firstOrNull { it.startsWith("name:") }?.removePrefix("name:") ?: return@mapNotNull null
                val text = fields.firstOrNull { it.startsWith("text:") }?.removePrefix("text:") ?: return@mapNotNull null
                MemoryEntry(id, label, text)
            }
            else -> null
        }
    }.sortedBy(MemoryEntry::label).associateBy(MemoryEntry::id)

    fun save(context: Context, existingId: String?, label: String, note: String): String {
        val id = existingId ?: UUID.randomUUID().toString()
        prefs(context).edit().putStringSet(id, setOf("name:$label", "text:$note")).apply()
        return id
    }

    fun readText(input: InputStream): String {
        val buffer = ByteArray(8192)
        val output = ByteArrayOutputStream()
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            require(output.size() + size <= NOTE_LIMIT * 4 + 4) { "TXT 文件太大，请分批导入。" }
            output.write(buffer, 0, size)
        }
        val bytes = output.toByteArray()
        fun decode(charset: Charset) = charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        val utf16 = bytes.size >= 2 &&
            (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ||
                bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
        val text = try {
            if (utf16) decode(Charsets.UTF_16) else try {
                decode(Charsets.UTF_8)
            } catch (_: CharacterCodingException) {
                decode(Charset.forName("GB18030"))
            }
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("无法识别 TXT 编码，请另存为 UTF-8 后再试。")
        }.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        require(text.isNotEmpty()) { "TXT 没有可导入的文字。" }
        require('\u0000' !in text) { "无法读取为纯文本，请选择 TXT 文件。" }
        require(text.length <= NOTE_LIMIT) { "TXT 超过 ${NOTE_LIMIT} 字，请分批导入。" }
        return text
    }

    fun delete(context: Context, name: String) {
        ChatHistory.open(context).delete(name)
        prefs(context).edit().remove(name).apply()
        options(context).edit().remove(name).apply()
    }

    fun excerpt(history: String, screen: String): String {
        val lines = history.lineSequence().map { line ->
            val text = line.trim().take(600)
            if (text.startsWith("我：") || text.startsWith("我:")) "我方：" + text.drop(2).trimStart() else text
        }.filter { it.isNotEmpty() }.toList()
        val queryTerms = terms(screen.takeLast(1600))
        val visible = screen.lines().map { ChatHistory.normal(it.removePrefix("我方：")) }.toSet()
        val matching = lines.indices.filter { ChatHistory.normal(lines[it].removePrefix("我方：")) !in visible }
            .map { index -> index to terms(lines[index]).count { it in queryTerms } }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Int, Int>> { it.second }.thenByDescending { it.first })
            .take(3)
        val selected = if (matching.isEmpty() && referenceToPast.containsMatchIn(screen)) {
            lines.indices.filter { concreteDetail.containsMatchIn(lines[it]) }.takeLast(6)
        } else if (matching.isEmpty()) emptyList()
        else matching.flatMap { (index, _) -> listOf(index - 1, index, index + 1) }
            .filter { it in lines.indices }.distinct().sorted()
        return selected.map { lines[it] }.filter { ChatHistory.normal(it.removePrefix("我方：")) !in visible }
            .distinct().joinToString("\n")
    }

    private fun terms(text: String): Set<String> = searchWords.findAll(text.lowercase()).flatMap { match ->
        val word = match.value
        if (word.first().isLetter() && word.first() !in 'a'..'z') word.windowed(2).asSequence()
        else sequenceOf(word)
    }.toSet()
}
