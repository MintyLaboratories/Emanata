package minty.emanata.net

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import minty.emanata.R
import minty.emanata.net.FakeSmbServer.Answer
import minty.emanata.net.FakeSmbServer.Companion.FLAG_ANONYMOUS
import minty.emanata.net.FakeSmbServer.Companion.FLAG_GUEST
import minty.emanata.net.FakeSmbServer.Companion.SMB_2_0_2
import minty.emanata.net.FakeSmbServer.Companion.SMB_2_1
import minty.emanata.net.FakeSmbServer.Companion.SMB_3_0_2
import minty.emanata.net.FakeSmbServer.Companion.SMB_3_1_1
import minty.emanata.net.FakeSmbServer.Companion.STATUS_ACCESS_DENIED
import minty.emanata.net.FakeSmbServer.Companion.STATUS_INSUFF_SERVER_RESOURCES
import minty.emanata.net.FakeSmbServer.Companion.STATUS_LOGON_FAILURE
import minty.emanata.net.SmbFs.Refusal
import minty.emanata.net.SmbFs.Then
import minty.emanata.testing.Waits
import minty.emanata.ui.LocationSheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeoutException

/**
 * Signing in to SMB shares against [FakeSmbServer] on the loopback, answering as Samba 4.23
 * does (smb2_sesssetup.c): an anonymous session carries no session flag (SMB 3 clients are
 * told neither "anonymous" nor "guest"); a user mapped to the guest account ("map to guest
 * = Bad User") carries the guest flag. Windows flags anonymous sessions.
 */
class SmbSignInTest {

    private fun share(port: Int, user: String = "", password: String = "") =
        Share("s1", "Share A", SharePath("127.0.0.1", port, "books", ""), user, password)

    /** Answers as Samba does: anonymous as [anonymous], the user "Guest" as [guest], any other user refused. */
    private fun samba(anonymous: Answer, guest: Answer): (String) -> Answer = { user ->
        when (user) {
            "" -> anonymous
            "Guest" -> guest
            else -> Answer(STATUS_LOGON_FAILURE)
        }
    }

    private val unflagged = Answer()
    private val asGuest = Answer(flags = FLAG_GUEST)
    private val refused = Answer(STATUS_LOGON_FAILURE)

    /** What [server] heard after negotiating. */
    private fun steps(server: FakeSmbServer) = server.events.filterNot { it.startsWith("negotiate") }

    private fun negotiations(server: FakeSmbServer) = server.events.filter { it.startsWith("negotiate") }

    private fun failure(block: () -> Unit): RemoteException = assertThrows(RemoteException::class.java) { block() }

    @Test(timeout = Waits.LIVENESS_MS)
    fun smbjCannotUseAnAnonymousSmb3SessionLeftUnflagged() {
        fun anonymously(dialects: List<Int>, answer: Answer): Throwable? = FakeSmbServer(dialects, sessions = { answer }).use { server ->
            val client = SMBClient(SmbFs.config(Remotes.DEFAULT_ANSWER_MS))
            try {
                val c = client.connect("127.0.0.1", server.port)
                try {
                    runCatching { c.authenticate(AuthenticationContext.anonymous()).connectShare("books") }.exceptionOrNull()
                } finally {
                    c.close(true)
                }
            } finally {
                client.close()
            }
        }
        // SMBJ derives SMB 3 keys from the session key, which an anonymous sign-in has none of.
        assertTrue(anonymously(listOf(SMB_3_1_1), unflagged) is NullPointerException)
        assertTrue(anonymously(listOf(SMB_3_0_2), unflagged) is NullPointerException)
        // Over SMB 2 no keys are derived; flagged anonymous, SMBJ derives none either.
        assertNull(anonymously(listOf(SMB_2_1), unflagged))
        assertNull(anonymously(listOf(SMB_3_1_1), Answer(flags = FLAG_ANONYMOUS)))
    }

