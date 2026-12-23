package minty.emanata.catalog

import minty.emanata.net.ArchiveAddress
import minty.emanata.net.FakeWeb
import minty.emanata.net.Metered
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetRules
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.ShareSpeed
import minty.emanata.net.WebClient
import java.io.Closeable
import java.io.File

/** A catalog at `books.example` of [web] whose folders are what [folders] holds; asking for one is a request there. */
class FakeCatalog(web: FakeWeb, user: String = "", password: String = "") : Catalog {
    override val web = WebClient("Catalog", web.https("books.example"), user, password, answerMs = { 10_000L }, base = web.client)
    private val site = web.https("books.example")
    val folders = HashMap<String, CatalogFolder>()

    /** Whether a folder's key tells where it is listed. */
    var keysTell = true

    override val roots = listOf(CatalogRoot("top", CatalogRoot.Kind.WHOLE))

    override fun page(ref: String, next: String?): FeedPage {
        web.bytes(site.newBuilder().addPathSegment("list").addPathSegment(ref).build(), 1000)
        val folder = folders[ref]
        return FeedPage(folder?.title, folder?.books.orEmpty().map { CatalogEntry.Book(ref, it) }, folder = folder)
    }

    override fun search(root: CatalogRoot, text: String): String? = null

    override fun keyOf(ref: String): String? = ref.takeIf { keysTell }

    override fun refOf(key: String): String? = key.takeIf { keysTell }
}

/** Serves [catalog] as [share], its books' records under [dir] without [secrets], until closed. */
class CatalogShare(private val catalog: Catalog, dir: File, secrets: List<String> = emptyList(), share: Share = share()) : Closeable {
    val store = CatalogStore(dir, secrets)

    init {
        val fs = CatalogFs(catalog, store)
        Remotes.serve(listOf(share)) { fs }
    }

    override fun close() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        catalog.close()
        metered(false)
        NetPolicy.rules = NetRules()
    }

    companion object {
        const val ID = ArchiveAddress.ID

        fun share() = Share(ID, "Catalog", ArchiveAddress, "", "", speed = ShareSpeed.FAST)

        fun path(folder: String, name: String) = "/net/$ID/$folder/$name"

        /** Says whether the connection is metered from now on. */
        fun metered(on: Boolean) {
            Metered.probe = { Metered.Link(connected = true, notMetered = !on, activeMetered = on, cellular = on) }
            Metered.forget()
        }
    }
}
