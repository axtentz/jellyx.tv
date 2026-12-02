package dev.jdtech.jellyfin.models

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingPlatformFilterTest {

    @Test
    fun allSixPlatformsMatchExpectedStudiosAndProductionHouses() {
        val disney = StreamingPlatformCatalog.findById("disney")!!
        listOf(
                "Walt Disney Pictures",
                "Pixar",
                "Marvel Studios",
                "Lucasfilm Ltd.",
                "20th Century Studios",
            )
            .forEach { studio ->
                assertTrue(
                    "Expected Disney+ to match $studio",
                    StreamingPlatformCatalog.matchesStudioName(disney, studio),
                )
            }

        val prime = StreamingPlatformCatalog.findById("prime")!!
        listOf("Amazon Studios", "Amazon MGM Studios").forEach { studio ->
            assertTrue(
                "Expected Prime Video to match $studio",
                StreamingPlatformCatalog.matchesStudioName(prime, studio),
            )
        }

        val hbo = StreamingPlatformCatalog.findById("hbo")!!
        listOf("HBO Max", "Max", "Warner Bros. Pictures", "DC Studios").forEach { studio ->
            assertTrue(
                "Expected HBO / Max to match $studio",
                StreamingPlatformCatalog.matchesStudioName(hbo, studio),
            )
        }

        val netflix = StreamingPlatformCatalog.findById("netflix")!!
        assertTrue(StreamingPlatformCatalog.matchesStudioName(netflix, "Netflix Animation"))

        val paramount = StreamingPlatformCatalog.findById("paramount")!!
        listOf("Paramount Pictures", "Showtime", "Nickelodeon", "CBS Studios").forEach { studio ->
            assertTrue(
                "Expected Paramount+ to match $studio",
                StreamingPlatformCatalog.matchesStudioName(paramount, studio),
            )
        }

        val apple = StreamingPlatformCatalog.findById("apple")!!
        listOf("Apple Studios", "Apple Original Films").forEach { studio ->
            assertTrue(
                "Expected Apple TV+ to match $studio",
                StreamingPlatformCatalog.matchesStudioName(apple, studio),
            )
        }
    }

    @Test
    fun matchStudioIds_returnsOnlyMatchingDistinctUuids() {
        val marvelId = UUID.randomUUID()
        val pixarId = UUID.randomUUID()
        val paramountId = UUID.randomUUID()
        val serverStudios =
            listOf(
                marvelId to "Marvel Studios",
                pixarId to "Pixar Animation Studios",
                marvelId to "Marvel",
                paramountId to "Paramount Pictures",
            )

        val disney = StreamingPlatformCatalog.findById("disney")!!
        val matched = StreamingPlatformCatalog.matchStudioIds(disney, serverStudios)

        assertEquals(listOf(marvelId, pixarId), matched)
    }

    @Test
    fun findByQuery_resolvesAliasesCaseInsensitively() {
        assertEquals("netflix", StreamingPlatformCatalog.findByQuery("  NETFLIX ")?.id)
        assertEquals("prime", StreamingPlatformCatalog.findByQuery("Amazon   Prime Video")?.id)
        assertEquals("hbo", StreamingPlatformCatalog.findByQuery("hbo max")?.id)
        assertEquals("hbo", StreamingPlatformCatalog.findByQuery("MAX")?.id)
        assertEquals("disney", StreamingPlatformCatalog.findByQuery("Disney Plus")?.id)
        assertEquals("paramount", StreamingPlatformCatalog.findByQuery("PARAMOUNT+")?.id)
        assertEquals("apple", StreamingPlatformCatalog.findByQuery("apple tv plus")?.id)
        assertNotNull(StreamingPlatformCatalog.findById("DISNEY"))
        assertNull(StreamingPlatformCatalog.findByQuery("Unknown Service"))
    }

    @Test
    fun antiFalsePositiveChecks_doNotCrossMatchUnrelatedStudios() {
        val hbo = StreamingPlatformCatalog.findById("hbo")!!
        assertFalse(StreamingPlatformCatalog.matchesStudioName(hbo, "Mad Max Productions"))
        assertFalse(StreamingPlatformCatalog.matchesStudioName(hbo, "Miramax"))

        val apple = StreamingPlatformCatalog.findById("apple")!!
        assertFalse(StreamingPlatformCatalog.matchesStudioName(apple, "Pineapple Studios"))

        val disney = StreamingPlatformCatalog.findById("disney")!!
        assertFalse(StreamingPlatformCatalog.matchesStudioName(disney, "Paramount"))
    }

    @Test
    fun matchTagNames_matchesPlatformTagsAndRejectsFalsePositives() {
        val netflix = StreamingPlatformCatalog.findById("netflix")!!
        assertEquals(
            listOf("Netflix", "Netflix Original", "Streaming: Netflix", "Películas Netflix"),
            StreamingPlatformCatalog.matchTagNames(
                netflix,
                listOf(
                    "Netflix",
                    "Netflix Original",
                    "Streaming: Netflix",
                    "Películas Netflix",
                    "Netflix",
                    "Drama",
                ),
            ),
        )

        val prime = StreamingPlatformCatalog.findById("prime")!!
        assertEquals(
            listOf("Prime Video", "Amazon Originals", "Amazon"),
            StreamingPlatformCatalog.matchTagNames(
                prime,
                listOf(
                    "Prime Video",
                    "Amazon Originals",
                    "Amazon",
                    "amazon rainforest",
                    "prime minister",
                ),
            ),
        )

        val hbo = StreamingPlatformCatalog.findById("hbo")!!
        assertEquals(
            listOf("HBO Max", "Max", "HBO Originals"),
            StreamingPlatformCatalog.matchTagNames(
                hbo,
                listOf("HBO Max", "Max", "HBO Originals", "maximus", "miramax", "mad max"),
            ),
        )

        val apple = StreamingPlatformCatalog.findById("apple")!!
        assertEquals(
            listOf("Apple TV+", "Apple Originals"),
            StreamingPlatformCatalog.matchTagNames(
                apple,
                listOf("Apple TV+", "Apple Originals", "apple pie", "pineapple"),
            ),
        )
    }

    @Test
    fun matchesContainerName_matchesLibrariesAndCollectionsSafely() {
        val netflix = StreamingPlatformCatalog.findById("netflix")!!
        assertTrue(StreamingPlatformCatalog.matchesContainerName(netflix, "Netflix"))
        assertTrue(StreamingPlatformCatalog.matchesContainerName(netflix, "Netflix Original"))
        assertTrue(StreamingPlatformCatalog.matchesContainerName(netflix, "Streaming: Netflix"))
        assertTrue(StreamingPlatformCatalog.matchesContainerName(netflix, "Películas Netflix"))

        val disney = StreamingPlatformCatalog.findById("disney")!!
        assertTrue(StreamingPlatformCatalog.matchesContainerName(disney, "Disney Plus"))
        assertTrue(StreamingPlatformCatalog.matchesContainerName(disney, "Disney+ Originals"))

        val hbo = StreamingPlatformCatalog.findById("hbo")!!
        assertTrue(StreamingPlatformCatalog.matchesContainerName(hbo, "HBO Max"))
        assertTrue(StreamingPlatformCatalog.matchesContainerName(hbo, "Max"))
        assertFalse(StreamingPlatformCatalog.matchesContainerName(hbo, "maximus"))
        assertFalse(StreamingPlatformCatalog.matchesContainerName(hbo, "miramax"))
        assertFalse(StreamingPlatformCatalog.matchesContainerName(hbo, "Mad Max"))

        val prime = StreamingPlatformCatalog.findById("prime")!!
        assertTrue(StreamingPlatformCatalog.matchesContainerName(prime, "Amazon Originals"))
        assertTrue(StreamingPlatformCatalog.matchesContainerName(prime, "Prime Video"))
        assertFalse(StreamingPlatformCatalog.matchesContainerName(prime, "amazon rainforest"))
        assertFalse(StreamingPlatformCatalog.matchesContainerName(prime, "prime minister"))

        val apple = StreamingPlatformCatalog.findById("apple")!!
        assertTrue(StreamingPlatformCatalog.matchesContainerName(apple, "Apple TV+"))
        assertTrue(StreamingPlatformCatalog.matchesContainerName(apple, "Apple Originals"))
        assertFalse(StreamingPlatformCatalog.matchesContainerName(apple, "pineapple"))
        assertFalse(StreamingPlatformCatalog.matchesContainerName(apple, "apple pie"))

        val paramount = StreamingPlatformCatalog.findById("paramount")!!
        assertTrue(StreamingPlatformCatalog.matchesContainerName(paramount, "Paramount+"))
        assertFalse(StreamingPlatformCatalog.matchesContainerName(paramount, ""))
    }
}
