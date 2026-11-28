package io.github.jqssun.airplay.lyrics

import org.json.JSONArray
import org.json.JSONObject

/**
 * Apple's public iTunes Search only lists the "clean" edit of many explicit
 * songs (and sometimes omits songs with very short titles such as "N/A").
 * The Apple Music catalogue search returns every edit with its content
 * rating and audio traits, so its rows are normalised into the iTunes shape
 * the ranking code already understands.
 */
internal object AppleCatalog {
    /** `results.songs.data` -> `{"results":[{trackId,trackName,...,trackExplicitness,audioTraits}]}`. */
    fun toItunesJson(body: String): String? = runCatching {
        val data = JSONObject(body).optJSONObject("results")?.optJSONObject("songs")?.optJSONArray("data")
            ?: return null
        val out = JSONArray()
        for (i in 0 until data.length()) {
            val song = data.optJSONObject(i) ?: continue
            val attributes = song.optJSONObject("attributes") ?: continue
            val id = song.optString("id").toLongOrNull() ?: continue
            out.put(
                JSONObject()
                    .put("trackId", id)
                    .put("trackName", attributes.optString("name"))
                    .put("artistName", attributes.optString("artistName"))
                    .put("collectionName", attributes.optString("albumName"))
                    .put("trackTimeMillis", attributes.optLong("durationInMillis", 0L))
                    .put(
                        "trackExplicitness",
                        when (attributes.optString("contentRating")) {
                            "explicit" -> "explicit"
                            "clean" -> "cleaned"
                            else -> "notExplicit"
                        },
                    )
                    .put("audioTraits", attributes.optJSONArray("audioTraits") ?: JSONArray()),
            )
        }
        JSONObject().put("results", out).toString()
    }.getOrNull()
}

/** One ranked Apple catalogue entry for the song being played. */
internal data class AppleCandidate(
    val id: Long,
    val score: Int,
    val explicit: Boolean,
    val dolbyAtmos: Boolean,
)
