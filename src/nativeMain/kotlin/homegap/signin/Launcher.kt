package homegap.signin

import io.ktor.http.Parameters
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The peer that carries a resource, as the resource list of the apps shows it. */
@Serializable
data class LauncherSite(
    val siteId: Int,
    val name: String,
    val niceId: String = name,
    val online: Boolean = true,
    val type: String = "newt",
)

/**
 * A row of the resource list of the apps: a private name ([mode] `host`) or an exit ([mode]
 * `gateway`). The apps read each field, and some apps refuse a row that lacks one.
 */
@Serializable
data class LauncherResource(
    val siteResourceId: Int,
    val niceId: String,
    val name: String,
    val mode: String,
    val sites: List<LauncherSite>,
    /** The private name. The apps show it and copy it. */
    val alias: String? = null,
    val accessDisplay: String = alias.orEmpty(),
    val accessCopyValue: String = alias.orEmpty(),
    val accessUrl: String? = null,
    val iconUrl: String? = null,
    val pamMode: String? = null,
    val enabled: Boolean = true,
    val labels: List<JsonObject> = emptyList(),
    val resourceType: String = "site",
    val resourceId: Int = siteResourceId,
    val launcherResourceKey: String = "$resourceType:$siteResourceId",
    val site: LauncherSite? = sites.firstOrNull(),
) {
    /** True if [text] is a part of a name of this row. An empty text matches each row. */
    fun matches(text: String): Boolean =
        (listOf(name, niceId, alias.orEmpty()) + sites.map { it.name }).any { it.contains(text, ignoreCase = true) }

    companion object {
        private const val HOST = "host"

        /** The row of the private name [name] on the peer [site]. */
        fun host(id: Int, name: String, site: LauncherSite): LauncherResource =
            LauncherResource(id, niceId = name, name = name, mode = HOST, sites = listOf(site), alias = name)

        /** The row of [exit]. It has the id of the exit, so the apps know which row is the exit in use. */
        fun exit(exit: ExitResource): LauncherResource {
            val sites = exit.siteIds.zip(exit.siteNames) { id, name -> LauncherSite(id, name) }
            return LauncherResource(
                siteResourceId = exit.siteResourceId,
                niceId = exit.niceId,
                name = exit.name,
                mode = exit.mode,
                sites = sites,
            )
        }
    }
}

/** The page of a list that a call asks for. The apps ask for the next page while a page is full. */
class Page private constructor(private val number: Int, private val size: Int) {
    fun <T> of(rows: List<T>): List<T> {
        val before = ((number - 1).toLong() * size).coerceAtMost(rows.size.toLong()).toInt()
        return rows.drop(before).take(size)
    }

    /** The object `pagination` of the answer for a list of [total] rows. */
    fun pagination(total: Int): JsonObject = buildJsonObject {
        put("total", total)
        put("page", number)
        put("pageSize", size)
    }

    companion object {
        /** The largest page. The command line client asks for this size and reads no second page of some lists. */
        private const val MAX_SIZE = 1000

        fun from(query: Parameters, defaultSize: Int): Page {
            val number = query["page"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            val size = query["pageSize"]?.toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(MAX_SIZE) ?: defaultSize
            return Page(number, size)
        }
    }
}
