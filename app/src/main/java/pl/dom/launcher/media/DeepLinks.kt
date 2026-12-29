package pl.dom.launcher.media

import org.json.JSONObject
import java.io.File

/**
 * Bezpośrednie linki do tytułów w aplikacjach serwisów – numery z Wikidaty (TMDB → Wikidata).
 * Wikidata nie ma ich dla wszystkich tytułów; wtedy otwiera się sama aplikacja.
 */
class DeepLinks(filesDir: File, private val tmdb: () -> Tmdb?) {

    /** Numery tytułu w serwisach: "netflix", "disney" (film albo serial). */
    data class Ids(val netflix: String? = null, val disney: String? = null, val checkedAt: Long = 0) {
        val any: Boolean get() = netflix != null || disney != null
    }

    private val file = File(filesDir, "deep_links.json")
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Ids>().apply {
        runCatching {
            val o = JSONObject(file.readText())
            o.keys().forEach { k ->
                val v = o.getJSONObject(k)
                put(k, Ids(v.optStringOrNull("netflix"), v.optStringOrNull("disney"), v.optLong("at")))
            }
        }
    }

    /** Z pamięci (bez sieci) – np. do znaczka na stronie w telefonie. */
    fun cached(type: MediaType, tmdbId: Int): Ids? = cache[nasKey(type, tmdbId)]

    /** Numery tytułu w serwisach; sprawdzane raz na 2 tygodnie. Blokuje – wołać na IO. */
    fun ids(type: MediaType, tmdbId: Int): Ids {
        val key = nasKey(type, tmdbId)
        cache[key]?.let { if (System.currentTimeMillis() - it.checkedAt < 14 * 24 * 3600_000L) return it }
        val client = tmdb() ?: return Ids()
        val qid = runCatching { client.wikidataId(type, tmdbId) }.getOrElse { return Ids() } // brak sieci to nie „brak linku”
            ?: return save(key, Ids(checkedAt = System.currentTimeMillis()))
        val disneyLabel = if (type == MediaType.MOVIE) "Disney+ movie ID" else "Disney+ series ID"
        // Właściwości szukane po nazwie – nie trzeba znać ich numerów.
        val query = """
            SELECT ?label ?v WHERE {
              VALUES ?item { wd:$qid }
              VALUES ?label { "Netflix ID"@en "$disneyLabel"@en }
              ?p rdfs:label ?label ; wikibase:directClaim ?dc .
              ?item ?dc ?v .
            }
        """.trimIndent()
        val rows = runCatching {
            httpGetJson(
                "https://query.wikidata.org/sparql?format=json&query=${query.urlEncode()}",
                mapOf("User-Agent" to "DomLauncher/1.0 (https://github.com/bepropl/dom-launcher)", "Accept" to "application/sparql-results+json"),
            ).optJSONObject("results")?.optJSONArray("bindings").mapObjects { b ->
                val label = b.optJSONObject("label")?.optString("value") ?: return@mapObjects null
                val value = b.optJSONObject("v")?.optString("value") ?: return@mapObjects null
                label to value
            }
        }.getOrNull() ?: return Ids() // brak sieci – spróbujemy następnym razem
        val ids = Ids(
            netflix = rows.firstOrNull { it.first == "Netflix ID" }?.second,
            disney = rows.firstOrNull { it.first == disneyLabel }?.second,
            checkedAt = System.currentTimeMillis(),
        )
        return save(key, ids)
    }

    @Synchronized
    private fun save(key: String, ids: Ids): Ids {
        cache[key] = ids
        runCatching {
            val o = JSONObject()
            cache.forEach { (k, v) ->
                o.put(k, JSONObject().put("netflix", v.netflix ?: JSONObject.NULL).put("disney", v.disney ?: JSONObject.NULL).put("at", v.checkedAt))
            }
            file.writeText(o.toString())
        }
        return ids
    }
}
