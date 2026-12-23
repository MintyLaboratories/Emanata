package minty.emanata.net

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import javax.net.SocketFactory

/**
 * Makes sockets, connecting for up to [connectTimeout] ms, that close themselves once their
 * input ends or fails. SMBJ, told the server ended a connection, first logs its session off over
 * it, waiting out the answer timeout while the connection still counts as open; on a closed
 * socket that fails at once.
 */
internal class EndingSockets(private val connectTimeout: Int) : SocketFactory() {
    override fun createSocket(): Socket = Ending()

    override fun createSocket(host: String, port: Int): Socket = connected(InetSocketAddress(host, port), null)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connected(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket = connected(InetSocketAddress(host, port), null)

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        connected(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

    private fun connected(to: InetSocketAddress, from: InetSocketAddress?): Socket {
        val socket = Ending()
        try {
            from?.let(socket::bind)
            socket.connect(to, connectTimeout)
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }
        return socket
    }

    private class Ending : Socket(Proxy.NO_PROXY) {
        override fun getInputStream(): InputStream = object : FilterInputStream(super.getInputStream()) {
            override fun read(): Int = ending { super.read() }

            override fun read(b: ByteArray, off: Int, len: Int): Int = ending { super.read(b, off, len) }
        }

        /** What [read] gives; the socket closed first when that is the end or a failure. */
        private inline fun ending(read: () -> Int): Int {
            val n = try {
                read()
            } catch (e: IOException) {
                runCatching { close() }
                throw e
            }
            if (n < 0) runCatching { close() }
            return n
        }
    }
}
