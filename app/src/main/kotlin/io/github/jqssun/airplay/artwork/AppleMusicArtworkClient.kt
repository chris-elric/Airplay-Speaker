package io.github.jqssun.airplay.artwork

import io.github.jqssun.airplay.BuildConfig
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class AnimatedArtworkRequest(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
)

data class AnimatedArtworkResult(
    val motionUrl: String,
    val fullScreenMotionUrl: String,
    val staticArtworkUrl: String?,
    val motionPreviewUrl: String?,
)

/**
 * Resolves Apple Music's public motion artwork for the current album.
 * The video remains hosted by Apple and is streamed by Media3; it is never
 * copied into the APK or persisted by Airplay Speaker.
 */
class AppleMusicArtworkClient {

    private val catalog = io.github.jqssun.airplay.lyrics.AppleMusicDirectClient(
        io.github.jqssun.airplay.lyrics.LyricsHttp({ }, USER_AGENT),
        { },
    )

    /** Resolves a normal sleeve without fetching or parsing the album page. */
    suspend fun findStaticArtwork(request: AnimatedArtworkRequest): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                findCollections(request).firstOrNull()?.artworkUrl?.let(::highResolutionArtworkUrl)
            }.getOrNull()
        }

    /**
     * Apple's CDN serves any square size up to the master (often 3000 px or
     * more). Returns candidate URLs from largest to smallest so the caller
     * keeps the first one that exists.
     */
    suspend fun findHighResolutionArtworkUrls(request: AnimatedArtworkRequest): List<String> =
        withContext(Dispatchers.IO) {
            // Catalogue first: it knows the exact edition (single vs album,
            // Deluxe vs Expanded) and the real master size of its sleeve.
            val fromCatalog = runCatching {
                val songs = catalog.searchCatalogIn(
                    "${request.artist} ${request.title}".trim(),
                    CATALOG_STOREFRONTS,
                ).flatMap(CatalogArtworkMatcher::parse)
                CatalogArtworkMatcher.best(
                    songs, request.title, request.artist, request.album, request.durationMs,
                )?.let(CatalogArtworkMatcher::urlsFor)
            }.getOrNull()
            if (!fromCatalog.isNullOrEmpty()) return@withContext fromCatalog
            runCatching {
                val base = findCollections(request).firstOrNull()?.artworkUrl.orEmpty()
                artworkSizeCandidates(base)
            }.getOrDefault(emptyList())
        }

    suspend fun findSquareMotionArtwork(request: AnimatedArtworkRequest): AnimatedArtworkResult? =
        withContext(Dispatchers.IO) {
            runCatching {
                // Only the exact edition being played may supply motion: a
                // single and its album share song titles but not sleeves.
                // Clean and explicit twins of that edition are tried in turn.
                for (collection in motionCandidates(request).take(MAX_ALBUM_PAGES)) {
                    val albumPage = requestText("$APPLE_MUSIC_ALBUM_URL/${collection.id}") ?: continue
                    val motion = parseMotionArtwork(albumPage) ?: continue
                    return@withContext AnimatedArtworkResult(
                        motionUrl = motion.squareUrl ?: motion.fullScreenUrl,
                        fullScreenMotionUrl = motion.fullScreenUrl,
                        staticArtworkUrl = highResolutionArtworkUrl(collection.artworkUrl),
                        motionPreviewUrl = motion.previewFrameUrl,
                    )
                }
                null
            }.getOrNull()
        }

    private fun motionCandidates(request: AnimatedArtworkRequest): List<CollectionMatch> {
        val catalogIds = runCatching {
            val bodies = catalog.searchCatalogIn(
                "${request.artist} ${request.title}".trim(),
                CATALOG_STOREFRONTS,
            )
            if (bodies.isEmpty()) {
                null
            } else {
                CatalogArtworkMatcher.albumIds(
                    bodies.flatMap(CatalogArtworkMatcher::parse),
                    request.title, request.artist, request.album, request.durationMs,
                )
            }
        }.getOrNull()
        if (catalogIds != null) return catalogIds.map { CollectionMatch(it, "") }

        // Catalogue unreachable: fall back to iTunes, still restricted to the
        // album that was asked for.
        val found = findCollections(request)
        if (request.album.isBlank()) return found.take(1)
        val wantedKey = CatalogArtworkMatcher.albumKey(request.album)
        val wantedSingle = request.album.contains(Regex("-\\s*(single|ep)\\s*$", RegexOption.IGNORE_CASE))
        return found.filter {
            CatalogArtworkMatcher.albumKey(it.albumName) == wantedKey &&
                it.albumName.contains(Regex("-\\s*(single|ep)\\s*$", RegexOption.IGNORE_CASE)) == wantedSingle
        }
    }

    private data class CollectionMatch(
        val id: Long,
        val artworkUrl: String,
        val score: Int = 0,
        val albumName: String = "",
    )

    /** Albums that might hold the cover, best first; explicit editions rank above clean ones. */
    private fun findCollections(request: AnimatedArtworkRequest): List<CollectionMatch> {
        // An edition name Apple does not use ("Deluxe" vs "Expanded") can make the
        // search return unrelated songs, so retry without the album text.
        val songs = findCollection(request, allMatches = true)
            .ifEmpty { findCollection(request.copy(album = ""), allMatches = true) }
        val albums = findAlbumCollections(request)
        return (songs + albums)
            .groupBy { it.id }
            .map { (_, group) -> group.maxByOrNull { it.score }!! }
            .sortedByDescending { it.score }
    }

    private fun findAlbumCollections(request: AnimatedArtworkRequest): List<CollectionMatch> {
        if (request.album.isBlank() || request.artist.isBlank()) return emptyList()
        val wantedAlbum = CatalogArtworkMatcher.albumKey(request.album)
        val wantedArtist = normalize(request.artist)
        val out = ArrayList<CollectionMatch>()
        for (country in listOf("TH", "US")) {
            val response = runCatching {
                requestText(
                    "$ITUNES_SEARCH_URL?term=${encode(request.artist + " " + request.album)}" +
                        "&entity=album&country=$country&limit=15",
                )
            }.getOrNull() ?: continue
            val results = runCatching { JSONObject(response).optJSONArray("results") }.getOrNull()
                ?: continue
            for (index in 0 until results.length()) {
                val item = results.optJSONObject(index) ?: continue
                val id = item.optLong("collectionId", -1L).takeIf { it > 0L } ?: continue
                if (!closeMatch(normalize(item.optString("artistName")), wantedArtist)) continue
                val album = CatalogArtworkMatcher.albumKey(item.optString("collectionName"))
                if (!closeMatch(album, wantedAlbum)) continue
                var score = if (album == wantedAlbum) 300 else 120
                if (item.optString("collectionExplicitness") == "explicit") score += 30
                out += CollectionMatch(id, item.optString("artworkUrl100"), score, item.optString("collectionName"))
            }
        }
        return out
    }

    private fun findCollection(request: AnimatedArtworkRequest, allMatches: Boolean): List<CollectionMatch> {
        val queryText = listOf(request.title, request.artist, request.album)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (queryText.isBlank()) return emptyList()

        val response = requestText(
            buildString {
                append(ITUNES_SEARCH_URL)
                append("?term=")
                append(encode(queryText))
                append("&entity=song&country=TH&limit=25")
            }
        ) ?: return emptyList()
        val results = runCatching { JSONObject(response).optJSONArray("results") }.getOrNull()
            ?: return emptyList()

        val wantedTitle = normalize(request.title)
        val wantedArtist = normalize(request.artist)
        val wantedAlbum = CatalogArtworkMatcher.albumKey(request.album)
        val wantedDuration = request.durationMs.takeIf { it > 0L }
        val matches = ArrayList<CollectionMatch>()

        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val id = item.optLong("collectionId", -1L).takeIf { it > 0L } ?: continue
            val title = normalize(item.optString("trackName"))
            val artist = normalize(item.optString("artistName"))
            val album = CatalogArtworkMatcher.albumKey(item.optString("collectionName"))
            val titleMatches = closeMatch(title, wantedTitle)
            val artistMatches = closeMatch(artist, wantedArtist)
            val albumMatches = wantedAlbum.isNotEmpty() && closeMatch(album, wantedAlbum)
            // We only need the collection id for artwork. A different track
            // from the exact album is a better match than a same-name single
            // whose sleeve has no motion artwork.
            if (!artistMatches || (!titleMatches && !albumMatches)) continue

            var score = if (titleMatches) 100 else 60
            if (title == wantedTitle) score += 100
            if (artist == wantedArtist) score += 70
            if (wantedAlbum.isNotEmpty()) {
                score += when {
                    album == wantedAlbum -> 220
                    albumMatches -> 80
                    else -> -35
                }
            }
            val candidateDuration = item.optLong("trackTimeMillis", -1L)
            if (titleMatches && wantedDuration != null && candidateDuration > 0L) {
                val difference = kotlin.math.abs(candidateDuration - wantedDuration)
                score += when {
                    difference <= 1_000L -> 90
                    difference <= 2_500L -> 50
                    difference <= 6_000L -> 20
                    difference > 15_000L -> -50
                    else -> 0
                }
            }
            if (item.optString("collectionExplicitness") == "explicit") score += 30
            matches += CollectionMatch(
                id = id,
                artworkUrl = item.optString("artworkUrl100"),
                score = score,
                albumName = item.optString("collectionName"),
            )
        }
        return matches
    }

    private fun requestText(url: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
            setRequestProperty("Accept-Language", "th-TH,th;q=0.9,en;q=0.8")
            setRequestProperty("User-Agent", USER_AGENT)
        }
        return try {
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun closeMatch(candidate: String, wanted: String): Boolean =
        candidate == wanted || (
            candidate.isNotEmpty() && wanted.isNotEmpty() &&
                (candidate.contains(wanted) || wanted.contains(candidate))
            )

    private fun normalize(value: String): String = value
        .lowercase(Locale.ROOT)
        .replace(Regex("\\([^)]*(?:feat|ft\\.|remaster)[^)]*\\)"), "")
        .replace(Regex("[^\\p{L}\\p{N}]+"), "")

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        private const val MAX_ALBUM_PAGES = 4
        private val CATALOG_STOREFRONTS = listOf("us", "mx", "gb", "jp")
        private const val ITUNES_SEARCH_URL = "https://itunes.apple.com/search"
        private const val APPLE_MUSIC_ALBUM_URL = "https://music.apple.com/th/album"
        private val USER_AGENT =
            "AirplaySpeaker/${BuildConfig.VERSION_NAME} " +
                "(https://github.com/l3kza08/Airplay-Speaker)"

        private val ambientVideoPattern = Regex(
            """data-testid=\"video-artwork\".{0,3000}?<amp-ambient-video[^>]+src=\"([^\"]+?\.m3u8[^\"]*)\"""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )

        internal data class MotionArtworkUrls(
            val squareUrl: String?,
            val fullScreenUrl: String,
            val previewFrameUrl: String?,
        )

        private val squareFlavors = listOf(
            "motionDetailSquare",
            "motionSquareVideo1x1",
            "backgroundMotion1x1",
        )
        private val tvFlavors = listOf(
            "motionWideVideo21x9",
            "motionMediumVideo16x9",
            "motionArtistWide16x9",
            "motionArtistSingular16x9",
            "motionDetailSquare",
            "motionSquareVideo1x1",
            "backgroundMotion1x1",
            "motionDetailTall",
            "motionTallVideo3x4",
        )

        internal fun parseMotionArtwork(html: String): MotionArtworkUrls? {
            val squareFlavor = squareFlavors.firstNotNullOfOrNull { flavor ->
                findFlavorVideoUrl(html, flavor)?.let { flavor to it }
            }
            val fullScreenFlavor = tvFlavors.firstNotNullOfOrNull { flavor ->
                findFlavorVideoUrl(html, flavor)?.let { flavor to it }
            }
            val ambient = ambientVideoPattern.find(html)?.groupValues?.getOrNull(1)
                ?.let(::trustedMotionUrl)
            val fullScreenUrl = fullScreenFlavor?.second ?: squareFlavor?.second ?: ambient
                ?: return null
            val squareUrl = squareFlavor?.second ?: ambient
            // Airplay Speaker presents motion artwork in a near-square pane,
            // matching the square stream before falling back to a wide asset.
            val previewFlavor = squareFlavor?.first ?: fullScreenFlavor?.first
            return MotionArtworkUrls(
                squareUrl = squareUrl,
                fullScreenUrl = fullScreenUrl,
                previewFrameUrl = previewFlavor
                    ?.let { findFlavorPreviewUrl(html, it) }
                    ?.let(::highResolutionPreviewUrl),
            )
        }

        internal fun parseSquareMotionUrl(html: String): String? {
            val motion = parseMotionArtwork(html) ?: return null
            return motion.squareUrl ?: motion.fullScreenUrl
        }

        private fun findFlavorVideoUrl(html: String, flavor: String): String? {
            val pattern = Regex(
                """"video"\s*:\s*(?:"([^\"]+?\.m3u8[^\"]*)"|\{.{0,5000}?"url"\s*:\s*"([^\"]+?\.m3u8[^\"]*)")|"assetUrl"\s*:\s*"([^\"]+?\.m3u8[^\"]*)"""",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
            )
            return flavorObjects(html, flavor).firstNotNullOfOrNull { flavorObject ->
                val match = pattern.find(flavorObject) ?: return@firstNotNullOfOrNull null
                match.groupValues
                    .drop(1)
                    .firstOrNull { it.isNotBlank() }
                    ?.let(::trustedMotionUrl)
            }
        }

        private fun findFlavorPreviewUrl(html: String, flavor: String): String? {
            val pattern = Regex(
                """"previewFrame"\s*:\s*\{.{0,4000}?"url"\s*:\s*"([^\"]+)"""",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
            )
            return flavorObjects(html, flavor).firstNotNullOfOrNull { flavorObject ->
                pattern.find(flavorObject)?.groupValues?.getOrNull(1)
            }
        }

        /**
         * Apple can repeat a flavor name in several dictionaries. Keeping the
         * scan inside each balanced object prevents a missing flavor from
         * accidentally borrowing another flavor's video URL later in the page.
         */
        private fun flavorObjects(html: String, flavor: String): List<String> {
            val needle = "\"$flavor\""
            val objects = mutableListOf<String>()
            var cursor = 0
            while (cursor < html.length) {
                val flavorIndex = html.indexOf(needle, cursor)
                if (flavorIndex < 0) break
                cursor = flavorIndex + needle.length
                val colon = html.indexOf(':', cursor)
                    .takeIf { it in cursor..(cursor + 96).coerceAtMost(html.lastIndex) }
                    ?: continue
                var objectStart = colon + 1
                while (objectStart < html.length && html[objectStart].isWhitespace()) {
                    objectStart++
                }
                if (objectStart >= html.length || html[objectStart] != '{') continue
                val objectEnd = balancedObjectEnd(html, objectStart) ?: continue
                objects += html.substring(objectStart, objectEnd + 1)
            }
            return objects
        }

        private fun balancedObjectEnd(value: String, start: Int): Int? {
            var depth = 0
            var inString = false
            var escaped = false
            for (index in start until value.length) {
                val char = value[index]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        char == '\\' -> escaped = true
                        char == '"' -> inString = false
                    }
                    continue
                }
                when (char) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return index
                    }
                }
            }
            return null
        }

        private fun trustedMotionUrl(raw: String): String? {
            val decoded = raw
                .replace("\\u0026", "&")
                .replace("\\/", "/")
                .replace("&amp;", "&")
            val uri = runCatching { URI(decoded) }.getOrNull() ?: return null
            val trustedHost = uri.host?.lowercase(Locale.ROOT)?.let {
                it == "itunes.apple.com" ||
                    it.endsWith(".itunes.apple.com") ||
                    it == "mzstatic.com" ||
                    it.endsWith(".mzstatic.com")
            } == true
            return decoded.takeIf { uri.scheme == "https" && trustedHost }
        }

        internal fun highResolutionPreviewUrl(value: String): String? {
            if (value.isBlank()) return null
            val decoded = value
                .replace("\\u0026", "&")
                .replace("\\/", "/")
                .replace("&amp;", "&")
                .replace("{w}", "1280")
                .replace("{h}", "1280")
                .replace("{c}", "bb")
                .replace("{f}", "jpg")
            val uri = runCatching { URI(decoded) }.getOrNull() ?: return null
            val trustedHost = uri.host?.lowercase(Locale.ROOT)?.let {
                it == "mzstatic.com" || it.endsWith(".mzstatic.com")
            } == true
            if (uri.scheme != "https" || !trustedHost) return null
            return decoded
        }

        private val ARTWORK_SIZES = listOf(3000, 2400, 1800, 1400, 1200)

        internal fun artworkSizeCandidates(value: String): List<String> {
            if (highResolutionArtworkUrl(value) == null) return emptyList()
            return ARTWORK_SIZES.map { size ->
                value.replace(
                    Regex("/\\d+x\\d+bb(?=\\.)", RegexOption.IGNORE_CASE),
                    "/${size}x${size}bb",
                )
            }.distinct()
        }

        internal fun highResolutionArtworkUrl(value: String): String? {
            if (value.isBlank()) return null
            val uri = runCatching { URI(value) }.getOrNull() ?: return null
            val trustedHost = uri.host?.lowercase(Locale.ROOT)?.let {
                it == "mzstatic.com" || it.endsWith(".mzstatic.com")
            } == true
            if (uri.scheme != "https" || !trustedHost) return null
            return value.replace(
                Regex("/\\d+x\\d+bb(?=\\.)", RegexOption.IGNORE_CASE),
                "/1200x1200bb",
            )
        }
    }
}
