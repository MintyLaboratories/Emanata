package minty.emanata.catalog

import androidx.annotation.VisibleForTesting
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.CatalogAddress
import minty.emanata.net.OpdsAddress
import minty.emanata.net.RemoteException
import minty.emanata.net.Share
import java.io.File

/** Opens online catalogs as shares. */
object Catalogs {
    /** Makes the catalog of a share; tests stand in their own. */
    @VisibleForTesting
    @Volatile
    internal var maker: (Share) -> Catalog = ::make

    private fun make(share: Share): Catalog =
        if (share.path == ArchiveAddress) ArchiveOrg(name = share.name) else throw RemoteException(RemoteException.Reason.NO_SHARE, "No such catalog: ${share.path}")

    /** The file system of [share], a catalog at [address], keeping its books' records under the app's [filesDir]. */
    fun connect(share: Share, address: CatalogAddress, filesDir: File): CatalogFs {
        val secrets = when (address) {
            ArchiveAddress -> emptyList()
            is OpdsAddress -> address.secrets
        }
        return CatalogFs(maker(share), CatalogStore(CatalogStore.dirIn(filesDir, share.id), secrets))
    }
}
