package com.jev.probe

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

internal object StarterNews {
    data class Article(val title: String, val url: String)

    fun find(memory: String): List<Article> {
        val topic = listOf("电影", "游戏", "音乐", "篮球", "足球", "动漫").firstOrNull { it in memory }
        val channel = when (topic) {
            "篮球", "足球" -> "sports"
            null -> if (memory.isBlank()) "culture" else return emptyList()
            else -> "culture"
        }
        return runCatching {
            val connection = URL("https://www.chinanews.com.cn/rss/$channel.xml").openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 3500
                connection.readTimeout = 3500
                connection.instanceFollowRedirects = false
                check(connection.responseCode == 200)
                connection.inputStream.use { stream ->
                    val parser = Xml.newPullParser()
                    parser.setInput(stream, null)
                    val recentSince = Instant.now().minus(7, ChronoUnit.DAYS)
                    buildList {
                        while (size < 5 && parser.next() != XmlPullParser.END_DOCUMENT) {
                            if (parser.eventType != XmlPullParser.START_TAG || parser.name != "item") continue
                            val itemDepth = parser.depth
                            var title = ""
                            var url = ""
                            var date = ""
                            do {
                                val event = parser.next()
                                if (event == XmlPullParser.END_DOCUMENT) break
                                if (event != XmlPullParser.START_TAG || parser.depth != itemDepth + 1) continue
                                when (parser.name) {
                                    "title" -> title = parser.nextText().trim().take(220)
                                    "link" -> url = parser.nextText().trim()
                                    "pubDate" -> date = parser.nextText().trim()
                                }
                            } while (parser.eventType != XmlPullParser.END_TAG || parser.depth != itemDepth)
                            val link = runCatching { URI(url) }.getOrNull()
                            val published = runCatching {
                                ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                            }.getOrNull()
                            if (title.isNotBlank() && (topic == null || topic in title) &&
                                link?.scheme == "https" && link.host == "www.chinanews.com.cn" &&
                                published != null && published >= recentSince && published <= Instant.now()
                            ) add(Article(title, url))
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(emptyList())
    }
}
