package dev.johnoreilly.confetti

import com.apollographql.apollo.annotations.ApolloExperimental
import com.apollographql.apollo.api.ApolloRequest
import com.apollographql.apollo.api.ApolloResponse
import com.apollographql.apollo.api.Operation
import com.apollographql.apollo.api.Optional
import com.apollographql.apollo.api.Query
import com.apollographql.apollo.exception.ApolloException
import com.apollographql.apollo.exception.ApolloGraphQLException
import com.apollographql.apollo.exception.DefaultApolloException
import com.apollographql.apollo.interceptor.ApolloInterceptor
import com.apollographql.apollo.interceptor.ApolloInterceptorChain
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * Answers the queries that list a conference's sessions or speakers with all of them, however many
 * pages the backend serves them in.
 *
 * It goes between the cache and the network, so the cache only ever sees whole lists: they are
 * saved in one go, and read back (offline, say) as if they had been a single page. When a later
 * page fails the whole request does, and what was saved before stays as it was; a list with its end
 * missing would look like a complete one.
 *
 * The queries spell out the sessions' order, though it is the backend's default: it is part of the
 * cache key, so sessions saved by versions that stopped at the first page aren't taken for all of them.
 */
internal object AllPagesInterceptor : ApolloInterceptor {
    override fun <D : Operation.Data> intercept(
        request: ApolloRequest<D>,
        chain: ApolloInterceptorChain,
    ): Flow<ApolloResponse<D>> = chain.proceed(request).map { response ->
        val laterPages = LaterPages(request, chain)
        try {
            val data = when (val firstPage: Operation.Data? = response.data) {
                is GetConferenceDataQuery.Data -> firstPage.with(laterPages)
                is GetSessionsQuery.Data -> firstPage.with(laterPages)
                is GetSpeakersQuery.Data -> firstPage.with(laterPages)
                else -> return@map response
            }
            // Each branch returns the type it was given, which the compiler can't tell is D
            @Suppress("UNCHECKED_CAST")
            response.newBuilder().data(data as D).build()
        } catch (e: ApolloException) {
            response.newBuilder().data(null).errors(null).exception(e).build()
        }
    }
}

/** A list the backend serves in pages: the query for a later page, and where its answer has the items. */
private sealed interface PagedList<T, D : Query.Data> {
    fun query(after: String): Query<D>
    fun page(data: D): Page<T>

    data object Sessions : PagedList<GetSessionsQuery.Node, GetSessionsQuery.Data> {
        override fun query(after: String) = GetSessionsQuery(after = Optional.present(after))
        override fun page(data: GetSessionsQuery.Data) = Page(data.sessions.nodes, data.sessions.pageInfo.endCursor)
    }

    data object Speakers : PagedList<GetSpeakersQuery.Node, GetSpeakersQuery.Data> {
        override fun query(after: String) = GetSpeakersQuery(after = Optional.present(after))
        override fun page(data: GetSpeakersQuery.Data) = Page(data.speakers.nodes, data.speakers.pageInfo.endCursor)
    }
}

private class Page<T>(val items: List<T>, val endCursor: String?)

private suspend fun GetConferenceDataQuery.Data.with(laterPages: LaterPages) = coroutineScope {
    val moreSessions = async { laterPages.of(PagedList.Sessions, sessions.pageInfo.endCursor) }
    val moreSpeakers = async { laterPages.of(PagedList.Speakers, speakers.pageInfo.endCursor) }
    copy(
        sessions = sessions.copy(
            nodes = (sessions.nodes + moreSessions.await().map {
                GetConferenceDataQuery.Node(it.__typename, it.id, it.sessionDetails)
            }).distinctBy { it.id },
            pageInfo = sessions.pageInfo.copy(endCursor = null),
        ),
        speakers = speakers.copy(
            nodes = (speakers.nodes + moreSpeakers.await().map {
                GetConferenceDataQuery.Node1(it.__typename, it.id, it.speakerDetails)
            }).distinctBy { it.id },
            pageInfo = speakers.pageInfo.copy(endCursor = null),
        ),
    )
}

private suspend fun GetSessionsQuery.Data.with(laterPages: LaterPages) = copy(
    sessions = sessions.copy(
        nodes = (sessions.nodes + laterPages.of(PagedList.Sessions, sessions.pageInfo.endCursor)).distinctBy { it.id },
        pageInfo = sessions.pageInfo.copy(endCursor = null),
    ),
)

private suspend fun GetSpeakersQuery.Data.with(laterPages: LaterPages) = copy(
    speakers = speakers.copy(
        nodes = (speakers.nodes + laterPages.of(PagedList.Speakers, speakers.pageInfo.endCursor)).distinctBy { it.id },
        pageInfo = speakers.pageInfo.copy(endCursor = null),
    ),
)

/** Gets the pages after the first, asked for as [request] was (its headers carry the user's token). */
private class LaterPages(private val request: ApolloRequest<*>, private val chain: ApolloInterceptorChain) {

    /** The items of every page of [list] after the one that ended at [cursor]: none if that is null. */
    suspend fun <T, D : Query.Data> of(list: PagedList<T, D>, cursor: String?): List<T> {
        val items = mutableListOf<T>()
        val cursors = mutableSetOf<String>()
        var after = cursor
        while (after != null) {
            if (!cursors.add(after)) throw DefaultApolloException("The cursor $after leads back to itself")
            if (cursors.size == MAX_PAGES) throw DefaultApolloException("More than $MAX_PAGES pages")
            val page = list.page(fetch(list.query(after)))
            // The backend can't always tell that a full page is the last one: an empty one follows it.
            if (page.items.isEmpty()) break
            items += page.items
            after = page.endCursor
        }
        return items
    }

    @OptIn(ApolloExperimental::class)
    private suspend fun <D : Query.Data> fetch(query: Query<D>): D {
        val response = chain.proceed(request.newBuilder(query).build()).first()
        response.exception?.let { throw it }
        response.errors?.firstOrNull()?.let { throw ApolloGraphQLException(it) }
        return response.dataOrThrow()
    }

    private companion object {
        /** Far more than any conference has: past it, the cursors are taken to never end. */
        const val MAX_PAGES = 10
    }
}
