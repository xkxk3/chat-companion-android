package com.jev.probe

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognizer
import java.security.MessageDigest
import kotlin.math.abs

internal data class ChatFrame(val title: String, val lines: List<ChatLine>, val group: Boolean = false, val titleKey: String? = null) {
    val latest: ChatLine? get() = lines.lastOrNull()
    val screen: String get() = lines.joinToString("\n") { it.rendered }.takeLast(5200)

    fun sharesRecentMessage(other: ChatFrame): Boolean {
        val recent = lines.takeLast(8).map { ChatHistory.normal(it.text) }.filter { it.length >= 6 }.toSet()
        val shared = other.lines.takeLast(12).map { ChatHistory.normal(it.text) }.filter { it in recent }.toSet()
        return shared.size >= 2 || shared.any { it.length >= 12 && it.toSet().size >= 7 }
    }

    fun confirmsSameChat(other: ChatFrame): Boolean {
        if (group != other.group || !sharesRecentMessage(other)) return false
        if (titleKey != null && other.titleKey != null) return titleKey == other.titleKey
        return title.isNotBlank() && title == other.title
    }

    companion object {
        fun fromPastedText(text: String): ChatFrame = ChatFrame(
            title = "",
            lines = text.lineSequence().map(String::trim).filter(String::isNotBlank)
                .map { ChatLine("", it) }.toList(),
        )

        private val clock = Regex("(?:(?:\\d{1,2}月\\d{1,2}日|昨天|星期[一二三四五六日]|周[一二三四五六日])\\s*)?(?:上午|下午|晚上)?\\s*\\d{1,2}[:：]\\d{2}")
        private val memberCount = Regex("[（(]\\s*\\d+\\+?\\s*[）)]$|(?:^|[（(· ])\\d+\\+?\\s*(?:人|位成员|名成员)[）)]?$")
        private val unclearAsciiTitle = Regex("[a-zA-Z0-9]{1,2}|[lIi1|ı丨\\s]+(?:\\d+['’′])?")
        private val groupControls = setOf("群聊天信息", "群聊信息", "群聊资料", "群资料", "群聊设置", "群设置", "群成员", "查看群成员", "查看群资料")
        private val nonChatTitles = setOf("聊天", "聊天信息")
        private data class VisibleLine(val bounds: Rect, val text: String, val block: Int, val confidence: Float = 0f)
        private data class TitleImage(val key: String, val hasRepeatedStrokes: Boolean)

        fun isGroupHeader(value: String): Boolean = value in groupControls || memberCount.containsMatchIn(value)

        fun resolveTitle(accessible: String, recognized: String): String {
            if (accessible.isNotBlank()) return accessible
            // Extremely short Latin titles are easy to confuse in a screenshot (ll, h, II).
            return recognized.takeUnless(unclearAsciiTitle::matches).orEmpty()
        }

        fun isTitleCandidate(text: String, bounds: Rect, width: Int, density: Float): Boolean {
            return text.isNotBlank() && text.length <= 40 && !clock.matches(text) &&
                !text.all { it.isDigit() || it in ".%…" } &&
                bounds.centerY() in (23 * density).toInt()..(91 * density).toInt() &&
                bounds.centerX() in (width * 0.23).toInt()..(width * 0.77).toInt()
        }

        fun header(text: String): String = text.trim().replace(Regex("\\s+"), " ")

        fun visualTitleKey(bitmap: Bitmap, bounds: Rect): String? = readTitleImage(bitmap, bounds)?.key

        private fun readTitleImage(bitmap: Bitmap, bounds: Rect, requireCentered: Boolean = false): TitleImage? {
            if (bounds.width() < 8 || bounds.height() < 8 || bounds.left < 0 || bounds.top < 0 ||
                bounds.right > bitmap.width || bounds.bottom > bitmap.height) return null
            val width = bounds.width()
            val height = bounds.height()
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, bounds.left, bounds.top, width, height)
            val background = Color.green(pixels.first())
            val foreground = BooleanArray(pixels.size) { abs(Color.green(pixels[it]) - background) >= 70 }
            val ink = Rect(width, height, 0, 0)
            for (i in foreground.indices) if (foreground[i]) {
                val x = i % width
                val y = i / width
                ink.set(minOf(ink.left, x), minOf(ink.top, y), maxOf(ink.right, x + 1), maxOf(ink.bottom, y + 1))
            }
            if (ink.width() < 8 || ink.height() < 8) return null
            if (requireCentered && (abs(ink.centerX() - width / 2) > width * 0.12 ||
                abs(ink.centerY() - height / 2) > height * 0.26 || ink.top == 0 || ink.bottom == height)) return null
            val mask = ByteArray(128 * 24) { i ->
                val x = ink.left + ((2 * (i % 128) + 1) * ink.width()) / 256
                val y = ink.top + ((2 * (i / 128) + 1) * ink.height()) / 48
                if (foreground[y * width + x]) 1 else 0
            }
            val key = "screen-title-v1:" + MessageDigest.getInstance("SHA-256").digest(mask).joinToString("") { "%02x".format(it) }
            if (!requireCentered) return TitleImage(key, false)

            // Some nicknames are drawn from near-identical vertical bars that OCR turns into letters.
            var narrowStrokes = 0
            var strokeWidth = 0
            val gapLimit = (ink.height() / 2).coerceAtLeast(1)
            var gap = 0
            for (x in ink.left..ink.right) {
                val tall = x < ink.right && (ink.top until ink.bottom).count { y -> foreground[y * width + x] } >= ink.height() * 0.56
                if (tall) {
                    gap = 0
                    strokeWidth++
                } else if (strokeWidth > 0) {
                    if (strokeWidth > ink.height() * 0.27) break
                    narrowStrokes++
                    strokeWidth = 0
                } else if (++gap > gapLimit) break
            }
            return TitleImage(key, narrowStrokes >= 5)
        }