    /** A share taking encrypted requests only denies access as any other: tried once more encrypting, never after a wrong password. */
    @Test(timeout = Waits.LIVENESS_MS)
    fun aUserDeniedAccessIsTriedOnceMoreEncrypting() {
        for ((server, offers) in listOf(
            FakeSmbServer(listOf(SMB_3_1_1), sessions = { Answer() }, trees = { false }) to listOf(false, true),
            FakeSmbServer(listOf(SMB_3_0_2), sessions = { Answer(STATUS_ACCESS_DENIED) }) to listOf(false, true),
            FakeSmbServer(listOf(SMB_3_1_1), sessions = { Answer(STATUS_LOGON_FAILURE) }) to listOf(false),
            FakeSmbServer(listOf(SMB_2_1), sessions = { Answer() }, trees = { false }) to listOf(false)
        )) server.use {
            val fs = SmbFs(share(server.port, "user", "secret"))
            repeat(2) {
                val e = failure { fs.stat("probe") }
                assertEquals(RemoteException.Reason.DENIED, e.reason)
                assertTrue(e.lasting)
            }
            assertEquals(offers, server.encrypts)
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aShareAlwaysEncryptedSendsNothingReadableOnceSignedIn() {
        FakeSmbServer(listOf(SMB_3_0_2), sessions = { Answer() }, canEncrypt = true).use { server ->
            val fs = SmbFs(share(server.port, "reader7", "secret").copy(encrypt = true))
            // The fake reads nothing encrypted and hangs up.
            assertEquals(RemoteException.Reason.UNREACHABLE, failure { fs.stat("probe") }.reason)
            assertEquals(listOf("session reader7 -> flags 0", "encrypted"), steps(server))
            fs.close()
        }
        // Off, the same server is asked in the clear.
        FakeSmbServer(listOf(SMB_3_0_2), sessions = { Answer() }, canEncrypt = true).use { server ->
            val fs = SmbFs(share(server.port, "reader7", "secret"))
            assertNull(fs.stat("probe"))
            assertEquals(listOf("session reader7 -> flags 0", "tree books as reader7 -> connected", "create"), steps(server))
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aShareAlwaysEncryptedRefusesAServerThatCannot() {
        for (dialect in listOf(SMB_3_1_1, SMB_3_0_2, SMB_2_1)) {
            FakeSmbServer(listOf(dialect), sessions = { Answer() }).use { server ->
                val fs = SmbFs(share(server.port, "reader7", "secret").copy(encrypt = true))
                repeat(2) {
                    val e = failure { fs.stat("probe") }
                    assertEquals(RemoteException.Reason.NO_ENCRYPTION, e.reason)
                    assertTrue(e.lasting)
                }
                assertEquals("not even signed in to", emptyList<String>(), steps(server))
                assertEquals(1, server.connections.get())
                fs.close()
            }
        }
        // A user name the server does not know and takes as a guest has no key: the name is said to be wrong, not the server.
        FakeSmbServer(listOf(SMB_3_0_2), sessions = { Answer(flags = FLAG_GUEST) }, canEncrypt = true).use { server ->
            val fs = SmbFs(share(server.port, "reader7", "secret").copy(encrypt = true))
            val e = failure { fs.stat("probe") }
            assertEquals(RemoteException.Reason.DENIED to true, e.reason to e.lasting)
            assertFalse(steps(server).any { it.startsWith("tree") })
            fs.close()
        }
        // Nor has no user.
        FakeSmbServer(listOf(SMB_3_0_2), sessions = { Answer() }, canEncrypt = true).use { server ->
            val fs = SmbFs(share(server.port).copy(encrypt = true))
            assertEquals(RemoteException.Reason.NO_ENCRYPTION, failure { fs.stat("probe") }.reason)
            assertEquals(0, server.connections.get())
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aShareAlwaysEncryptedThatDeniesAccessIsNotTriedAgain() {
        FakeSmbServer(listOf(SMB_3_0_2), sessions = { Answer(STATUS_ACCESS_DENIED) }, canEncrypt = true).use { server ->
            val fs = SmbFs(share(server.port, "reader7", "secret").copy(encrypt = true))
            assertEquals(RemoteException.Reason.DENIED, failure { fs.stat("probe") }.reason)
            assertEquals(listOf(true), server.encrypts)
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aGuestRefusedAfterAnotherFailureIsNoRefusedUser() {
        FakeSmbServer(listOf(SMB_3_1_1), sessions = samba(Answer(STATUS_INSUFF_SERVER_RESOURCES), refused)).use { server ->
            val fs = SmbFs(share(server.port))
            assertEquals(RemoteException.Reason.NO_GUEST, failure { fs.stat("probe") }.reason)
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aBlankUserReachesASambaGuestShareOverSmb3AsAGuest() {
        for (dialect in listOf(SMB_3_1_1, SMB_3_0_2)) {
            FakeSmbServer(listOf(dialect), sessions = samba(unflagged, asGuest)).use { server ->
                val fs = SmbFs(share(server.port))
                assertNull(fs.stat("probe"))
                assertEquals(
                    listOf("session anonymous -> flags 0", "session Guest -> flags 1", "tree books as Guest -> connected", "create"),
                    steps(server)
                )
                assertEquals(1, server.connections.get())
                fs.close()
            }
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aBlankUserReachesAGuestOkShareAnonymouslyOverSmb2WhenGuestsAreRefused() {
        // Samba's default "map to guest = Never": the user "Guest" is refused, anonymous users reach guest-ok shares.
        FakeSmbServer(listOf(SMB_3_1_1, SMB_2_1, SMB_2_0_2), sessions = samba(unflagged, refused)).use { server ->
            val fs = SmbFs(share(server.port))
            try {
                assertNull(fs.stat("probe"))
                assertEquals(
                    listOf(
                        "session anonymous -> flags 0", "session Guest -> refused",
                        "session anonymous -> flags 0", "tree books as anonymous -> connected", "create"
                    ),
                    steps(server)
                )
                assertEquals(listOf("0202,0210 -> 0210"), negotiations(server).drop(1).map { it.substringAfter("negotiate ") })
                // A new connection goes straight to SMB 2.
                Remotes.answerMs = Remotes.DEFAULT_ANSWER_MS + 1
                assertNull(fs.stat("probe"))
                assertEquals(3, server.connections.get())
                assertEquals("0202,0210 -> 0210", negotiations(server).last().substringAfter("negotiate "))
                assertEquals(listOf("session anonymous -> flags 0", "tree books as anonymous -> connected", "create"), steps(server).takeLast(3))
            } finally {
                Remotes.answerMs = Remotes.DEFAULT_ANSWER_MS
                fs.close()
            }
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aBlankUserReachesAShareRequiringSigningAnonymouslyOverSmb2() {
        // "server signing = mandatory": Samba takes anonymous sessions unsigned but leaves them unflagged; SMBJ refuses guests.
        for ((guest, guestEvent) in listOf(refused to "session Guest -> refused", asGuest to "session Guest -> flags 1")) {
            FakeSmbServer(listOf(SMB_3_1_1, SMB_2_1), sessions = samba(unflagged, guest), securityMode = 3).use { server ->
                val fs = SmbFs(share(server.port))
                assertNull(fs.stat("probe"))
                assertEquals(
                    listOf("session anonymous -> flags 0", guestEvent, "session anonymous -> flags 0", "tree books as anonymous -> connected", "create"),
                    steps(server)
                )
                fs.close()
            }
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aLinkFailingOverSmb2IsNoRefusal() {
        val drop = java.util.concurrent.atomic.AtomicBoolean()
        val sessions = { user: String -> if (user == "" && drop.getAndSet(false)) Answer(FakeSmbServer.DROP) else samba(unflagged, refused)(user) }
        FakeSmbServer(listOf(SMB_3_1_1, SMB_2_1), sessions = sessions).use { server ->
            var now = 0L
            val fs = SmbFs(share(server.port), clock = { now })
            try {
                assertNull(fs.stat("probe"))
                assertEquals(2, server.connections.get())
                drop.set(true)
                Remotes.answerMs = Remotes.DEFAULT_ANSWER_MS + 1
                assertEquals(RemoteException.Reason.UNREACHABLE, failure { fs.stat("probe") }.reason)
                assertEquals(3, server.connections.get())
                now += Remotes.QUIET_MS
                assertNull(fs.stat("probe"))
                // Asked again after a while without a retry, it goes straight to SMB 2.
                assertEquals(4, server.connections.get())
                assertEquals("0202,0210 -> 0210", negotiations(server).last().substringAfter("negotiate "))
            } finally {
                Remotes.answerMs = Remotes.DEFAULT_ANSWER_MS
                fs.close()
            }
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aHostThatStoppedSpeakingSmb2IsReachedOverSmb3OnceRetried() {
        val stopped = java.util.concurrent.atomic.AtomicBoolean()
        lateinit var server: FakeSmbServer
        val sessions = { user: String ->
            if (!stopped.get()) samba(unflagged, refused)(user)
            else if (negotiations(server).last().startsWith("negotiate 0202,0210 ")) Answer(FakeSmbServer.DROP)
            else samba(refused, asGuest)(user)
        }
        server = FakeSmbServer(listOf(SMB_3_1_1, SMB_2_1), sessions = sessions)
        server.use {
            val fs = SmbFs(share(server.port))
            try {
                assertNull(fs.stat("probe"))
                stopped.set(true)
                Remotes.answerMs = Remotes.DEFAULT_ANSWER_MS + 1
                assertEquals(RemoteException.Reason.UNREACHABLE, failure { fs.stat("probe") }.reason)
                fs.retry()
                assertNull(fs.stat("probe"))
                assertTrue(negotiations(server).last(), negotiations(server).last().endsWith("-> 0311"))
            } finally {
                Remotes.answerMs = Remotes.DEFAULT_ANSWER_MS
                fs.close()
            }
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aHostThatLetsNoGuestInSaysSoUntilRetried() {
        FakeSmbServer(listOf(SMB_3_1_1, SMB_2_1), sessions = samba(refused, refused)).use { server ->
            val fs = SmbFs(share(server.port))
            val e = failure { fs.stat("probe") }
            assertEquals(RemoteException.Reason.NO_GUEST, e.reason)
            assertTrue(e.lasting)
            assertFalse(e.message!!, "127.0.0.1" in e.message!!)
            // Refused anonymous sign-in is not tried over SMB 2.
            assertEquals(1, server.connections.get())
            assertEquals(RemoteException.Reason.NO_GUEST, failure { fs.stat("probe") }.reason)
            assertEquals(1, server.connections.get())
            fs.retry()
            failure { fs.stat("probe") }
            assertEquals(2, server.connections.get())
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aShareGuestsCannotOpenSaysSo() {
        // A guest session, but the share is not guest-ok: tried anonymously over SMB 2 too, then refused.
        FakeSmbServer(listOf(SMB_3_1_1, SMB_2_1), sessions = samba(unflagged, asGuest), trees = { false }).use { server ->
            val fs = SmbFs(share(server.port))
            assertEquals(RemoteException.Reason.NO_GUEST, failure { fs.stat("probe") }.reason)
            assertEquals(2, server.connections.get())
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun anSmb3OnlyHostRefusingGuestsSaysSo() {
        FakeSmbServer(listOf(SMB_3_1_1), sessions = samba(unflagged, refused)).use { server ->
            val fs = SmbFs(share(server.port))
            assertEquals(RemoteException.Reason.NO_GUEST, failure { fs.stat("probe") }.reason)
            assertEquals("0202,0210 -> none", negotiations(server).last().substringAfter("negotiate "))
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aMissingShareIsSaidFirst() {
        FakeSmbServer(listOf(SMB_3_1_1, SMB_2_1), share = "comics", sessions = samba(unflagged, asGuest)).use { server ->
            val fs = SmbFs(share(server.port))
            assertEquals(RemoteException.Reason.NO_SHARE, failure { fs.stat("probe") }.reason)
            assertEquals(1, server.connections.get())
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aFlaggedAnonymousSessionIsUsedAsItIs() {
        FakeSmbServer(listOf(SMB_3_1_1), sessions = samba(Answer(flags = FLAG_ANONYMOUS), asGuest)).use { server ->
            val fs = SmbFs(share(server.port))
            assertNull(fs.stat("probe"))
            assertEquals(listOf("session anonymous -> flags 2", "tree books as anonymous -> connected", "create"), steps(server))
            fs.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aUserSignsInOverSmb3OrIsTurnedDownWithoutNamingThemOrTheHost() {
        val users = { user: String -> if (user == "reader7") Answer() else Answer(STATUS_LOGON_FAILURE) }
        FakeSmbServer(listOf(SMB_3_1_1), sessions = users).use { server ->
            val fs = SmbFs(share(server.port, user = "reader7", password = "secret"))
            assertNull(fs.stat("probe"))
            assertEquals(listOf("session reader7 -> flags 0", "tree books as reader7 -> connected", "create"), steps(server))
            fs.close()
            val wrong = SmbFs(share(server.port, user = "reader8", password = "secret"))
            val e = failure { wrong.stat("probe") }
            assertEquals(RemoteException.Reason.DENIED, e.reason)
            assertTrue(e.lasting)
            for (secret in listOf("reader8", "127.0.0.1")) assertFalse(e.message!!, secret in e.message!!)
            wrong.close()
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aLinkDroppedWhileSigningInIsNotReachableNotRefused() {
        FakeSmbServer(listOf(SMB_3_1_1), sessions = { Answer(FakeSmbServer.DROP) }).use { server ->
            val fs = SmbFs(share(server.port))
            val e = failure { fs.stat("probe") }
            assertEquals(RemoteException.Reason.UNREACHABLE, e.reason)
            assertFalse(e.lasting)
            assertEquals(1, server.connections.get())
            fs.close()
        }
    }

    @Test
    fun eachFailedWayIsSortedByWhatItSaysOfTheHost() {
        fun api(status: NtStatus) = SMBApiException(status.value, SMB2MessageCommandCode.SMB2_SESSION_SETUP, null)
        for (keyless in listOf(false, true)) {
            fun refusal(e: Exception) = SmbFs.refusalOf(e, keyless)
            assertEquals(Refusal.REFUSED, refusal(api(NtStatus.STATUS_LOGON_FAILURE)))
            assertEquals(Refusal.REFUSED, refusal(api(NtStatus.STATUS_ACCESS_DENIED)))
            assertEquals(Refusal.NO_SHARE, refusal(api(NtStatus.STATUS_BAD_NETWORK_NAME)))
            assertEquals(Refusal.OTHER, refusal(api(NtStatus.STATUS_INSUFF_SERVER_RESOURCES)))
            assertEquals(Refusal.NO_SHARE, refusal(RemoteException(RemoteException.Reason.NO_SHARE)))
            // A guest where the host requires signing is a session SMBJ cannot use.
            assertEquals(Refusal.UNUSABLE, refusal(SMB2GuestSigningRequiredException()))
            // Any other fault of the client is no refusal.
            assertEquals(Refusal.OTHER, refusal(IllegalStateException("host nas.example")))
            assertEquals(Refusal.OTHER, refusal(java.security.GeneralSecurityException()))
            // The link failing ends signing in.
            assertNull(refusal(com.hierynomus.smbj.common.SMBRuntimeException(TransportException("reset"))))
            assertNull(refusal(com.hierynomus.smbj.common.SMBRuntimeException(TimeoutException())))
            assertNull(refusal(IOException("closed")))
        }
        // An unflagged anonymous SMB 3 session SMBJ cannot derive keys for; with a user, over SMB 2 or later on, the same fault is no refusal.
        assertEquals(Refusal.UNUSABLE, SmbFs.refusalOf(NullPointerException(), keyless = true))
        assertEquals(Refusal.OTHER, SmbFs.refusalOf(NullPointerException(), keyless = false))
        assertEquals("STATUS_LOGON_FAILURE", SmbFs.causeName(api(NtStatus.STATUS_LOGON_FAILURE)))
        assertEquals("NullPointerException", SmbFs.causeName(NullPointerException("host nas.example")))
    }

    @Test
    fun aFailureToConnectIsLoggedByReasonAndCausesWithoutTheHost() {
        val link = com.hierynomus.smbj.common.SMBRuntimeException(TransportException(java.net.ConnectException("refused: nas.example:445")))
        val line = SmbFs.failureLine(RemoteException(RemoteException.Reason.UNREACHABLE, link.message, link))
        assertEquals("UNREACHABLE: SMBRuntimeException < TransportException < ConnectException", line)
        val api = SMBApiException(NtStatus.STATUS_INSUFF_SERVER_RESOURCES.value, SMB2MessageCommandCode.SMB2_SESSION_SETUP, null)
        assertEquals("FAILED: IOException < STATUS_INSUFF_SERVER_RESOURCES", SmbFs.failureLine(IOException("for nas.example", api)))
        assertEquals("NO_GUEST", SmbFs.failureLine(RemoteException(RemoteException.Reason.NO_GUEST, "Sign-in failed over SMB_3_1_1")))
    }

    @Test
    fun whatSigningInDoesOnceEveryWayFailed() {
        val (refused, unusable, missing, other) = listOf(Refusal.REFUSED, Refusal.UNUSABLE, Refusal.NO_SHARE, Refusal.OTHER)
        // Without a user: anonymous first, then guest.
        assertEquals(Then.ANONYMOUS_OVER_SMB2, SmbFs.afterRefusals(named = false, smb3 = true, listOf(unusable, refused)))
        assertEquals(Then.ANONYMOUS_OVER_SMB2, SmbFs.afterRefusals(named = false, smb3 = true, listOf(unusable, unusable)))
        assertEquals(Then.ANONYMOUS_OVER_SMB2, SmbFs.afterRefusals(named = false, smb3 = true, listOf(unusable, other)))
        assertEquals(Then.NO_GUEST, SmbFs.afterRefusals(named = false, smb3 = false, listOf(unusable, refused)))
        assertEquals(Then.NO_GUEST, SmbFs.afterRefusals(named = false, smb3 = true, listOf(refused, refused)))
        assertEquals(Then.NO_GUEST, SmbFs.afterRefusals(named = false, smb3 = true, listOf(refused, unusable)))
        assertEquals(Then.NO_SHARE, SmbFs.afterRefusals(named = false, smb3 = true, listOf(unusable, missing)))
        assertEquals(Then.LAST_FAILURE, SmbFs.afterRefusals(named = false, smb3 = true, listOf(refused, other)))
        for (smb3 in listOf(true, false)) assertEquals(Then.NO_GUEST, SmbFs.afterRefusals(named = false, smb3 = smb3, listOf(other, refused)))
        assertEquals(Then.LAST_FAILURE, SmbFs.afterRefusals(named = false, smb3 = false, listOf(other)))
        // SMB 2's one anonymous way.
        assertEquals(Then.NO_GUEST, SmbFs.afterRefusals(named = false, smb3 = false, listOf(refused)))
        // With a user.
        assertEquals(Then.DENIED, SmbFs.afterRefusals(named = true, smb3 = true, listOf(refused)))
        assertEquals(Then.DENIED, SmbFs.afterRefusals(named = true, smb3 = true, listOf(unusable)))
        assertEquals(Then.NO_SHARE, SmbFs.afterRefusals(named = true, smb3 = true, listOf(missing)))
        assertEquals(Then.LAST_FAILURE, SmbFs.afterRefusals(named = true, smb3 = true, listOf(other)))
    }

    @Test
    fun aRefusedGuestIsSaidAsSuch() {
        val e = RemoteException(RemoteException.Reason.NO_GUEST)
        assertEquals(R.string.share_no_guest, LocationSheet.failureText(e))
        assertEquals(R.string.share_no_guest_named, LocationSheet.failureTextNamed(e))
    }

    @Test
    fun aShareWithoutAUserNameNeverSaysOneWasTurnedDown() {
        val denied = RemoteException(RemoteException.Reason.DENIED)
        val dav = Share("s2", "Share B", DavUrl(true, "nas.local", 443, "dav"), "", "")
        for (guest in listOf(share(445), share(445, "WORKGROUP\\"), dav)) {
            assertEquals(R.string.share_no_guest, LocationSheet.failureText(denied, guest))
            assertEquals(R.string.share_no_guest_named, LocationSheet.failureTextNamed(denied, guest))
        }
        for (user in listOf(share(445, "reader7"), dav.copy(user = "reader7"))) {
            assertEquals(R.string.share_denied, LocationSheet.failureText(denied, user))
            assertEquals(R.string.share_denied_named, LocationSheet.failureTextNamed(denied, user))
        }
        val lost = Share("s3", "Books", OpdsAddress(true, "books.example", 443, null), "", "")
        assertEquals(R.string.catalog_address_lost_named, LocationSheet.failureTextNamed(RemoteException(RemoteException.Reason.DENIED, lasting = true), lost))
    }

    @Test
    fun aServerThatCannotEncryptIsSaidAsSuch() {
        val e = RemoteException(RemoteException.Reason.NO_ENCRYPTION)
        assertEquals(R.string.share_no_encryption, LocationSheet.failureText(e, share(445, "reader7")))
        assertEquals(R.string.share_no_encryption_named, LocationSheet.failureTextNamed(e, share(445, "reader7")))
    }
}
