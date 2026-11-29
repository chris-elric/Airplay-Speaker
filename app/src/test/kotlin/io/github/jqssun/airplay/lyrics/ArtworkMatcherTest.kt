package io.github.jqssun.airplay.lyrics

import io.github.jqssun.airplay.artwork.CatalogArtworkMatcher
import io.github.jqssun.airplay.artwork.CatalogSong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ArtworkMatcherTest {
    private fun song(name: String, artist: String, album: String, ms: Long, width: Int) =
        CatalogSong(name, artist, album, ms, "https://is1-ssl.mzstatic.com/x/{w}x{h}bb.{f}", width)

    @Test
    fun deluxeMatchesExpandedEdition() {
        val songs = listOf(
            song("Aberdeen", "Cage the Elephant", "Thank You Happy Birthday", 192920, 1500),
            song("Aberdeen", "Cage the Elephant", "Aberdeen - Single", 192920, 1500),
            song("Aberdeen", "Cage the Elephant", "Thank You Happy Birthday (Expanded Edition)", 192808, 1650),
            song("Aberdeen", "Cage the Elephant", "Thank You Happy Birthday (Expanded Edition)", 192808, 3000),
        )
        val best = CatalogArtworkMatcher.best(
            songs, "Aberdeen", "Cage The Elephant", "Thank You, Happy Birthday (Deluxe)", 192808,
        )
        assertNotNull(best)
        assertEquals(3000, best!!.width)
        assertEquals("Thank You Happy Birthday (Expanded Edition)", best.album)
    }

    @Test
    fun singleWithFeatureKeepsItsOwnSleeve() {
        val songs = listOf(
            song("expectations", "Olivia Rodrigo", "you seem pretty sad for a girl so in love", 221958, 4000),
            song("expectations", "Olivia Rodrigo & Chappell Roan", "expectations - Single", 223935, 3000),
        )
        val best = CatalogArtworkMatcher.best(
            songs, "expectations", "Olivia Rodrigo, Chappell Roan", "expectations - Single", 223935,
        )
        assertEquals("expectations - Single", best!!.album)
        // Even without album text, artist credits and duration pick the single.
        val noAlbum = CatalogArtworkMatcher.best(
            songs, "expectations (feat. Chappell Roan)", "Olivia Rodrigo", "", 223935,
        )
        assertEquals("expectations - Single", noAlbum!!.album)
    }

    @Test
    fun urlsStartAtMasterSize() {
        val urls = CatalogArtworkMatcher.urlsFor(song("a", "b", "c", 1, 4000))
        assertEquals("https://is1-ssl.mzstatic.com/x/4000x4000bb.jpg", urls.first())
    }

    @Test
    fun motionStaysInsideTheExactEdition() {
        fun row(name: String, album: String, ms: Long, id: Long) =
            CatalogSong(name, "Olivia Rodrigo & Chappell Roan", album, ms, "t/{w}x{h}bb.{f}", 3000, id)
        val songs = listOf(
            CatalogSong("expectations", "Olivia Rodrigo", "you seem pretty sad for a girl so in love", 221958, "t", 4000, 111),
            row("expectations", "expectations - Single", 223935, 222),
        )
        assertEquals(
            listOf(222L),
            CatalogArtworkMatcher.albumIds(songs, "expectations", "Olivia Rodrigo, Chappell Roan", "expectations - Single", 223935),
        )
    }

    @Test
    fun epDoesNotBorrowTheSinglesAlbum() {
        val songs = listOf(
            CatalogSong("Tendria que hablar de luz", "Ed Maverick", "Tendria que hablar de luz - Single", 200000, "t", 3000, 1),
            CatalogSong("Tendria que hablar de luz", "Ed Maverick", "Tendria que hablar de luz (Apple Music Sessions) - EP", 200500, "t", 3000, 2),
        )
        val ids = CatalogArtworkMatcher.albumIds(
            songs, "Tendria que hablar de luz", "Ed Maverick",
            "Tendria que hablar de luz (Apple Music Sessions) - EP", 200500,
        )
        assertEquals(listOf(2L), ids)
    }
}