        fun recognize(
            recognizer: TextRecognizer, bitmap: Bitmap, density: Float, inputTop: Int?,
            media: List<Rect> = emptyList(), headerBottom: Int? = null, statusBottom: Int = 0, bottomInset: Int = 0,
        ): Task<ChatFrame> {
            val top = (headerBottom ?: (90 * density).toInt()).coerceIn(1, bitmap.height - 2)
            val visibleBottom = (bitmap.height - bottomInset).coerceIn(top + 1, bitmap.height)
            val detectedComposer = if (inputTop == null) composerTopFor(bitmap, top, visibleBottom, density) else null
            val bottom = (inputTop ?: detectedComposer ?: (visibleBottom * 0.83).toInt()).coerceIn(top + 1, visibleBottom)
            val dark = listOf(1, 2, 3).count { part ->
                Color.green(bitmap.getPixel(1, top + (bottom - top - 1) * part / 4)) < 96
            } >= 2
            fun section(y: Int, height: Int, contrast: Boolean = false): Task<Text> {
                val crop = if (!contrast) Bitmap.createBitmap(bitmap, 0, y, bitmap.width, height) else {
                    val width = bitmap.width
                    val pixels = IntArray(width * height)
                    bitmap.getPixels(pixels, 0, width, 0, y, width, height)
                    for (i in pixels.indices) pixels[i] = if (Color.green(pixels[i]) > 155) Color.BLACK else Color.WHITE
                    Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
                }
                val task = recognizer.process(InputImage.fromBitmap(crop, 0))
                task.addOnCompleteListener { crop.recycle() }
                return task
            }
            val titleTop = statusBottom.coerceIn(0, top - 1)
            val titleBottom = if (titleTop == 0) top else minOf(top, titleTop + (44 * density).toInt())
            val heading = section(titleTop, titleBottom - titleTop)
            val sharpHeading = if (titleTop > 0 && dark) {
                section(titleTop, titleBottom - titleTop, contrast = true)
            } else null
            val messages = section(top, bottom - top)
            val alternate = if (dark) section(top, bottom - top, contrast = true) else null
            return Tasks.whenAllComplete(listOfNotNull(heading, sharpHeading, messages, alternate)).continueWith {
                read(bitmap, heading.result, sharpHeading?.takeIf { it.isSuccessful }?.result,
                    messages.result, alternate?.takeIf { it.isSuccessful }?.result,
                    top, density, inputTop ?: detectedComposer, media, titleTop, titleBottom)
            }
        }

        private fun composerTopFor(bitmap: Bitmap, top: Int, bottom: Int, density: Float): Int? {
            // The composer usually spans the window and has a different background from the chat.
            // Sample both outer edges, away from message bubbles, icons, and text.
            val band = (5 * density).toInt().coerceAtLeast(2)
            val seam = kotlin.math.ceil(density * .75).toInt().coerceAtLeast(1)
            val left = (2 * density).toInt().coerceIn(0, bitmap.width / 4)
            val right = bitmap.width - 1 - left
            val last = bottom - (35 * density).toInt() - band - seam
            val first = maxOf(top + band + seam, bottom - (108 * density).toInt())
            fun color(x: Int, y: Int) = Color.green(bitmap.getPixel(x, y))
            fun edge(x: Int, y: Int): Int {
                val above = y - seam
                val below = y + seam
                val before = color(x, above)
                val after = color(x, below)
                return if (abs(before - color(x, above - band)) <= 3 &&
                    abs(after - color(x, below + band)) <= 3) after - before else 0
            }
            for (y in last downTo first) {
                val change = edge(left, y)
                if (abs(change) >= 4 && abs(change - edge(right, y)) <= 2) return y - seam + 1
            }
            return null
        }

