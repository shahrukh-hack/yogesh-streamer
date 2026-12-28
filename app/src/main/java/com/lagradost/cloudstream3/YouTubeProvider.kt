package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.YoutubeExtractor
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLEncoder

class YouTubeProvider : MainAPI() {
    companion object {
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        /**
         * Fetches live YouTube search autocomplete suggestions from Google's official suggest endpoint.
         */
        suspend fun fetchSuggestions(query: String, limit: Int = 6): List<String> {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return emptyList()
            return try {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val url = "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=$encoded"
                val text = app.get(
                    url,
                    headers = mapOf(
                        "User-Agent" to DESKTOP_USER_AGENT,
                        "Accept-Language" to "en-US,en;q=0.9"
                    ),
                    timeout = 4
                ).text
                val root = JSONArray(text)
                val suggestions = root.optJSONArray(1) ?: return emptyList()
                val result = ArrayList<String>(minOf(limit, suggestions.length()))
                for (i in 0 until suggestions.length()) {
                    val item = suggestions.optString(i).trim()
                    if (item.isNotEmpty() && !result.contains(item)) {
                        result.add(item)
                        if (result.size >= limit) break
                    }
                }
                result
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    override var name = "YouTube"
    override var mainUrl = "https://www.youtube.com"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    override val mainPage = mainPageOf(
        "UCq-Fj5jknLsUf-MWSy4_brA" to "Trending Bollywood & Music (T-Series)",
        "UCFFbwnve3yF62-tVXkTyHqg" to "Hit Songs & Soundtracks (Zee Music)",
        "UC3gNmTGu-TTbFPpfSs5kNkg" to "Blockbuster Cinema Trailers",
        "UCAuUUnT6oDeKwE6v1NGQxug" to "Cricket Highlights & Moments (ICC)",
        "UCt4t-jeY85JegMlZ-E5UWtA" to "24/7 Live News & Headlines (Aaj Tak)",
        "UCaayLD9i5x4MmIoVZxXSv_g" to "Devotional Bhakti Sagar (T-Series)",
        "UCw7rn4n2i_QYvIuHek_N0_A" to "Standup Comedy & Specials",
        "UCX6OQ3DkcsbYNE6H8uQQuVA" to "Global Trending Entertainment",
        "UCbTLwN10NoCU4WDzLf1JMOA" to "YRF Bollywood Specials"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val channelId = request.data
        val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId"
        return try {
            val response = app.get(feedUrl, timeout = 15).text
            val doc = Jsoup.parse(response, "", Parser.xmlParser())
            val entries = doc.select("entry")
            val searchResults = entries.mapNotNull { entry ->
                val videoId = entry.selectFirst("yt|videoId")?.text()
                    ?: entry.selectFirst("videoId")?.text()
                    ?: entry.selectFirst("id")?.text()?.substringAfter("yt:video:")
                val title = entry.selectFirst("title")?.text()
                if (!videoId.isNullOrBlank() && !title.isNullOrBlank()) {
                    newMovieSearchResponse(
                        name = title,
                        url = "https://www.youtube.com/watch?v=$videoId",
                        type = TvType.Movie
                    ) {
                        this.posterUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                    }
                } else null
            }
            if (searchResults.isNotEmpty()) {
                newHomePageResponse(request.name, searchResults, true)
            } else null
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val encodedQuery = URLEncoder.encode(trimmed, "UTF-8")
        val searchUrl = "https://www.youtube.com/results?search_query=$encodedQuery"
        return try {
            val response = app.get(
                searchUrl,
                headers = mapOf(
                    "User-Agent" to DESKTOP_USER_AGENT,
                    "Accept-Language" to "en-US,en;q=0.9",
                    "Cookie" to "CONSENT=YES+cb"
                ),
                timeout = 15
            ).text

            val results = mutableListOf<SearchResponse>()
            val seenIds = mutableSetOf<String>()

            // Parse YouTube's structured ytInitialData JSON so every videoId matches its exact title & thumbnail
            val initialDataJson = extractYtInitialData(response)
            if (initialDataJson != null) {
                try {
                    val root = JSONObject(initialDataJson)
                    collectVideoRenderers(root, results, seenIds, maxResults = 30)
                } catch (e: Exception) {
                    logError(e)
                }
            }

            results
        } catch (e: Exception) {
            logError(e)
            emptyList()
        }
    }

    private fun extractYtInitialData(html: String): String? {
        val markers = listOf(
            "var ytInitialData = ",
            "window[\"ytInitialData\"] = ",
            "ytInitialData = "
        )
        for (marker in markers) {
            val startIdx = html.indexOf(marker)
            if (startIdx == -1) continue
            val objStart = html.indexOf('{', startIdx + marker.length)
            if (objStart == -1) continue

            // Balanced JSON brace scanner handles extra JS statements in the same <script> tag
            var depth = 0
            var inString = false
            var escaped = false
            for (i in objStart until html.length) {
                val ch = html[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                return html.substring(objStart, i + 1)
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun extractVideoId(url: String): String {
        val regex = Regex(
            "(?:youtu\\.be/|youtube(?:-nocookie)?\\.com/(?:.*v=|v/|u/\\w/|embed/|shorts/|live/))([\\w-]{11})"
        )
        return regex.find(url)?.groupValues?.get(1)
            ?: url.substringAfter("watch?v=").substringBefore("&").substringAfter("youtu.be/").substringBefore("?")
    }

    private fun collectVideoRenderers(
        node: Any?,
        results: MutableList<SearchResponse>,
        seenIds: MutableSet<String>,
        maxResults: Int
    ) {
        if (results.size >= maxResults || node == null) return
        when (node) {
            is JSONObject -> {
                val vr = node.optJSONObject("videoRenderer")
                if (vr != null) {
                    val videoId = vr.optString("videoId").trim()
                    val title = extractRunsText(vr.optJSONObject("title"))
                    if (videoId.length == 11 && title.isNotEmpty() && seenIds.add(videoId)) {
                        results.add(
                            newMovieSearchResponse(
                                name = title,
                                url = "https://www.youtube.com/watch?v=$videoId",
                                type = TvType.Movie
                            ) {
                                this.posterUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                            }
                        )
                    }
                    return
                }
                val keys = node.keys()
                while (keys.hasNext() && results.size < maxResults) {
                    val key = keys.next()
                    // Skip ad/promo/sidebar sections so only real search results are returned
                    if (key == "adSlotRenderer" || key == "promotedSparklesWebRenderer" || key == "secondaryContents") {
                        continue
                    }
                    collectVideoRenderers(node.opt(key), results, seenIds, maxResults)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    if (results.size >= maxResults) break
                    collectVideoRenderers(node.opt(i), results, seenIds, maxResults)
                }
            }
        }
    }

    private fun extractRunsText(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText").trim()
        if (simple.isNotEmpty()) return simple
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            val text = runs.optJSONObject(i)?.optString("text") ?: continue
            sb.append(text)
        }
        return sb.toString().trim()
    }

    override suspend fun load(url: String): LoadResponse {
        val videoId = extractVideoId(url)
        var videoTitle = "YouTube Video"
        var authorName: String? = null
        var thumbUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

        try {
            val oembedUrl = "https://www.youtube.com/oembed?url=https://www.youtube.com/watch?v=$videoId&format=json"
            val oembedText = app.get(oembedUrl, timeout = 6).text
            val oembedJson = parseJson<Map<String, Any?>>(oembedText)
            videoTitle = oembedJson["title"]?.toString() ?: videoTitle
            authorName = oembedJson["author_name"]?.toString()
            thumbUrl = oembedJson["thumbnail_url"]?.toString() ?: thumbUrl
        } catch (_: Exception) {
        }

        return newMovieLoadResponse(
            name = videoTitle,
            url = url,
            type = TvType.Movie,
            dataUrl = url
        ) {
            this.posterUrl = thumbUrl
            this.plot = authorName?.let { "Channel: $it" }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val extractor = YoutubeExtractor()
        extractor.getUrl(data, null, subtitleCallback, callback)
        return true
    }
}

