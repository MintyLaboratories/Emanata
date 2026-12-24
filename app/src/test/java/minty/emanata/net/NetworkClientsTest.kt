package minty.emanata.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipFile

/**
 * Every way online starts in a file listed here, read from the compiled classes. A new one needs its
 * redirects, its addresses ([WebGuard], [DavUrl.isPrivate]) and metered connections ([NetPolicy])
 * thought through, and a line in PRIVACY.md, before its file joins the list. Clients derived from
 * these (`newBuilder()`) keep their rules and do not count.
 */
class NetworkClientsTest {

    private val known = mapOf(
        "OkHttpClient" to setOf(
            "DavFs.kt", // WebDAV shares
            "ModelStore.kt", // AI models
            "SiteIcons.kt", // search sites' icons
            "WebClient.kt" // online catalogs
        ),
        "SMBClient" to setOf("SmbFs.kt", "ShareSpeedService.kt"), // SMB shares; their speed check (debug and bench builds)
        "Socket" to setOf("EndingSockets.kt", "ShareSpeedService.kt") // the SMB clients' own
    )

    /** What opening a way online calls: class and method, with its parameters where others share its name, to the name in [known]. */
    private val ways = mapOf(
        "okhttp3/OkHttpClient.<init>" to "OkHttpClient",
        "okhttp3/OkHttpClient\$Builder.<init>" to "OkHttpClient",
        "com/hierynomus/smbj/SMBClient.<init>" to "SMBClient",
        "java/net/Socket.<init>" to "Socket",
        "java/net/DatagramSocket.<init>" to "Socket",
        "java/net/MulticastSocket.<init>" to "Socket",
        "java/nio/channels/SocketChannel.open" to "Socket",
        "java/nio/channels/DatagramChannel.open" to "Socket",
        "javax/net/SocketFactory.createSocket" to "Socket",
        "javax/net/ssl/SSLSocketFactory.createSocket" to "Socket",
        "java/net/URL.openConnection" to "URL",
        "java/net/URL.openStream" to "URL",
        "java/net/URL.getContent" to "URL",
        "kotlin/io/TextStreamsKt.readBytes(Ljava/net/URL;)" to "URL", // readText too: it is inlined
        "android/net/Network.openConnection" to "URL",
        "android/webkit/WebView.<init>" to "WebView",
        "android/app/DownloadManager.enqueue" to "DownloadManager"
    )

    /** The ways online class file [bytes] calls, each with its source file. */
    private fun waysIn(bytes: ByteArray): Set<Pair<String, String>> {
        var source = "?"
        val found = HashSet<String>()
        ClassReader(bytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitSource(file: String?, debug: String?) {
                    source = file ?: "?"
                }

                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?) =
                    object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                            (ways["$owner.$name"] ?: ways["$owner.$name${descriptor.substringBeforeLast(')')})"])?.let(found::add)
                        }
                    }
            },
            ClassReader.SKIP_FRAMES
        )
        return found.mapTo(HashSet()) { it to source }
    }

    private fun classBytes(of: Class<*>): ByteArray = of.getResourceAsStream("/${of.name.replace('.', '/')}.class")!!.use { it.readBytes() }

    @Test
    fun everyWayOnlineStartsInAKnownFile() {
        val app = File(WebClient::class.java.protectionDomain.codeSource.location.toURI())
        val classes = if (app.isDirectory) {
            app.walk().filter { it.extension == "class" }.map { it.readBytes() }.toList()
        } else {
            ZipFile(app).use { zip -> zip.entries().asSequence().filter { it.name.endsWith(".class") }.map { zip.getInputStream(it).readBytes() }.toList() }
        }
        assertTrue("${classes.size} classes in $app", classes.size > 500)
        val found = classes.flatMap(::waysIn).groupBy({ it.first }, { it.second }).mapValues { it.value.toSortedSet() }
        assertEquals(known.mapValues { it.value.toSortedSet() }.toSortedMap(), found.toSortedMap())
    }

    /** One of each kind, for [aNewWayOnlineIsSeen]. */
    @Suppress("unused")
    private class Sample {
        fun plain() = okhttp3.OkHttpClient()
        fun built() = lazy { okhttp3.OkHttpClient.Builder().build() }
        fun derived(client: okhttp3.OkHttpClient) = client.newBuilder().build()
        fun url() = java.net.URL("https://example.com").openStream()
    }

    /** A page read in one call, for [aNewWayOnlineIsSeen]. */
    @Suppress("unused")
    private class Page {
        fun text(address: String) = java.net.URL(address).readText()
        fun file(file: File) = file.readBytes()
    }

    /** Sockets of the less usual kinds, for [aNewWayOnlineIsSeen]. */
    @Suppress("unused")
    private class Sockets {
        fun group() = java.net.MulticastSocket()
    }

    @Suppress("unused")
    private class SecureSockets {
        fun layered(factory: javax.net.ssl.SSLSocketFactory, socket: java.net.Socket) = factory.createSocket(socket, "example.com", 443, true)
    }

    @Test
    fun aNewWayOnlineIsSeen() {
        assertEquals(setOf("OkHttpClient" to "NetworkClientsTest.kt", "URL" to "NetworkClientsTest.kt"), waysIn(classBytes(Sample::class.java)))
        assertEquals(setOf("URL" to "NetworkClientsTest.kt"), waysIn(classBytes(Page::class.java)))
        for (sockets in listOf(Sockets::class.java, SecureSockets::class.java)) assertEquals(setOf("Socket" to "NetworkClientsTest.kt"), waysIn(classBytes(sockets)))
        assertEquals(emptySet<Pair<String, String>>(), waysIn(classBytes(WebGuard::class.java)))
    }
}
