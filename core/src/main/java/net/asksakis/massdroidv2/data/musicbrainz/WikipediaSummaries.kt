package net.asksakis.massdroidv2.data.musicbrainz

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The last two steps of the description chain shared by artists and albums: from the url
 * relations of a MusicBrainz entity to the summary of its English Wikipedia article.
 *
 * A Wikipedia link in the relations is used as it is. Otherwise the Wikidata link leads to
 * the English article's title. The title is never guessed from a name: "Warpaint_(album)"
 * is the article on war paint, and the band's album is "Warpaint (Warpaint album)", which
 * only Wikidata knows.
 */
@Singleton
class WikipediaSummaries @Inject constructor(
    private val http: MetadataHttpClient,
    private val json: Json,
) {

    /** The outcome of following url relations to an article summary. */
    sealed interface Summary {
        data class Text(val text: String) : Summary

        /** No article, or one too short to describe anything. */
        data object None : Summary

        /** A request on the way failed, so whether there is an article is not known. */
        data object Failed : Summary
    }

    /**
     * The summary of the English article [relations] lead to. An article whose summary is
     * shorter than [minLength] counts as none: that is a stub rather than a description.
     */
    fun summaryFor(relations: JsonArray?, minLength: Int): Summary {
        var wikidataId: String? = null
        var wikipediaTitle: String? = null
        for (relation in relations.orEmpty()) {
            val url = relation.jsonObject["url"]?.jsonObject?.get("resource")
                ?.jsonPrimitive?.content ?: continue
            when {
                url.contains("wikidata.org/wiki/") -> wikidataId = url.substringAfterLast('/')
                url.contains("wikipedia.org/wiki/") -> wikipediaTitle = url.substringAfterLast('/')
            }
        }
        val title = wikipediaTitle ?: wikidataId?.let { id ->
            when (val fetched = http.fetch(
                "$WIKIDATA_BASE?action=wbgetentities&ids=$id&props=sitelinks&format=json"
            )) {
                is Fetched.Body -> enwikiTitle(fetched.text, id) ?: return Summary.None
                Fetched.Missing -> return Summary.None
                is Fetched.Failed -> return Summary.Failed
            }
        } ?: return Summary.None
        val encoded = URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("+", "%20")
        return when (val fetched = http.fetch("$WIKIPEDIA_BASE/$encoded")) {
            is Fetched.Body -> extract(fetched.text)?.takeIf { it.length >= minLength }
                ?.let { Summary.Text(it) } ?: Summary.None
            Fetched.Missing -> Summary.None
            is Fetched.Failed -> Summary.Failed
        }
    }

    private fun enwikiTitle(body: String, wikidataId: String): String? = runCatching {
        json.parseToJsonElement(body).jsonObject["entities"]?.jsonObject
            ?.get(wikidataId)?.jsonObject?.get("sitelinks")?.jsonObject
            ?.get("enwiki")?.jsonObject?.get("title")?.jsonPrimitive?.content
    }.getOrNull()

    private fun extract(body: String): String? = runCatching {
        json.parseToJsonElement(body).jsonObject["extract"]?.jsonPrimitive?.content?.trim()
    }.getOrNull()

    private companion object {
        const val WIKIDATA_BASE = "https://www.wikidata.org/w/api.php"
        const val WIKIPEDIA_BASE = "https://en.wikipedia.org/api/rest_v1/page/summary"
    }
}