        private fun read(
            bitmap: Bitmap, heading: Text, sharpHeading: Text?, messages: Text, alternate: Text?, top: Int, density: Float,
            inputTop: Int?, media: List<Rect>, titleTop: Int, titleBottom: Int,
        ): ChatFrame {
            val width = bitmap.width
            fun headingLines(text: Text) = text.textBlocks.flatMap { it.lines }.mapNotNull { line ->
                line.boundingBox?.let { VisibleLine(Rect(it).apply { offset(0, titleTop) }, header(line.text), 0, line.confidence) }
            }.filter { it.bounds.centerY() in (23 * density).toInt()..(91 * density).toInt() }
            fun titleLine(lines: List<VisibleLine>) = lines
                .filter { isTitleCandidate(it.text, it.bounds, width, density) && it.text !in groupControls }
                .minByOrNull { abs(it.bounds.centerX() - width / 2) }
            val headerLines = headingLines(heading)
            val enhancedLines = sharpHeading?.let(::headingLines).orEmpty()
            val group = (headerLines + enhancedLines).any { isGroupHeader(it.text) }
            val normalTitle = titleLine(headerLines)
            val enhancedTitle = titleLine(enhancedLines)
            val titleImage = if (!group && titleTop > 0 &&
                normalTitle?.text !in nonChatTitles && enhancedTitle?.text !in nonChatTitles) {
                readTitleImage(bitmap, Rect((width * .16).toInt(), titleTop, (width * .84).toInt(), titleBottom), requireCentered = true)
            } else null
            val title = when {
                titleImage?.hasRepeatedStrokes == true -> ""
                sharpHeading == null -> normalTitle?.text.orEmpty()
                enhancedTitle?.text == normalTitle?.text -> normalTitle?.text.orEmpty()
                enhancedTitle == null -> normalTitle?.takeIf { it.confidence >= 0.90f }?.text.orEmpty()
                normalTitle == null -> enhancedTitle.takeIf { it.confidence >= 0.90f }?.text.orEmpty()
                else -> ""
            }
            fun lines(recognized: Text) = recognized.textBlocks.flatMapIndexed { index, block ->
                block.lines.mapNotNull { line ->
                    val bounds = line.boundingBox?.let { Rect(it).apply { offset(0, top) } } ?: return@mapNotNull null
                    if (!bounds.intersect(0, top, width, bitmap.height)) return@mapNotNull null
                    val value = line.text.trim()
                    val centeredClock = abs(bounds.centerX() - width / 2) <= 24 * density &&
                        clock.matches(value.replace(" ", ""))
                    if (value.isBlank() || centeredClock || media.any { Rect.intersects(it, bounds) }) null
                    else VisibleLine(bounds, value, index, line.confidence)
                }
            }
            val sharpened = alternate?.let(::lines).orEmpty()
            val body = lines(messages).map { line ->
                val replacement = sharpened.singleOrNull { candidate ->
                    val a = line.bounds
                    val b = candidate.bounds
                    abs(a.left - b.left) <= 6 * density && abs(a.right - b.right) <= 8 * density &&
                        abs(a.centerY() - b.centerY()) <= 4 * density && abs(candidate.text.length - line.text.length) <= 1
                }
                if (replacement != null && replacement.confidence > line.confidence) line.copy(text = replacement.text)
                else line
            }.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
            val bubbles = mutableListOf<VisibleLine>()
            for (line in body) {
                val previous = bubbles.lastOrNull()
                if (previous != null && continuesBubble(bitmap, previous, line, density)) {
                    val bounds = Rect(previous.bounds).apply { union(line.bounds) }
                    val separator = if (previous.text.last().code < 128 && line.text.first().code < 128) " " else ""
                    bubbles[bubbles.lastIndex] = VisibleLine(bounds, previous.text + separator + line.text, line.block)
                } else bubbles.add(line)
            }
            val chatLines = bubbles.map { (bounds, value) ->
                // 通用判断：右侧气泡视为我方；不依赖某个应用的品牌色。
                val mine = inputTop != null && bounds.right >= width * 0.62 && bounds.left >= width * 0.45
                ChatLine(if (mine) "我方" else "", value.take(600))
            }
            return ChatFrame(title, chatLines, group, titleImage?.key)
        }

        private fun continuesBubble(bitmap: Bitmap, previous: VisibleLine, next: VisibleLine, density: Float): Boolean {
            val a = previous.bounds
            val b = next.bounds
            if (b.top < a.bottom - 3 * density || b.top - a.bottom > 10 * density ||
                abs(a.left - b.left) > 10 * density) return false
            val x = (minOf(a.left, b.left) - 3 * density).toInt().coerceAtLeast(0)
            val middle = (a.bottom + b.top) / 2
            val first = bitmap.getPixel(x, a.centerY())
            val second = bitmap.getPixel(x, b.centerY())
            val gutter = bitmap.getPixel(0, middle)
            return if (first != gutter && first == second) first == bitmap.getPixel(x, middle)
            else previous.block == next.block
        }
    }
}
