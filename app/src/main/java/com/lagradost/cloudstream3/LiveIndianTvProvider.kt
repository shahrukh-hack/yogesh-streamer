package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Built-in global Free-to-Air Indian Live TV provider (Zero Geo-Block).
 * Combines verified 24/7 CloudFront/Akamai HLS feeds with the open iptv-org India playlist
 * so both Indian and overseas (Australia/US/UK/Canada) viewers get reliable Live TV without VPN.
 */
class LiveIndianTvProvider : MainAPI() {

    data class LiveChannelEntry(
        val id: String,
        val name: String,
        val category: String,
        val streamUrl: String,
        val logoUrl: String,
        val referer: String = "",
        val userAgent: String = "",
        val geoBlocked: Boolean = false
    )

    companion object {
        private const val IPTV_INDIA_M3U_URL = "https://iptv-org.github.io/iptv/countries/in.m3u"
        private const val CACHE_TTL_MS = 30 * 60 * 1000L // 30 minutes
        private const val FALLBACK_LOGO =
            "https://raw.githubusercontent.com/shahrukh-hack/yogesh-streamer-plugins/builds/logo.jpg"

        private val CATEGORY_ORDER = listOf(
            "Gujarati Live Channels",
            "24/7 News HD",
            "Live Sports (Global FTA)",
            "Entertainment & National",
            "Movies & Cinema",
            "Music & Bollywood Hits",
            "Kids & Cartoons",
            "Devotional & Bhakti"
        )

        private val VERIFIED_CHANNELS = listOf(
            // Gujarati Live Channels (Verified Global CDN HLS)
            LiveChannelEntry(
                id = "fta:abp_asmita",
                name = "ABP Asmita HD (Gujarati)",
                category = "Gujarati Live Channels",
                streamUrl = "https://d2l4ar6y3mrs4k.cloudfront.net/live-streaming/asmita-livetv/master.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/ABP_Asmita.png"
            ),
            LiveChannelEntry(
                id = "fta:tv9_gujarati",
                name = "TV9 Gujarati HD",
                category = "Gujarati Live Channels",
                streamUrl = "https://dyjmyiv3bp2ez.cloudfront.net/pub-iotv9guj3ki8lu/liveabr/playlist.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/Tv_9_Gujarat.png"
            ),
            LiveChannelEntry(
                id = "fta:news18_gujarati",
                name = "News18 Gujarati HD",
                category = "Gujarati Live Channels",
                streamUrl = "https://n18syndication.akamaized.net/bpk-tv/News18_Gujarati_NW18_MOB/output01/master.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/News18Gujarati.png"
            ),
            LiveChannelEntry(
                id = "fta:vtv_gujarati",
                name = "VTV News Gujarati",
                category = "Gujarati Live Channels",
                streamUrl = "https://d1msejlow1t3l4.cloudfront.net/fta/vtvgujarati/playlist.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/VTV_Gujarati.png"
            ),
            LiveChannelEntry(
                id = "fta:zee24_kalak",
                name = "Zee 24 Kalak (Gujarati)",
                category = "Gujarati Live Channels",
                streamUrl = "https://vg-zeefta.akamaized.net/ptnr-yupptv/title-zee24kalak/v1/manifest/611d79b11b77e2f571934fd80ca1413453772ac7/497f7199-758d-495d-9d2f-a5489231c428/14b7c8ec-16da-47f2-8d7e-5bbaec67b3e2/3.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/Zee_24_Kalak.png"
            ),
            LiveChannelEntry(
                id = "fta:dd_girnar",
                name = "DD Girnar HD (Gujarati)",
                category = "Gujarati Live Channels",
                streamUrl = "https://d2lk5u59tns74c.cloudfront.net/out/v1/558fdb9aebb54bb5bbbf0ced03686148/index.m3u8",
                logoUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/c/cd/Doordarshan_Logo.svg/512px-Doordarshan_Logo.svg.png"
            ),
            LiveChannelEntry(
                id = "fta:gs_tv",
                name = "GS TV (Gujarat)",
                category = "Gujarati Live Channels",
                streamUrl = "https://cdnplay.peanutsquare.com/560828843292539228453915.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/GS_TV.png"
            ),
            LiveChannelEntry(
                id = "fta:aastha_gujarati",
                name = "Aastha Gujarati",
                category = "Gujarati Live Channels",
                streamUrl = "https://aasthaott.akamaized.net/110923/smil:aasthagujrati.smil/playlist.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/Aastha.png"
            ),

            // 24/7 News HD
            LiveChannelEntry(
                id = "fta:aaj_tak",
                name = "Aaj Tak HD",
                category = "24/7 News HD",
                streamUrl = "https://feeds.intoday.in/aajtak/api/aajtakhd/master.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/Aaj_Tak.png"
            ),
            LiveChannelEntry(
                id = "fta:news18_india",
                name = "News18 India HD",
                category = "24/7 News HD",
                streamUrl = "https://n18syndication.akamaized.net/bpk-tv/News18_India_NW18_MOB/output01/master.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/News18_India_NW18.png"
            ),
            LiveChannelEntry(
                id = "fta:zee_news",
                name = "Zee News HD",
                category = "24/7 News HD",
                streamUrl = "https://dknttpxmr0dwf.cloudfront.net/index_57.m3u8",
                logoUrl = "https://dtil.tmsimg.com/assets/GNLZZGG0023VWYC.png?lock=720x540"
            ),
            LiveChannelEntry(
                id = "fta:zee_24_taas",
                name = "Zee 24 Taas News",
                category = "24/7 News HD",
                streamUrl = "https://dgrvlduwztkd4.cloudfront.net/index_5.m3u8",
                logoUrl = "https://dtil.tmsimg.com/assets/GNLZZGG00230LKE.png?lock=720x540"
            ),
            LiveChannelEntry(
                id = "fta:dd_india",
                name = "DD India Global HD",
                category = "24/7 News HD",
                streamUrl = "https://d3qs3d2rkhfqrt.cloudfront.net/out/v1/ceda14583477426aa162a65392d8ea07/index.m3u8",
                logoUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/c/cd/Doordarshan_Logo.svg/512px-Doordarshan_Logo.svg.png"
            ),

            // Live Sports (Global FTA)
            LiveChannelEntry(
                id = "fta:dd_sports_cf",
                name = "DD Sports HD",
                category = "Live Sports (Global FTA)",
                streamUrl = "https://d2lk5u59tns74c.cloudfront.net/out/v1/380b0765f87741a4812bc952ec6fbf21/index.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/DD_Sports.png"
            ),

            // Entertainment & National
            LiveChannelEntry(
                id = "fta:dd_national",
                name = "DD National HD",
                category = "Entertainment & National",
                streamUrl = "https://d3qs3d2rkhfqrt.cloudfront.net/out/v1/7ff57cc9046b4c188b51a0d506f36e7f/index.m3u8",
                logoUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/c/cd/Doordarshan_Logo.svg/512px-Doordarshan_Logo.svg.png"
            ),
            LiveChannelEntry(
                id = "fta:dd_bharati",
                name = "DD Bharati",
                category = "Entertainment & National",
                streamUrl = "https://d2lk5u59tns74c.cloudfront.net/out/v1/67cec794d8b14f9ba21f73924ac65797/index.m3u8",
                logoUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/c/cd/Doordarshan_Logo.svg/512px-Doordarshan_Logo.svg.png"
            ),

            // Music & Bollywood Hits
            LiveChannelEntry(
                id = "fta:9x_jalwa",
                name = "9X Jalwa HD (Bollywood Hits)",
                category = "Music & Bollywood Hits",
                streamUrl = "https://wiselp.wiseplayout.com/9X_Jalwa/master.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/9XJalwa.png"
            ),
            LiveChannelEntry(
                id = "fta:9x_jhakaas",
                name = "9X Jhakaas HD",
                category = "Music & Bollywood Hits",
                streamUrl = "https://wiselp.wiseplayout.com/9X_Jhakaas/master.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/9X_Jhakaas.png"
            ),
            LiveChannelEntry(
                id = "fta:yrf_music",
                name = "YRF Music HD (Yash Raj Films)",
                category = "Music & Bollywood Hits",
                streamUrl = "https://cdn-uw2-prod.tsv2.amagi.tv/linear/amg01412-xiaomiasia-yrfmusic-xiaomi/playlist.m3u8",
                logoUrl = "https://jiotvimages.cdn.jio.com/dare_images/images/YRF_Music.png"
            ),

            // Devotional & Bhakti
            LiveChannelEntry(
                id = "fta:aastha_hd",
                name = "Aastha TV HD (Bhakti & Satsang)",
                category = "Devotional & Bhakti",
                streamUrl = "https://mumbai-edge.smartplaytv.in/Aastha/index.m3u8",
                logoUrl = "https://jiotv.catchup.cdn.jio.com/dare_images/images/Aastha.png"
            )
        )

        @Volatile
        private var cachedChannels: List<LiveChannelEntry> = VERIFIED_CHANNELS

        @Volatile
        private var lastFetchMs: Long = 0L

        private val channelLookup = ConcurrentHashMap<String, LiveChannelEntry>().apply {
            VERIFIED_CHANNELS.forEach { put(it.id, it) }
        }

        fun isIndianUser(): Boolean {
            val tz = TimeZone.getDefault().id
            if (tz.equals("Asia/Kolkata", ignoreCase = true) ||
                tz.equals("Asia/Calcutta", ignoreCase = true)
            ) return true
            return Locale.getDefault().country.equals("IN", ignoreCase = true)
        }

        private val GUJARATI_REGEX = Regex(
            "gujarat|asmita|sandesh|vtv|gstv|gs tv|girnar|tv9 guj|news18 guj|colors guj|zee 24 kalak|mantavya|abp asmita",
            RegexOption.IGNORE_CASE
        )
        private val SPORTS_REGEX = Regex(
            "sport|cricket|football|soccer|ten |star sports|sony ten|espn|ptv sports|willow|fancode|dd sports",
            RegexOption.IGNORE_CASE
        )
        private val NEWS_REGEX = Regex(
            "news|aaj tak|abp|ndtv|india tv|republic|zee news|cnn|bbc|wion|dd news|cnbc|times now|mirror now|india today|samachar",
            RegexOption.IGNORE_CASE
        )
        private val MOVIES_REGEX = Regex(
            "movie|cinema|gold|pix|max|pictures|b4u|filmy|action|bollywood|cineplex",
            RegexOption.IGNORE_CASE
        )
        private val MUSIC_REGEX = Regex(
            "music|mtv|9xm|9x |zing|b4u music|mastiii|mh1|yrf|sangeet|gaana",
            RegexOption.IGNORE_CASE
        )
        private val KIDS_REGEX = Regex(
            "kids|cartoon|pogo|nick|disney|hungama|sonic|chutti|chintu|kochutv|gubbare",
            RegexOption.IGNORE_CASE
        )
        private val DEVOTIONAL_REGEX = Regex(
            "aastha|sanskar|bhakti|satsang|spiritual|devotional|peace|vaidik|shraddha|god|shirdi|iskcon|hare krishna|swaminarayan",
            RegexOption.IGNORE_CASE
        )

        private fun classifyCategory(name: String, group: String): String {
            val combined = "$name $group"
            return when {
                GUJARATI_REGEX.containsMatchIn(combined) -> "Gujarati Live Channels"
                SPORTS_REGEX.containsMatchIn(combined) -> "Live Sports (Global FTA)"
                DEVOTIONAL_REGEX.containsMatchIn(combined) -> "Devotional & Bhakti"
                NEWS_REGEX.containsMatchIn(combined) -> "24/7 News HD"
                MOVIES_REGEX.containsMatchIn(combined) -> "Movies & Cinema"
                MUSIC_REGEX.containsMatchIn(combined) -> "Music & Bollywood Hits"
                KIDS_REGEX.containsMatchIn(combined) -> "Kids & Cartoons"
                else -> "Entertainment & National"
            }
        }

        private val LOGO_REGEX = Regex("""tvg-logo="([^"]*)"""", RegexOption.IGNORE_CASE)
        private val GROUP_REGEX = Regex("""group-title="([^"]*)"""", RegexOption.IGNORE_CASE)
        private val CLEAN_TAG_REGEX = Regex("""\s*(?:\(\d+p\)|\[(?:Geo-blocked|Not 24/7)\])\s*""", RegexOption.IGNORE_CASE)

        private fun parseM3u(m3uText: String): List<LiveChannelEntry> {
            val result = mutableListOf<LiveChannelEntry>()
            val lines = m3uText.lineSequence()
            var pendingName: String? = null
            var pendingLogo = ""
            var pendingGroup = ""
            var pendingReferer = ""
            var pendingUa = ""
            var pendingGeoBlocked = false

            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                when {
                    line.startsWith("#EXTINF:") -> {
                        pendingLogo = LOGO_REGEX.find(line)?.groupValues?.getOrNull(1).orEmpty()
                        pendingGroup = GROUP_REGEX.find(line)?.groupValues?.getOrNull(1).orEmpty()
                        val rawName = line.substringAfterLast(',', "").trim()
                        pendingGeoBlocked = rawName.contains("Geo-blocked", ignoreCase = true)
                        pendingName = CLEAN_TAG_REGEX.replace(rawName, " ").trim().ifBlank { rawName }
                        pendingReferer = ""
                        pendingUa = ""
                    }
                    line.startsWith("#EXTVLCOPT:") && pendingName != null -> {
                        if (line.contains("http-referrer=", ignoreCase = true)) {
                            pendingReferer = line.substringAfter("http-referrer=", "").trim()
                        } else if (line.contains("http-user-agent=", ignoreCase = true)) {
                            pendingUa = line.substringAfter("http-user-agent=", "").trim()
                        }
                    }
                    line.startsWith("https://") || line.startsWith("http://") -> {
                        val chName = pendingName
                        if (!chName.isNullOrBlank()) {
                            val id = "iptv:${line.hashCode().toUInt().toString(16)}"
                            result.add(
                                LiveChannelEntry(
                                    id = id,
                                    name = chName,
                                    category = classifyCategory(chName, pendingGroup),
                                    streamUrl = line,
                                    logoUrl = pendingLogo.ifBlank { FALLBACK_LOGO },
                                    referer = pendingReferer,
                                    userAgent = pendingUa,
                                    geoBlocked = pendingGeoBlocked
                                )
                            )
                        }
                        pendingName = null
                    }
                }
            }
            return result
        }

        fun ensureRegistered(): LiveIndianTvProvider {
            return (APIHolder.allProviders.firstOrNull { it is LiveIndianTvProvider } as? LiveIndianTvProvider)
                ?: LiveIndianTvProvider().also {
                    APIHolder.allProviders.add(it)
                    APIHolder.addPluginMapping(it)
                }
        }
    }

    override var name = "Indian Live TV"
    override var mainUrl = "https://iptv-org.github.io"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Live)

