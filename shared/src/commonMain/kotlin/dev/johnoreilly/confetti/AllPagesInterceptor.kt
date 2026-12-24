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
 */
internal object AllPagesInterceptor : ApolloInterceptor {
    /** Far more than any conference has: past it, the cursors are taken to never end. */
    private const val MAX_PAGES = 10

    override fun <D : Operation.Data> intercept(
        request: ApolloRequest<D>,
        chain: ApolloInterceptorChain,
    ): Flow<ApolloResponse<D>> = chain.proceed(request).map { response ->
        try {
            @Suppress("UNCHECKED_CAST")
            when (val data: Operation.Data? = response.data) {
                is GetConferenceDataQuery.Data -> response.newBuilder().data(data.withAllPages(request, chain) as D).build()
                is GetSessionsQuery.Data -> response.newBuilder().data(data.withAllPages(request, chain) as D).build()
                is GetSpeakersQuery.Data -> response.newBuilder().data(data.withAllPages(request, chain) as D).build()
                else -> response
            }
        } catch (e: ApolloException) {
            response.newBuilder().data(null).errors(null).exception(e).build()
        }
    }

    private suspend fun GetConferenceDataQuery.Data.withAllPages(
        request: ApolloRequest<*>,
        chain: ApolloInterceptorChain,
    ): GetConferenceDataQuery.Data {
        if (sessions.pageInfo.endCursor == null && speakers.pageInfo.endCursor == null) return this
        return coroutineScope {
            val moreSessions = async { sessionsAfter(sessions.pageInfo.endCursor, request, chain) }
            val moreSpeakers = async { speakersAfter(speakers.pageInfo.endCursor, request, chain) }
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
    }

    private suspend fun GetSessionsQuery.Data.withAllPages(
        request: ApolloRequest<*>,
        chain: ApolloInterceptorChain,
    ): GetSessionsQuery.Data {
        if (sessions.pageInfo.endCursor == null) return this
        val more = sessionsAfter(sessions.pageInfo.endCursor, request, chain)
        return copy(
            sessions = sessions.copy(
                nodes = (sessions.nodes + more).distinctBy { it.id },
                pageInfo = sessions.pageInfo.copy(endCursor = null),
            ),
        )
    }

    private suspend fun GetSpeakersQuery.Data.withAllPages(
        request: ApolloRequest<*>,
        chain: ApolloInterceptorChain,
    ): GetSpeakersQuery.Data {
        if (speakers.pageInfo.endCursor == null) return this
        val more = speakersAfter(speakers.pageInfo.endCursor, request, chain)
        return copy(
            speakers = speakers.copy(
                nodes = (speakers.nodes + more).distinctBy { it.id },
                pageInfo = speakers.pageInfo.copy(endCursor = null),
            ),
        )
    }

    private suspend fun sessionsAfter(cursor: String?, request: ApolloRequest<*>, chain: ApolloInterceptorChain) =
        itemsAfter(cursor) { after ->
            val sessions = chain.fetch(request, GetSessionsQuery(after = Optional.present(after))).sessions
            sessions.nodes to sessions.pageInfo.endCursor
        }

    private suspend fun speakersAfter(cursor: String?, request: ApolloRequest<*>, chain: ApolloInterceptorChain) =
        itemsAfter(cursor) { after ->
            val speakers = chain.fetch(request, GetSpeakersQuery(after = Optional.present(after))).speakers
            speakers.nodes to speakers.pageInfo.endCursor
        }

    /** The items of every page after the first, which ended at [cursor]. [page] loads one, with its own cursor. */
    private suspend fun <T> itemsAfter(cursor: String?, page: suspend (after: String) -> Pair<List<T>, String?>): List<T> {
        val items = mutableListOf<T>()
        val cursors = mutableSetOf<String>()
        var after = cursor
        while (after != null) {
            if (!cursors.add(after)) throw DefaultApolloException("The cursor $after leads back to itself")
            if (cursors.size == MAX_PAGES) throw DefaultApolloException("More than $MAX_PAGES pages")
            val (nodes, endCursor) = page(after)
            // The backend can't always tell that a full page is the last one: an empty one follows it.
            if (nodes.isEmpty()) break
            items += nodes
            after = endCursor
        }
        return items
    }

    /** [query]'s data, asked for as [request] was (its headers carry the user's token). */
    @OptIn(ApolloExperimental::class)
    private suspend fun <D : Query.Data> ApolloInterceptorChain.fetch(request: ApolloRequest<*>, query: Query<D>): D {
        val response = proceed(request.newBuilder(query).build()).first()
        response.exception?.let { throw it }
        response.errors?.firstOrNull()?.let { throw ApolloGraphQLException(it) }
        return response.dataOrThrow()
    }
}
