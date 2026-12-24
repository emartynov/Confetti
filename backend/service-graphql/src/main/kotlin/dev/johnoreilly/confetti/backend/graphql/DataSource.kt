package dev.johnoreilly.confetti.backend.graphql

interface DataSource {
  fun rooms(): List<Room>
  fun sessions(
    first: Int,
    after: String?,
    filter: SessionFilter?,
    orderBy: SessionOrderBy?
  ): SessionConnection

  fun sessions(ids: List<String>): List<Session>
  fun speakers(first: Int, after: String?): SpeakerConnection
  fun speakers(ids: List<String>): List<Speaker>
  fun venues(): List<Venue>
  fun partnerGroups(): List<PartnerGroup>
  fun conference(): Conference
  fun bookmarks(): Set<String>

  fun addBookmark(sessionId: String): Set<String>
  fun removeBookmark(sessionId: String): Set<String>
  fun speaker(id: String): Speaker
  fun deleteUserData()
}

/** The [first] speakers following the one [after] names. The cursor is the page's last speaker, or null when nobody follows. */
internal fun List<Speaker>.page(first: Int, after: String?): SpeakerConnection {
  val start = if (after == null) 0 else indexOfFirst { it.id == after } + 1
  // The speaker is gone since the previous page.
  if (after != null && start == 0) return SpeakerConnection(emptyList(), PageInfo(null))

  val nodes = drop(start).take(first)
  val hasMore = start + nodes.size < size
  return SpeakerConnection(nodes, PageInfo(endCursor = if (hasMore) nodes.lastOrNull()?.id else null))
}