    override val mainPage = mainPageOf(
        "all" to "Indian Live TV (Global)"
    )

    private suspend fun getAllChannels(forceRefresh: Boolean = false): List<LiveChannelEntry> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedChannels.size > VERIFIED_CHANNELS.size && (now - lastFetchMs) < CACHE_TTL_MS) {
            return cachedChannels
        }
        val merged = mutableListOf<LiveChannelEntry>()
        val seenUrls = HashSet<String>()
        val seenNames = HashSet<String>()

        VERIFIED_CHANNELS.forEach { ch ->
            merged.add(ch)
            seenUrls.add(ch.streamUrl)
            seenNames.add(ch.name.lowercase())
            channelLookup[ch.id] = ch
        }

        try {
            val m3u = app.get(IPTV_INDIA_M3U_URL, timeout = 8).text
            val inIndia = isIndianUser()
            val parsed = parseM3u(m3u)
            for (ch in parsed) {
                // Skip explicitly geo-blocked streams for overseas users so every card plays reliably
                if (!inIndia && ch.geoBlocked) continue
                if (!seenUrls.add(ch.streamUrl)) continue
                val normName = ch.name.lowercase()
                if (!seenNames.add(normName)) continue
                merged.add(ch)
                channelLookup[ch.id] = ch
            }
            if (merged.size > VERIFIED_CHANNELS.size) {
                cachedChannels = merged
                lastFetchMs = now
            }
        } catch (e: Exception) {
            logError(e)
        }
        return cachedChannels
    }

    private fun LiveChannelEntry.toSearchResponse(): LiveSearchResponse {
        return newLiveSearchResponse(
            name = name,
            url = id,
            type = TvType.Live,
            fix = false
        ) {
            this.posterUrl = logoUrl.ifBlank { FALLBACK_LOGO }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
        val channels = getAllChannels()
        val grouped = channels.groupBy { it.category }

        val rows = CATEGORY_ORDER.mapNotNull { cat ->
            val items = grouped[cat]?.take(60)?.map { it.toSearchResponse() }
            if (items.isNullOrEmpty()) null else HomePageList(cat, items, isHorizontalImages = true)
        }
        return newHomePageResponse(rows, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return getAllChannels()
            .filter { it.name.lowercase().contains(q) || it.category.lowercase().contains(q) }
            .take(50)
            .map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val key = url.removePrefix("$mainUrl/")
        val entry = channelLookup[key]
            ?: getAllChannels().firstOrNull { it.id == key || it.streamUrl == url }
            ?: LiveChannelEntry(
                id = key,
                name = "Live TV Channel",
                category = "Indian Live TV",
                streamUrl = if (url.startsWith("http")) url else "",
                logoUrl = FALLBACK_LOGO
            )
        return newLiveStreamLoadResponse(
            name = entry.name,
            url = entry.id,
            dataUrl = entry.id
        ) {
            this.posterUrl = entry.logoUrl.ifBlank { FALLBACK_LOGO }
            this.plot = "${entry.category} • Global Free-to-Air Live HLS Stream"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val key = data.removePrefix("$mainUrl/")
        val entry = channelLookup[key]
            ?: getAllChannels().firstOrNull { it.id == key || it.streamUrl == data }
            ?: return false

        if (entry.streamUrl.isBlank()) return false

        val linkType = when {
            entry.streamUrl.contains(".mpd", ignoreCase = true) -> ExtractorLinkType.DASH
            entry.streamUrl.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.M3U8
        }

        val customHeaders = mutableMapOf<String, String>()
        if (entry.userAgent.isNotBlank()) {
            customHeaders["User-Agent"] = entry.userAgent
        }

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "${entry.name} (Global HD)",
                url = entry.streamUrl,
                type = linkType
            ) {
                this.referer = entry.referer
                this.quality = Qualities.P1080.value
                if (customHeaders.isNotEmpty()) {
                    this.headers = customHeaders
                }
            }
        )
        return true
    }
}
