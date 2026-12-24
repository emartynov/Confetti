package dev.johnoreilly.confetti.backend.graphql

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PagingTest {
  private val source = TestDataSource()

  @Test
  fun followingTheSpeakersCursorReturnsEverySpeakerOnce() {
    val all = source.speakers(first = 1000, after = null).nodes.map { it.id }

    assertEquals(all, allPages { source.speakers(first = 30, after = it).let { page -> page.nodes.map { it.id } to page.pageInfo } })
  }

  @Test
  fun theLastSpeakersPageHasNoCursor() {
    val count = source.speakers(first = 1000, after = null).nodes.size

    assertNull(source.speakers(first = count, after = null).pageInfo.endCursor)
    assertNull(source.speakers(first = count + 1, after = null).pageInfo.endCursor)
  }

  @Test
  fun theTestConferencesSessionsEnd() {
    val all = source.sessions(first = 5000, after = null, filter = null, orderBy = null)

    assertNull(all.pageInfo.endCursor)
    assertEquals(
      all.nodes.map { it.id },
      allPages { source.sessions(first = 300, after = it, filter = null, orderBy = null).let { page -> page.nodes.map { it.id } to page.pageInfo } },
    )
  }

  private fun allPages(page: (after: String?) -> Pair<List<String>, PageInfo>): List<String> = buildList {
    var after: String? = null
    repeat(100) {
      val (ids, pageInfo) = page(after)
      addAll(ids)
      after = pageInfo.endCursor ?: return@buildList
    }
    error("The cursors never end")
  }
}
