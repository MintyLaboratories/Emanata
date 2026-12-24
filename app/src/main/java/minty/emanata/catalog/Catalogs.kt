package minty.emanata.catalog

import android.content.Context
import androidx.annotation.VisibleForTesting
import minty.emanata.R
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.CatalogAddress
import minty.emanata.net.OpdsAddress
import minty.emanata.net.RemoteException
import minty.emanata.net.Share
import minty.emanata.net.ShareSpeed
import java.io.File

/** Opens online catalogs as shares. */
object Catalogs {
    /** Makes the catalog of a share; tests stand in their own. */
    @VisibleForTesting
    @Volatile
    internal var maker: (Share) -> Catalog = ::make

    private fun make(share: Share): Catalog = when (val at = share.path) {
        ArchiveAddress -> ArchiveOrg(name = share.name)
        // Without its address nothing is asked of it ([Remotes]); what is kept of it still shows.
        is OpdsAddress -> OpdsCatalog(share.name, at.url ?: at.copy(feed = "/").url!!, share.user, share.password, at.secrets)
        else -> throw RemoteException(RemoteException.Reason.NO_SHARE, "No such catalog: $at")
    }

    /** The Internet Archive as a location, not added yet. Kept as fast: what each request waits is hidden by reading ahead. */
    fun archive(context: Context) = Share(ArchiveAddress.ID, context.getString(R.string.catalog_archive), ArchiveAddress, "", "", speed = ShareSpeed.FAST)

    /** The file system of [share], a catalog at [address], keeping its books' records under the app's [filesDir]. */
    fun connect(share: Share, address: CatalogAddress, filesDir: File): CatalogFs {
        val secrets = when (address) {
            ArchiveAddress -> emptyList()
            is OpdsAddress -> address.secrets
        }
        return CatalogFs(maker(share), CatalogStore(CatalogStore.dirIn(filesDir, share.id), secrets))
    }
}
