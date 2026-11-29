package io.github.jqssun.airplay.artwork

import io.github.jqssun.airplay.lyrics.AppleMusicLyricsClient
import java.text.Normalizer
import java.util.Locale
import org.json.JSONObject

/** One song row from Apple Music's catalogue search, reduced to what covers need. */
internal data class CatalogSong(
    val name: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val artworkTemplate: String,
    val width: Int,
    val albumId: Long = 0L,
)

/** Picks the catalogue sleeve that belongs to the exact edition being played. */
internal object CatalogArtworkMatcher {
    private val editionWords = Regex(
        "deluxe|expanded|edition|version|remaster|anniversary|bonus|special|collector|explicit|clean|" +
            "complete|extended|platinum|super",
    )
    private val bracketed = Regex("[(\\[][^)\\]]*[)\\]]")
    private val featMarker = Regex("\\b(?:feat\\.?|ft\\.?|featuring|with)\\b", RegexOption.IGNORE_CASE)
    private val creditSplit = Regex("\\s*(?:,|&|\\band\\b|\\bx\\b|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b|/)\\s*", RegexOption.IGNORE_CASE)

    fun parse(body: String): List<CatalogSong> = runCatching {
        val data = JSONObject(body).optJSONObject("results")?.optJSONObject("songs")?.optJSONArray("data")
            ?: return emptyList()
        buildList {
            for (i in 0 until data.length()) {
                val attributes = data.optJSONObject(i)?.optJSONObject("attributes") ?: continue
                val artwork = attributes.optJSONObject("artwork") ?: continue
                val url = artwork.optString("url")
                if (url.isBlank()) continue
                add(
                    CatalogSong(
                        name = attributes.optString("name"),
                        artist = attributes.optString("artistName"),
                        album = attributes.optString("albumName"),
                        durationMs = attributes.optLong("durationInMillis", 0L),
                        artworkTemplate = url,
                        width = artwork.optInt("width", 0),
                        albumId = Regex("/album/[^/?]+/(\\d+)")
                            .find(attributes.optString("url"))?.groupValues?.get(1)?.toLongOrNull() ?: 0L,
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun fold(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKD)
        .lowercase(Locale.ROOT)
        .replace(Regex("\\p{M}+"), "")

    private fun alnum(value: String) = fold(value).replace(Regex("[^\\p{L}\\p{N}]+"), "")

    /** Song title without "(feat. X)" credits (versions like "(Live)" stay). */
    private fun baseTitle(value: String): String = alnum(
        value.replace(Regex("[(\\[]\\s*(?:feat\\.?|ft\\.?|featuring|with)\\b[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE), ""),
    )

    /** "Thank You, Happy Birthday (Deluxe)" and "... (Expanded Edition)" -> same key. */
    internal fun albumKey(value: String): String {
        val stripped = bracketed.replace(fold(value)) { match ->
            if (editionWords.containsMatchIn(match.value)) "" else match.value
        }
        return alnum(stripped.replace(Regex("-\\s*(single|ep)\\s*$"), ""))
    }

    internal fun isSingle(value: String) =
        Regex("-\\s*(single|ep)\\s*$").containsMatchIn(fold(value).trim())

    /** Every credited artist: the artist field plus "(feat. ...)" inside the title. */
    private fun credits(artist: String, title: String): Set<String> {
        val featured = Regex("[(\\[]\\s*(?:feat\\.?|ft\\.?|featuring|with)\\s+([^)\\]]*)[)\\]]", RegexOption.IGNORE_CASE)
            .findAll(title).joinToString(",") { it.groupValues[1] }
        return (artist + "," + featured).split(creditSplit)
            .map(::alnum).filter { it.isNotEmpty() }.toSet()
    }

    fun score(
        song: CatalogSong,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): Int {
        val wantedTitle = baseTitle(title)
        val candidateTitle = baseTitle(song.name)
        var score = when {
            wantedTitle.isEmpty() || candidateTitle.isEmpty() -> return Int.MIN_VALUE
            candidateTitle == wantedTitle -> 100
            candidateTitle.contains(wantedTitle) || wantedTitle.contains(candidateTitle) -> 40
            else -> return Int.MIN_VALUE
        }
        val wantedTag = AppleMusicLyricsClient.versionTag(title)
        val candidateTag = AppleMusicLyricsClient.versionTag(song.name)
        score += when {
            wantedTag == candidateTag -> if (wantedTag.isNotEmpty()) 60 else 0
            wantedTag.isNotEmpty() && candidateTag.isNotEmpty() -> 0
            wantedTag.isNotEmpty() -> -60
            else -> -40
        }

        val wantedCredits = credits(artist, title)
        val candidateCredits = credits(song.artist, song.name)
        if (wantedCredits.isEmpty() || wantedCredits.intersect(candidateCredits).isEmpty()) {
            return Int.MIN_VALUE
        }
        score += when {
            wantedCredits == candidateCredits -> 70
            candidateCredits.containsAll(wantedCredits) || wantedCredits.containsAll(candidateCredits) -> 25
            else -> 5
        }

        if (durationMs > 0L && song.durationMs > 0L) {
            val difference = kotlin.math.abs(durationMs - song.durationMs)
            score += when {
                difference <= 1_000L -> 90
                difference <= 2_500L -> 55
                difference <= 6_000L -> 15
                difference > 15_000L -> -60
                else -> 0
            }
        }

        if (album.isNotBlank()) {
            val wantedKey = albumKey(album)
            val candidateKey = albumKey(song.album)
            score += when {
                alnum(song.album) == alnum(album) -> 170
                candidateKey == wantedKey && wantedKey.isNotEmpty() -> 140
                wantedKey.isNotEmpty() && (candidateKey.contains(wantedKey) || wantedKey.contains(candidateKey)) -> 40
                else -> -25
            }
            // A single and its album cut share a title; the sleeve must follow
            // the edition the player reports.
            if (isSingle(album) != isSingle(song.album)) score -= 30
        }
        return score
    }

    /**
     * Best-scoring song; across storefronts the same edition scores alike, so
     * the largest master artwork breaks the tie.
     */
    fun best(
        songs: List<CatalogSong>,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): CatalogSong? {
        val scored = songs.map { it to score(it, title, artist, album, durationMs) }
            .filter { it.second != Int.MIN_VALUE && it.second >= MIN_SCORE }
        val top = scored.maxOfOrNull { it.second } ?: return null
        return scored.filter { it.second >= top - 5 }.maxByOrNull { it.first.width }?.first
    }

    /**
     * Album ids of the exact edition being played: the best match's album plus
     * its clean/explicit twins (same name and kind). Never another album that
     * merely contains a song with the same title.
     */
    fun albumIds(
        songs: List<CatalogSong>,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): List<Long> {
        val best = best(songs, title, artist, album, durationMs) ?: return emptyList()
        val key = albumKey(best.album)
        val single = isSingle(best.album)
        val bestScore = score(best, title, artist, album, durationMs)
        return songs
            .filter {
                it.albumId > 0L && albumKey(it.album) == key && isSingle(it.album) == single &&
                    score(it, title, artist, album, durationMs) >= bestScore - 70
            }
            .sortedByDescending { score(it, title, artist, album, durationMs) }
            .map { it.albumId }
            .distinct()
    }

    /** Largest first: the real master size, then common sizes as fallbacks. */
    fun urlsFor(song: CatalogSong): List<String> {
        val sizes = buildList {
            if (song.width in 200..6000) add(song.width)
            addAll(listOf(3000, 2400, 1800, 1400, 1200))
        }.distinct().filter { song.width <= 0 || it <= song.width.coerceAtLeast(1200) }
        return sizes.map {
            song.artworkTemplate
                .replace("{w}", it.toString())
                .replace("{h}", it.toString())
                .replace("{f}", "jpg")
        }
    }

    private const val MIN_SCORE = 200
}
