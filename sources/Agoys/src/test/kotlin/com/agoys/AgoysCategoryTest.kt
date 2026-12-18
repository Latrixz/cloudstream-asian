package com.agoys

import com.lagradost.cloudstream3.MainPageRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgoysCategoryTest {
    @Test
    fun movieCategoryWalksAllThreeFullLists() {
        val provider = AgoysProvider()
        val urls = mutableListOf<String>()
        var page = 1
        while (true) {
            val result = provider.csCategoryPage("film", "{}", "", page)
            if (page % 7 != 0) assertEquals("page $page should be a full site page", 30, result.items.size)
            urls += result.items.map { it.url }
            if (!result.hasNext) break
            page++
        }
        println("Movies: $page pages, ${urls.size} cards, ${urls.toSet().size} unique")
        assertEquals("three orders × seven pages", 21, page)
        assertTrue("about 600 different movies", urls.toSet().size >= 550)
        assertEquals(0, provider.csCategoryPage("film", "{}", "", 22).items.size)
    }

    @Test
    fun narrowFilterStopsAtItsEnd() {
        val provider = AgoysProvider()
        var page = 1
        var total = 0
        while (page < 30) {
            val result = provider.csCategoryPage("film", """{"year":"2026","area":"6"}""", "", page)
            total += result.items.size
            if (!result.hasNext) break
            page++
        }
        println("Korean 2026 movies: $page pages, $total cards")
        assertTrue("a narrow filter ends inside its first list", page < 7)
    }

    @Test
    fun homeRowAndSearchPage() = runBlocking {
        val provider = AgoysProvider()
        val row = provider.mainPage.first { it.data == "shortplay" }
        val p2 = provider.getMainPage(2, MainPageRequest(row.name, row.data, false))
        val p8 = provider.getMainPage(8, MainPageRequest(row.name, row.data, false))
        val n2 = p2.items.first().list.count { !it.url.contains("csmore") }
        println("Short dramas home page 2: $n2, page 8: ${p8.items.first().list.size}, hasNext ${p2.hasNext}")
        assertTrue(n2 >= 30)
        assertTrue(p8.items.first().list.size >= 30)
        val s1 = provider.search("爱", 1)
        val s2 = provider.search("爱", 2)
        println("Search 爱: ${s1.items.size} + ${s2.items.size}, hasNext ${s1.hasNext}/${s2.hasNext}")
        assertEquals(20, s2.items.size)
        assertTrue(s1.hasNext)
        assertTrue(s1.items.map { it.url }.intersect(s2.items.map { it.url }.toSet()).isEmpty())
    }
}
