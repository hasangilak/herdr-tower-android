package dev.herdertower.phone.data

import dev.herdertower.phone.api.WaitingAnswer
import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Fingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import dev.herdertower.phone.api.DecisionsApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The session against a fake tower over pinned HTTPS: the one event stream
 * (kept open, reconnected, stopped for good), the tower-wide mute and
 * unpairing. Real time, short waits: the stream's own backoff is 1 s.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TowerSessionTest {
    private lateinit var server: MockWebServer
    private val cert = HeldCertificate.Builder().commonName("herder-tower").ecdsa256().build()
    private val fp = Fingerprint.of(cert.certificate)
    private val sessions = mutableListOf<TowerSession>()

    /** When each `/v1/events` request came, and how it was answered. */
    private val streams = CopyOnWriteArrayList<Long>()
    private val muteBodies = CopyOnWriteArrayList<String>()
    /** Every other request: method, path and the token it carried. */
    private val others = CopyOnWriteArrayList<Triple<String, String, String?>>()
    /** PR calls (method, path, body) and how they're answered (a tower without PRs by default). */
    private val prCalls = CopyOnWriteArrayList<String>()
    private var prAnswer: (RecordedRequest) -> MockResponse = { json("""{"error": {"code": "not_found", "message": "no"}}""", 404) }
    /** Every call but the stream's: "METHOD /v1/path?query body". */
    private val calls = CopyOnWriteArrayList<String>()
    /** Answers a call itself (the Quiet Tower's, a question's), or null to leave it to the rest. */
    private var extra: (RecordedRequest) -> MockResponse? = { null }
    private val notFound get() = json("""{"error": {"code": "not_found", "message": "no"}}""", 404)
    /** How the n-th stream request (0-based) is answered; the last one repeats. */
    private var answers: List<() -> MockResponse> = listOf({ stream(hello(), state(muted = false)) })

    @Before fun setUp() {
        server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if (path != "/v1/events") {
                    val body = request.body?.utf8().orEmpty()
                    calls += (request.method + " " + path + (request.url.encodedQuery?.let { "?$it" } ?: "") + " " + body).trim()
                    extra(request)?.let { return it }
                }
                return when {
                    path == "/v1/events" -> {
                        val n = streams.size
                        streams += System.currentTimeMillis()
                        answers[minOf(n, answers.lastIndex)]()
                    }
                    path == "/v1/mute" -> {
                        val body = request.body?.utf8().orEmpty()
                        muteBodies += body
                        json(if ("true" in body) """{"muted": true}""" else """{"muted": false}""")
                    }
                    path == "/v1/chat" -> json("""{"error": {"code": "not_found", "message": "no"}}""", 404)
                    path.startsWith("/v1/prs") -> {
                        prCalls += request.method + " " + path + " " + request.body?.utf8().orEmpty()
                        prAnswer(request)
                    }
                    else -> {
                        others += Triple(request.method ?: "", path, request.headers["Authorization"])
                        json("{}")
                    }
                }
            }
        }
        server.start()
    }

    @After fun tearDown() {
        sessions.forEach { it.scope.cancel() }
        server.close()
    }

    companion object {
        // One main thread for the whole class: setting Main again while the last test's coroutines wind down throws.
        private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor { Thread(it, "test-main").apply { isDaemon = true } }.asCoroutineDispatcher()

        @JvmStatic @org.junit.BeforeClass fun setMain() = Dispatchers.setMain(main)

        @JvmStatic @org.junit.AfterClass fun resetMain() {
            Dispatchers.resetMain()
            main.close()
        }
    }

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    /** The stream's hello: a Quiet Tower's names its feature; [quiet] false is a tower from before it. */
    private fun hello(quiet: Boolean = true) = "event: hello\ndata: {\"api\":1,\"device\":\"d_test\",\"voice\":true${if (quiet) ",\"features\":[\"quiet\"]" else ""}}\n\n"
    private fun state(muted: Boolean) = "event: state\ndata: {\"phase\":\"idle\",\"muted\":$muted}\n\n"

    /**
     * An event stream: [events] at once, then pings dripped slowly, so it
     * stays open for the test (a stream that ends would be reconnected).
     * [later] comes after about [laterMs].
     */
    private fun stream(vararg events: String, later: String = "", laterMs: Int = 0): MockResponse {
        val ping = ": ping\n\n"
        val bytesPerSecond = 2000
        val pad = ping.repeat(laterMs * bytesPerSecond / 1000 / ping.length)
        val tail = ping.repeat(20 * bytesPerSecond / ping.length) // ~20 s more of pings
        return MockResponse.Builder()
            .addHeader("Content-Type", "text/event-stream")
            .body(events.joinToString("") + pad + later + tail)
            .throttleBody(bytesPerSecond / 20L, 50, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun session(voice: Boolean = false, giveUpMs: Long = TowerSession.GIVE_UP_MS, giveUpTries: Int = TowerSession.GIVE_UP_TRIES, settings: Settings? = null, timing: StreamTiming = StreamTiming()): TowerSession {
        val creds = Credentials(server.hostName, server.port, fp, "htk_test", "d_test", "test phone")
        val s = TowerSession(
            FakeContext(), FakeStore(creds), settings ?: Settings(FakeContext()).also { it.voice = voice; it.towerName = "Test Mac" },
            giveUpMs = giveUpMs, giveUpTries = giveUpTries, timing = timing,
        )
        sessions += s
        // (It follows the lists from its first reading on: read late, it is empty whatever happened.)
        assertTrue(s.unsent.value.isEmpty())
        return s
    }

    /** As the app calls it: everything that changes the queue is on the main thread, where the lists are taken over too. */
    private suspend fun <T> onMain(block: suspend () -> T): T = withContext(Dispatchers.Main) { block() }

    private fun until(timeoutMs: Long = 5_000, what: String = "condition", check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!check()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    @Test fun theVoiceStreamStaysOpenWhenTheAppComesAndGoes() {
        val s = session(voice = true)
        until(what = "live") { s.link.value == Link.Live(true) }
        // On screen, off, on again, and a reply being waited for: none of it reopens the voice stream.
        s.setForeground(true)
        s.setForeground(false)
        s.setForeground(true)
        s.linger()
        s.setForeground(false)
        Thread.sleep(1_500)
        assertEquals("one stream for all of it", 1, streams.size)
        assertEquals(Link.Live(true), s.link.value)
    }

    /** A stream that opens, pings for about a second, and ends (the tower closed it). */
    private fun shortStream(): MockResponse = MockResponse.Builder()
        .addHeader("Content-Type", "text/event-stream")
        .body(hello() + state(muted = false) + ": ping\n\n".repeat(200))
        .throttleBody(100, 50, TimeUnit.MILLISECONDS)
        .build()

    /** Every state the link goes through from now on (a quiet open is brief: polling could miss it). */
    private fun watch(s: TowerSession): CopyOnWriteArrayList<Link> {
        val seen = CopyOnWriteArrayList<Link>()
        s.scope.launch { s.link.collect { seen += it } }
        return seen
    }

    /** What the user would see as "not connected": anything but live (and the calm idle while away). */
    private fun notLive(seen: List<Link>) = seen.filter { it !is Link.Live && it != Link.Idle }

    /** Switching to another app and back: the same stream, never dropped, never a reconnect. */
    @Test fun thePanelFeedStaysOpenWhenTheAppGoesToTheBackgroundForAWhile() {
        val s = session(voice = false, timing = StreamTiming(keepMs = 5_000))
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        val seen = watch(s)
        s.setForeground(false)
        Thread.sleep(1_500)
        assertEquals("still open in the background", Link.Live(false), s.link.value)
        s.setForeground(true)
        Thread.sleep(TowerSession.RESUME_CHECK_MS + 300)
        assertEquals("one stream for all of it", 1, streams.size)
        assertEquals(Link.Live(false), s.link.value)
        assertEquals("never anything but live: $seen", emptyList<Link>(), seen.filter { it != Link.Live(false) })
    }

    /** Away longer than the keep: it closes, and coming back opens it again with the app live throughout (no "not connected"). */
    @Test fun afterTheKeepThePanelFeedClosesAndOpensAgainQuietly() {
        val s = session(voice = false, timing = StreamTiming(keepMs = 300))
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        s.setForeground(false)
        until(what = "idle after the keep") { s.link.value == Link.Idle }
        val seen = watch(s)
        s.setForeground(true)
        until(what = "live again") { streams.size == 2 && s.link.value == Link.Live(false) }
        assertEquals("live at once, while it opens: $seen", Link.Live(false, resuming = true), seen.first { it != Link.Idle })
        assertEquals("no connecting or retrying shown: $seen", emptyList<Link>(), notLive(seen))
    }

    /**
     * The kept stream dropped while the app was away (the tower closed it,
     * the network went): no retrying off screen, and none of it shows; the
     * app coming back opens it again quietly.
     */
    @Test fun aKeptStreamThatDropsInTheBackgroundWaitsForTheAppQuietly() {
        answers = listOf(
            { shortStream() },
            { stream(hello(), state(muted = false)) },
        )
        val s = session(voice = false, timing = StreamTiming(keepMs = 30_000))
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        s.setForeground(false)
        // The first stream ends about a second in: off screen, nothing tries again.
        until(what = "idle once dropped") { s.link.value == Link.Idle }
        Thread.sleep(2_500)
        assertEquals("no retry off screen", 1, streams.size)
        val seen = watch(s)
        s.setForeground(true)
        until(what = "live again") { streams.size == 2 && s.link.value == Link.Live(false) }
        assertEquals(Link.Live(false, resuming = true), seen.first { it != Link.Idle })
        assertEquals("no connecting or retrying shown: $seen", emptyList<Link>(), notLive(seen))
    }

    /** Held by the connection service: the feed stays open off screen long past the keep, the same stream throughout. */
    @Test fun theConnectionServiceHoldsTheFeedOpenOffScreen() {
        val s = session(voice = false, timing = StreamTiming(keepMs = 300))
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        s.setHeld(true)
        s.setForeground(false)
        Thread.sleep(1_500)
        assertEquals("still open well past the keep", Link.Live(false), s.link.value)
        assertEquals(1, streams.size)
        // The service stops (turned off) with the app away: past the keep, the feed closes.
        s.setHeld(false)
        until(what = "idle once the service stopped") { s.link.value == Link.Idle }
    }

    /** Held off screen, a dropped stream opens again there (no waiting for the app), quietly. */
    @Test fun aHeldStreamThatDropsOffScreenOpensAgainThere() {
        answers = listOf({ shortStream() }, { stream(hello(), state(muted = false)) })
        val s = session(voice = false, timing = StreamTiming(keepMs = 300, minLiveMs = 300))
        s.setHeld(true)
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        s.setForeground(false)
        val seen = watch(s)
        until(what = "the second stream, off screen") { streams.size == 2 }
        until(what = "live again") { s.link.value == Link.Live(false) }
        assertTrue("never idle: $seen", Link.Idle !in seen)
        assertEquals("no connecting or retrying shown: $seen", emptyList<Link>(), notLive(seen))
    }

    /** On screen, a stream that was live a while and drops opens again at once: no backoff, no retry card. */
    @Test fun aLiveStreamThatDropsOpensAgainAtOnce() {
        answers = listOf(
            { shortStream() },
            { stream(hello(), state(muted = false)) },
        )
        val s = session(voice = false, timing = StreamTiming(minLiveMs = 300))
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        val seen = watch(s)
        until(what = "the second stream") { streams.size == 2 }
        val gap = streams[1] - streams[0]
        until(what = "live again") { s.link.value == Link.Live(false) }
        assertTrue("reopened without the backoff ($gap ms after the first opened, which lasted about 1 s)", gap < 1_800)
        assertTrue("live while it reopened: $seen", Link.Live(false, resuming = true) in seen)
        assertEquals("no connecting or retrying shown: $seen", emptyList<Link>(), notLive(seen))
    }

    /**
     * Back on screen with the kept stream silent (the phone asleep or Doze
     * cut it, the tower gone from the other end): it is replaced at once,
     * not after its read timeout, and the app stays live meanwhile.
     */
    @Test fun aSilentKeptStreamIsReplacedOnComingBack() {
        val first = hello() + state(muted = false)
        answers = listOf(
            // Hello and the state, then nothing at all (no pings) for long after.
            { MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(first + ": ping\n\n").throttleBody(first.length.toLong(), 30, TimeUnit.SECONDS).build() },
            { stream(hello(), state(muted = false)) },
        )
        val s = session(voice = false, timing = StreamTiming(keepMs = 30_000, staleMs = 800))
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        s.setForeground(false)
        Thread.sleep(500)
        val seen = watch(s)
        s.setForeground(true)
        val back = System.currentTimeMillis()
        until(what = "a new stream") { streams.size == 2 }
        until(what = "live on it") { s.link.value == Link.Live(false) }
        assertTrue("replaced soon after coming back (${streams[1] - back} ms)", streams[1] - back < TowerSession.RESUME_CHECK_MS + 1_000)
        assertEquals("live throughout: $seen", emptyList<Link>(), seen.filter { it !is Link.Live })
    }

    @Test fun aRetryAskedForDuringAnAttemptIsKept() {
        // The first attempt takes a while and fails; Retry is tapped while it's still on its way.
        answers = listOf(
            { MockResponse.Builder().headersDelay(800, TimeUnit.MILLISECONDS).code(503).body("{}").build() },
            { stream(hello(), state(muted = false)) },
        )
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "first attempt") { streams.size == 1 }
        Thread.sleep(200)
        assertTrue(s.link.value is Link.Connecting)
        s.reconnect()
        until(what = "the failure") { s.link.value is Link.Retrying || streams.size >= 2 }
        val failedAt = System.currentTimeMillis()
        until(what = "second attempt") { streams.size == 2 }
        // Without the kept tap it would wait out the 1 s backoff.
        assertTrue("retried after ${System.currentTimeMillis() - failedAt} ms", System.currentTimeMillis() - failedAt < 600)
        until(what = "live") { s.link.value == Link.Live(false) }
    }

    @Test fun whileRetryingTheCardKeepsTheReason() {
        answers = listOf({ json("""{"error": {"code": "busy", "message": "The tower is busy."}}""", 503) })
        val s = session(voice = false)
        // Every state the link goes through (an attempt in flight is brief: polling could miss it).
        val seen = CopyOnWriteArrayList<Link>()
        s.scope.launch { s.link.collect { seen += it } }
        s.setForeground(true)
        until(what = "two failures") { streams.size >= 2 && seen.count { it is Link.Retrying } >= 2 }
        val afterFirst = seen.dropWhile { it !is Link.Retrying }
        assertEquals("The tower is busy.", (afterFirst.first() as Link.Retrying).reason)
        // The next attempt is in flight: it still carries why the last one failed, so the card stays.
        val retry = afterFirst.first { it is Link.Connecting } as Link.Connecting
        assertEquals("The tower is busy.", retry.failing)
        // And the card shows for every state after the first failure: it never blinks out.
        assertTrue(afterFirst.all { dev.herdertower.phone.ui.LinkModel.connectionNotice(it) != null })
    }

    /**
     * The Mac off: after the window the phone stops trying and says so (no
     * countdown); no further attempt follows until Connect (or the app
     * opening), which tries for another window and connects once it answers.
     */
    @Test fun anUnreachableTowerIsGivenUpOnAndTriedAgainOnlyWhenAsked() {
        var up = false
        answers = listOf({ if (up) stream(hello(), state(muted = false)) else json("""{"error": {"code": "busy", "message": "The tower is busy."}}""", 503) })
        val s = session(voice = true, giveUpMs = 2_000, giveUpTries = 2)
        s.setForeground(true)
        until(timeoutMs = 10_000, what = "giving up") { s.link.value is Link.Offline }
        assertTrue(s.offline.value)
        val tries = streams.size
        assertTrue("it tried more than once before giving up ($tries)", tries >= 2)
        assertEquals(dev.herdertower.phone.ui.NoticeAction.Connect, dev.herdertower.phone.ui.LinkModel.connectionNotice(s.link.value)?.action)
        // Nothing more while offline: the backoff would have tried at least twice in this time.
        Thread.sleep(6_000)
        assertEquals("no attempt while offline", tries, streams.size)
        assertTrue(s.link.value is Link.Offline)
        // Connect, with the Mac back: it tries at once and connects; offline is over.
        up = true
        s.reconnect()
        until(what = "live again") { s.link.value is Link.Live }
        assertFalse(s.offline.value)
    }

    /** Back on screen after giving up: it tries again by itself (and gives up again while the Mac stays off). */
    @Test fun theAppOpeningTriesAgainAfterGivingUp() {
        answers = listOf({ json("""{"error": {"code": "busy", "message": "The tower is busy."}}""", 503) })
        val s = session(voice = true, giveUpMs = 1_500, giveUpTries = 2)
        s.setForeground(true)
        until(timeoutMs = 10_000, what = "giving up") { s.link.value is Link.Offline }
        val tries = streams.size
        s.setForeground(false)
        Thread.sleep(1_500)
        assertEquals(tries, streams.size)
        s.setForeground(true)
        // Trying again: not offline any more (the voice service may start), until it gives up again.
        assertFalse(s.offline.value)
        until(what = "a fresh try") { streams.size > tries }
        until(timeoutMs = 10_000, what = "giving up again") { s.link.value is Link.Offline }
        assertTrue(s.offline.value)
    }

    /** The background check: two misses in a row and it stops until the app opens; an answer turns it back on. */
    @Test fun theBackgroundCheckStopsAfterTwoMisses() = runBlocking {
        server.close()
        val settings = Settings(FakeContext()).also { it.voice = false; it.towerName = "Test Mac" }
        val s = session(settings = settings)
        assertFalse(s.checkInBackground().contains("offline"))
        assertTrue(s.checkInBackground().contains("the Mac is offline"))
        assertTrue(s.offline.value)
        assertTrue(settings.offlineSince > 0)
        assertEquals("the Mac is offline: not trying", s.checkInBackground())
    }

    @Test fun aRefusedTokenStopsTheStreamUntilPairingAgain() {
        answers = listOf({ json("""{"error": {"code": "unauthorized", "message": "This phone isn't paired."}}""", 401) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "revoked") { s.link.value is Link.Revoked }
        s.reconnect()
        Thread.sleep(2_500)
        assertEquals("no retries with a refused token", 1, streams.size)
        assertTrue(s.link.value is Link.Revoked)
    }

    @Test fun theMuteFollowsTheTowerAndAStaleStateDoesntUndoIt() = runBlocking {
        // Muted on the Mac; a second state, sent before the phone's unmute was seen, comes a second later.
        answers = listOf({ stream(hello(), state(muted = true), later = state(muted = true), laterMs = 1_000) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "muted from the tower") { s.muted.value }
        assertTrue(s.player.silenced)
        assertTrue(s.setMuted(false).isSuccess)
        assertEquals("""{"muted":false}""", muteBodies.single())
        assertFalse(s.muted.value)
        assertFalse(s.player.silenced)
        Thread.sleep(1_800) // the stale state arrives in here
        assertFalse("a state sent before the unmute is ignored", s.muted.value)
    }

    @Test fun unpairingForgetsEverythingFromTheTower() = runBlocking {
        answers = listOf({ stream(hello(), state(muted = true)) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "muted from the tower") { s.muted.value && s.state.value != null }
        s.unpair(tellTower = false)
        until(what = "unpaired") { s.link.value == Link.Unpaired }
        assertNull(s.state.value)
        assertFalse(s.muted.value)
        assertFalse(s.player.silenced)
        assertNull(s.credentials.value)
        assertEquals("", s.towerName.value)
        assertTrue(s.questions.value.isEmpty())
    }

    @Test fun aQrOfTheSameTowerFromAnotherNetworkStillPairsThroughTheStoredAddress() = runBlocking {
        extra = { r -> if (r.url.encodedPath == "/v1/pair") json("""{"token": "htk_again", "device": {"id": "d_test", "name": "test phone"}, "fingerprint": "$fp", "api": 1, "repaired": true}""") else null }
        val s = session(voice = false)
        // The QR names the office address, where nothing answers now; the Mac has gone home, which the phone knows.
        val office = dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", 1)
        val r = s.pair(listOf(office), null, fp, "12345678", "test phone")
        assertTrue("${r.exceptionOrNull()}", r.isSuccess)
        assertEquals("htk_again", s.credentials.value?.token)
        assertEquals("the same device, re-paired in place", "d_test", s.credentials.value?.deviceId)
        val body = calls.first { it.startsWith("POST /v1/pair") }
        assertTrue(body, body.contains("\"install_id\""))
        // Both addresses kept: the office's (for when the Mac is back there) and the one that answered.
        assertEquals(setOf("127.0.0.1:1", "${server.hostName}:${server.port}"), s.credentials.value?.hosts?.map { it.id }?.toSet())
    }

    @Test fun pairingWithAnotherTowerRevokesTheOldToken() = runBlocking {
        // A second tower, with its own certificate.
        val otherCert = HeldCertificate.Builder().commonName("herder-tower").ecdsa256().build()
        val otherFp = Fingerprint.of(otherCert.certificate)
        val other = MockWebServer()
        other.useHttps(HandshakeCertificates.Builder().heldCertificate(otherCert).build().sslSocketFactory())
        other.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.url.encodedPath == "/v1/pair") json("""{"token": "htk_new", "device": {"id": "d_new", "name": "test phone"}, "fingerprint": "$otherFp", "api": 1}""")
                else json("{}")
        }
        other.start()
        try {
            val s = session(voice = false)
            val result = s.pair(dev.herdertower.phone.api.Endpoint(other.hostName, other.port, otherFp), "12345678", "test phone")
            assertTrue("${result.exceptionOrNull()?.let { it.javaClass.name + ": " + it.message + " @ " + it.stackTrace.take(4).joinToString(" < ") }}", result.isSuccess)
            assertEquals("htk_new", s.credentials.value?.token)
            // The first tower is told to forget this phone, with the old token.
            until(what = "the old token revoked") { others.any { it.first == "DELETE" && it.second == "/v1/device" } }
            assertEquals("Bearer htk_test", others.first { it.first == "DELETE" && it.second == "/v1/device" }.third)
        } finally {
            other.close()
        }
    }

    private fun pr(state: String = "open", checks: String = "pending", checked: Long, waiting: Boolean = true) =
        """{"key":"o/app#12","repo":"o/app","number":12,"title":"release: tickets","base":"main","head":"dev","state":"$state",""" +
            """"mergeable":"mergeable","checks":{"state":"$checks","failing":[],"pending":[],"passed":2,"total":2},"session":"t58","name":"mediaroom",""" +
            """"waiting":$waiting,"checked_ms":$checked,"merge":{"can":${state == "open"},"blocked":${if (state == "open") "null" else "\"It's merged already.\""},"needs_override":null,"warnings":[]}}"""

    @Test fun aPrChipChangesInPlaceFromTheStreamAndAStaleCopyDoesntUndoIt() {
        prAnswer = { json("""{"prs":[${pr(checked = 10)}]}""") }
        val events = "event: pr\ndata: {\"op\":\"update\",\"pr\":${pr(checks = "passing", checked = 20)}}\n\n" +
            "event: chat\ndata: {\"op\":\"update\",\"message\":{\"id\":\"h40\",\"at\":5,\"role\":\"pr\",\"kind\":\"pr\",\"text\":\"release: tickets\",\"pr\":${pr(state = "merged", checks = "passing", checked = 30, waiting = false)}}}\n\n" +
            // Sent before the merge was seen: an open copy with an older look must not bring the Merge button back.
            "event: pr\ndata: {\"op\":\"update\",\"pr\":${pr(checks = "passing", checked = 25)}}\n\n"
        answers = listOf({ stream(hello(), state(muted = false), later = events, laterMs = 800) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the list") { s.prs.value["o/app#12"]?.checks?.state == "pending" }
        assertTrue(s.prsSupported.value)
        assertTrue(s.prs.value.getValue("o/app#12").waiting)
        until(what = "merged from the chat update") { s.prs.value["o/app#12"]?.state == "merged" }
        Thread.sleep(300)
        val p = s.prs.value.getValue("o/app#12")
        assertEquals("merged", p.state)
        assertEquals(30L, p.checkedMs)
        assertEquals("one PR, changed in place", 1, s.prs.value.size)
        assertTrue(s.thread.value.single { it.id == "h40" }.pr != null)
    }

    @Test fun mergingConfirmsThenSendsTheTokenAndTheChipFollows() = runBlocking {
        prAnswer = { r ->
            when {
                r.url.encodedPath == "/v1/prs" -> json("""{"prs":[${pr(checked = 10)}]}""")
                r.url.encodedPath.endsWith("/confirm") -> json("""{"token":"tok1","expires_ms":99,"method":"squash","can":true,"blocked":null,"needs_override":null,"warnings":["It merges into main: that ships to production."],"pr":${pr(checks = "passing", checked = 15)}}""")
                r.url.encodedPath.endsWith("/merge") -> json("""{"merged":true,"pr":${pr(state = "merged", checks = "passing", checked = 16, waiting = false)}}""")
                else -> json("{}", 404)
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the list") { s.prs.value.isNotEmpty() }
        val ref = s.prs.value.getValue("o/app#12").ref!!
        val c = s.confirmMerge(ref).getOrThrow()
        assertEquals("tok1", c.token)
        assertEquals("the look updates the chip", "passing", s.prs.value.getValue("o/app#12").checks.state)
        val r = s.merge(ref, c.token).getOrThrow()
        assertTrue(r.merged)
        assertEquals("merged", s.prs.value.getValue("o/app#12").state)
        assertEquals(
            listOf("POST /v1/prs/o/app/12/confirm {}", "POST /v1/prs/o/app/12/merge {\"token\":\"tok1\"}"),
            prCalls.filter { it.startsWith("POST") },
        )
    }

    /** "Resolve conflicts": `{}` to the PR's resolve route; its copy here carries the fix at once ("Being fixed by …" on its chip and card). */
    @Test fun resolvingConflictsAsksItsSessionAndThePrSaysSo() = runBlocking {
        val conflicting = pr(checked = 10).replace(""""mergeable":"mergeable"""", """"mergeable":"conflicting"""")
        prAnswer = { r ->
            when {
                r.url.encodedPath == "/v1/prs" -> json("""{"prs":[$conflicting]}""")
                r.url.encodedPath.endsWith("/resolve") -> json("""{"asked":true,"line":"Being fixed by shop: resolving its conflicts with main.","fix":{"what":"conflicts","to":"t58","to_name":"shop","asked_ms":20,"tries":1,"back":null},"pr":$conflicting}""")
                else -> json("{}", 404)
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the list") { s.prs.value.isNotEmpty() }
        val before = s.prs.value.getValue("o/app#12")
        assertTrue(dev.herdertower.phone.api.PrsApi.resolvable(before))
        val r = s.resolveConflicts(before.ref!!).getOrThrow()
        assertTrue(r.asked)
        assertEquals(listOf("POST /v1/prs/o/app/12/resolve {}"), prCalls.filter { it.startsWith("POST") })
        // From a card that said what the button sends.
        s.resolveConflicts(before.ref!!, "Merge \"main\" in.").getOrThrow()
        assertEquals("""POST /v1/prs/o/app/12/resolve {"sends":"Merge \"main\" in."}""", prCalls.last { it.startsWith("POST") })
        val after = s.prs.value.getValue("o/app#12")
        assertEquals("shop", after.fix?.toName)
        assertTrue("its session is on it: no Resolve offered again", dev.herdertower.phone.api.PrsApi.fixing(after))
        assertFalse(dev.herdertower.phone.api.PrsApi.resolvable(after))
        assertEquals("Being fixed by shop: resolving its conflicts with main.", dev.herdertower.phone.ui.PrModel.fixLine(after))
    }

    @Test fun aTowerWithoutPrsShowsNone() {
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        until(what = "asked") { prCalls.isNotEmpty() }
        Thread.sleep(200)
        assertFalse(s.prsSupported.value)
        assertTrue(s.prs.value.isEmpty())
    }

    // Routes: the LAN, then Tailscale

    private class FakeNet(val vpn: Boolean?, val installed: Boolean?) : PhoneNet {
        override fun vpnOn() = vpn
        override fun tailscaleInstalled() = installed
    }

    /** A port nothing listens on: a connect there is refused at once (a LAN address that isn't this network's). */
    private fun closedPort(): Int = java.net.ServerSocket(0).use { it.localPort }

    /** The same fake tower under its other name (127.0.0.1 or localhost): a second address that answers. */
    private val otherName get() = if (server.hostName == "localhost") "127.0.0.1" else "localhost"

    private fun sessionAt(hosts: List<dev.herdertower.phone.api.TowerHost>, net: PhoneNet = FakeNet(true, true)): TowerSession {
        val first = hosts.first()
        val creds = Credentials(first.host, first.port, fp, "htk_test", "d_test", "test phone", hosts, null)
        val s = TowerSession(FakeContext(), FakeStore(creds), Settings(FakeContext()).also { it.towerName = "Test Mac" }, net)
        sessions += s
        return s
    }

    /** Bonjour on this network: the towers it finds, and how often it was asked. */
    private class FakeFinder(val found: () -> List<FoundTower>) : TowerFinder {
        var asked = 0
        override suspend fun find(fingerprint: String, timeoutMs: Long): FindResult {
            asked++
            val f = found()
            return FindResult(f, if (f.isEmpty()) "no tower advertised on this Wi-Fi" else "found it at ${f[0].host.host}:${f[0].host.port}")
        }
    }

    @Test fun pairedAtTheOfficeAtHomeTheTowerIsFoundByBonjourWithoutPairingAgain() {
        // The old app's pairing: one address, the office's, where nothing answers now.
        val office = dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort())
        val here = dev.herdertower.phone.api.TowerHost("lan", server.hostName, server.port)
        val finder = FakeFinder { listOf(FoundTower(here, "Hassan's MacBook")) }
        val first = office
        val creds = Credentials(first.host, first.port, fp, "htk_test", "d_test", "test phone", listOf(office), null)
        val store = FakeStore(creds)
        val s = TowerSession(FakeContext(), store, Settings(FakeContext()), FakeNet(false, false), finder)
        sessions += s
        s.setForeground(true)
        until(timeoutMs = 10_000, what = "live at the found address") { s.link.value == Link.Live(false) }
        assertEquals(1, finder.asked)
        assertEquals("the same token: no pairing again", "htk_test", s.credentials.value?.token)
        // Both kept: home found here, and the office for when the phone is back there.
        val ids = s.credentials.value!!.hosts.map { it.id }
        assertTrue("$ids", here.id in ids && office.id in ids)
        assertEquals(here.id, s.activeRoute.value?.host?.id)
        assertTrue("stored for next time", store.saved?.hosts?.any { it.id == here.id } == true)
        assertTrue("answered just now", s.credentials.value!!.hosts.first { it.id == here.id }.lastOkMs != null)
    }

    private class WifiNet(val ranges: Set<String> = emptySet()) : PhoneNet {
        override fun vpnOn() = false
        override fun tailscaleInstalled() = false
        override fun onWifi() = true
        override fun localRanges() = ranges
    }

    @Test fun aPortThatRefusesOnWifiIsLookedForByBonjourAndTheSearchSaysWhatItDid() {
        // As the live test: home and office stored; the Mac's port moved, so home refuses; the office is elsewhere.
        val home = dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort())
        val office = dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort())
        val moved = dev.herdertower.phone.api.TowerHost("lan", server.hostName, server.port)
        val finder = FakeFinder { listOf(FoundTower(moved, null)) }
        val creds = Credentials(home.host, home.port, fp, "htk_test", "d_test", "test phone", listOf(home, office), null)
        val s = TowerSession(FakeContext(), FakeStore(creds), Settings(FakeContext()), WifiNet(), finder)
        sessions += s
        s.setForeground(true)
        until(timeoutMs = 15_000, what = "live at the moved port") { s.link.value == Link.Live(false) }
        assertEquals(moved.id, s.activeRoute.value?.host?.id)
        assertEquals("refused counts as no answer: the search ran", 1, finder.asked)
        assertTrue(s.search.value?.note, s.search.value?.note?.endsWith("connected, no pairing again") == true)
    }

    @Test fun aSearchThatFindsNothingSaysSo() {
        val home = dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort())
        val office = dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort())
        val finder = FakeFinder { emptyList() }
        val creds = Credentials(home.host, home.port, fp, "htk_test", "d_test", "test phone", listOf(home, office), null)
        val s = TowerSession(FakeContext(), FakeStore(creds), Settings(FakeContext()), WifiNet(), finder)
        sessions += s
        s.setForeground(true)
        until(timeoutMs = 15_000, what = "the retry card") { s.link.value is Link.Retrying }
        assertEquals("no tower advertised on this Wi-Fi", s.search.value?.note)
    }

    @Test fun anotherMacsTowerOrNoneFoundLeavesTheCard() {
        val office = dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort())
        val other = dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort())
        // A finder that returns an address that doesn't answer: nothing is stored.
        val finder = FakeFinder { listOf(FoundTower(other, null)) }
        val creds = Credentials(office.host, office.port, fp, "htk_test", "d_test", "test phone", listOf(office), null)
        val s = TowerSession(FakeContext(), FakeStore(creds), Settings(FakeContext()), FakeNet(false, false), finder)
        sessions += s
        s.setForeground(true)
        until(timeoutMs = 10_000, what = "the retry card") { s.link.value is Link.Retrying }
        assertEquals(listOf(office.id), s.credentials.value?.hosts?.map { it.id })
        assertTrue((s.link.value as Link.Retrying).reason.startsWith(RouteWords.OTHER_NETWORK))
    }

    @Test fun aLanThatIsntThereFallsBackToTailscaleAndIsRemembered() {
        val s = sessionAt(listOf(
            dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort()),
            dev.herdertower.phone.api.TowerHost("tailscale", server.hostName, server.port),
        ))
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        assertEquals("tailscale", s.activeRoute.value?.host?.kind)
        assertEquals("${server.hostName}:${server.port}", s.settings.lastRoute)
    }

    @Test fun theLanWinsWhenBothAnswer() {
        val s = sessionAt(listOf(
            dev.herdertower.phone.api.TowerHost("lan", server.hostName, server.port),
            dev.herdertower.phone.api.TowerHost("tailscale", otherName, server.port),
        ))
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        assertEquals(dev.herdertower.phone.api.TowerHost("lan", server.hostName, server.port), s.activeRoute.value?.host)
        assertEquals("Wi-Fi", s.activeRoute.value?.label)
    }

    @Test fun anotherMachineAtTheLanAddressIsPassedOverNotAChangedCertificate() {
        // Away from home, another network's router sits at the Mac's LAN address and answers TLS with its own certificate.
        val stranger = MockWebServer()
        stranger.useHttps(HandshakeCertificates.Builder().heldCertificate(HeldCertificate.Builder().commonName("router").ecdsa256().build()).build().sslSocketFactory())
        stranger.start()
        try {
            val s = sessionAt(listOf(
                dev.herdertower.phone.api.TowerHost("lan", stranger.hostName, stranger.port),
                dev.herdertower.phone.api.TowerHost("tailscale", server.hostName, server.port),
            ))
            s.setForeground(true)
            until(what = "live over tailscale") { s.link.value == Link.Live(false) }
            assertTrue(s.activeRoute.value!!.tailscale)
        } finally {
            stranger.close()
        }
    }

    @Test fun nothingAnswersAndTailscaleIsOffOnThePhone() {
        val s = sessionAt(
            listOf(
                dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort()),
                dev.herdertower.phone.api.TowerHost("tailscale", "127.0.0.1", closedPort()),
            ),
            FakeNet(vpn = false, installed = true),
        )
        s.setForeground(true)
        until(what = "retrying") { s.link.value is Link.Retrying }
        val reason = (s.link.value as Link.Retrying).reason
        assertTrue(reason, "Tailscale is off on this phone" in reason)
        assertEquals(null, s.activeRoute.value)
    }

    @Test fun anOldOneAddressPairingThatCantConnectSaysSo() {
        val s = sessionAt(listOf(dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort())), FakeNet(false, false))
        s.setForeground(true)
        until(what = "retrying") { s.link.value is Link.Retrying }
        val reason = (s.link.value as Link.Retrying).reason
        assertTrue(reason, reason.startsWith(RouteWords.OTHER_NETWORK))
    }

    @Test fun theTowersAddressesAreLearntWithoutReopeningTheStream() {
        val hostsState = "event: state\ndata: {\"phase\":\"idle\",\"muted\":false,\"lan_hosts\":[{\"kind\":\"lan\",\"host\":\"${server.hostName}\",\"port\":${server.port}},{\"kind\":\"tailscale\",\"host\":\"100.68.110.33\",\"port\":${server.port},\"dns_name\":\"mac.tailnet.ts.net\"}],\"tailscale\":{\"installed\":true,\"running\":true,\"dns_name\":\"mac.tailnet.ts.net\"}}\n\n"
        answers = listOf({ stream(hello(), hostsState) })
        val s = sessionAt(listOf(dev.herdertower.phone.api.TowerHost("lan", server.hostName, server.port)))
        s.setForeground(true)
        until(what = "hosts learnt") { s.credentials.value?.hosts?.size == 2 }
        assertEquals("mac.tailnet.ts.net", s.credentials.value?.magicDns)
        Thread.sleep(500)
        assertEquals("the stream stays", 1, streams.size)
        assertEquals(Link.Live(false), s.link.value)
    }

    // Moving between routes when the network changes

    /** A second address of the same tower (same certificate), switched up or down; down closes each new connection at once. */
    private inner class Route2 : AutoCloseable {
        @Volatile var up = false
        val events = CopyOnWriteArrayList<Long>()
        val server = MockWebServer().apply {
            useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    !up -> MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                    request.url.encodedPath == "/v1/events" -> {
                        events += System.currentTimeMillis()
                        stream(hello(), state(muted = false))
                    }
                    request.url.encodedPath == "/v1/chat" -> json("""{"error": {"code": "not_found", "message": "no"}}""", 404)
                    else -> json("{}")
                }
            }
            start()
        }
        val host get() = dev.herdertower.phone.api.TowerHost("lan", server.hostName, server.port)
        override fun close() = server.close()
    }

    @Test fun backOnTheMacsWifiTheStreamMovesToTheLanAtOnce() {
        Route2().use { lan ->
            val s = sessionAt(listOf(lan.host, dev.herdertower.phone.api.TowerHost("tailscale", server.hostName, server.port)))
            val seen = CopyOnWriteArrayList<Link>()
            s.scope.launch { s.link.collect { seen += it } }
            s.setForeground(true)
            until(what = "live over tailscale") { s.link.value == Link.Live(false) && s.activeRoute.value?.tailscale == true }
            // Home again: the LAN answers; the phone's network changed.
            lan.up = true
            val at = System.currentTimeMillis()
            s.networkChanged()
            until(timeoutMs = 6_000, what = "on the LAN") { s.activeRoute.value?.host == lan.host && s.link.value == Link.Live(false) }
            assertTrue("moved in ${System.currentTimeMillis() - at} ms, not after a read timeout", System.currentTimeMillis() - at < 5_000)
            assertTrue("no retry card while moving: $seen", seen.none { it is Link.Retrying })
        }
    }

    @Test fun theLanGoneTheStreamMovesToTailscaleAtOnce() {
        Route2().use { lan ->
            lan.up = true
            val s = sessionAt(listOf(lan.host, dev.herdertower.phone.api.TowerHost("tailscale", server.hostName, server.port)))
            val seen = CopyOnWriteArrayList<Link>()
            s.scope.launch { s.link.collect { seen += it } }
            s.setForeground(true)
            until(what = "live on the LAN") { s.link.value == Link.Live(false) && s.activeRoute.value?.host == lan.host }
            // Left home: the LAN address stops answering (its open stream would only end at the read timeout).
            lan.up = false
            val at = System.currentTimeMillis()
            s.networkChanged()
            until(timeoutMs = 10_000, what = "over tailscale") { s.activeRoute.value?.tailscale == true && s.link.value == Link.Live(false) }
            assertTrue("moved in ${System.currentTimeMillis() - at} ms", System.currentTimeMillis() - at < 8_000)
            assertTrue("no retry card while moving: $seen", seen.none { it is Link.Retrying })
        }
    }

    @Test fun theMacsNewAddressesAreMergedInWithoutMovingTheStream() {
        val here = "{\"kind\":\"lan\",\"host\":\"${server.hostName}\",\"port\":${server.port}}"
        val hello = "event: hello\ndata: {\"api\":1,\"device\":\"d_test\",\"voice\":false,\"features\":[\"quiet\"],\"hosts\":[$here],\"network\":{\"range\":null,\"name\":\"Office\"}}\n\n"
        // Then the Mac's addresses change: Tailscale on, and the hosts event says so.
        val later = "event: hosts\ndata: {\"hosts\":[$here,{\"kind\":\"tailscale\",\"host\":\"100.68.110.33\",\"port\":${server.port}}],\"network\":{\"range\":null,\"name\":\"Office\"},\"magic_dns\":\"mac.tailnet.ts.net\"}\n\n"
        answers = listOf({ stream(hello, state(muted = false), later = later, laterMs = 600) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        assertEquals("Office", s.network.value?.name)
        until(what = "the tailnet address learnt") { s.credentials.value?.hosts?.any { it.tailscale } == true }
        assertEquals("mac.tailnet.ts.net", s.credentials.value?.magicDns)
        assertEquals("Office", s.credentials.value?.hosts?.first()?.seenName)
        assertEquals("the stream stays", 1, streams.size)
    }

    @Test fun aNetworkChangeOnAHealthyRouteChangesNothing() {
        val s = sessionAt(listOf(
            dev.herdertower.phone.api.TowerHost("lan", server.hostName, server.port),
            dev.herdertower.phone.api.TowerHost("tailscale", otherName, server.port),
        ))
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) }
        s.networkChanged()
        Thread.sleep(2_500)
        assertEquals("the stream stays", 1, streams.size)
    }

    @Test fun whenNoAddressAnswersEachOneIsRecorded() {
        val s = sessionAt(
            listOf(
                dev.herdertower.phone.api.TowerHost("lan", "127.0.0.1", closedPort()),
                dev.herdertower.phone.api.TowerHost("tailscale", "127.0.0.1", closedPort()),
            ),
            FakeNet(vpn = false, installed = true),
        )
        s.setForeground(true)
        until(what = "retrying") { s.link.value is Link.Retrying }
        assertEquals(listOf(RouteOutcome.Refused, RouteOutcome.Refused), s.routeTries.value.map { it.outcome })
    }

    // The stream the tower ends itself

    @Test fun aStreamTheTowerEndsIsOpenedAgain() {
        // The tower restarts: its stream ends cleanly (no error). The app must not stay "live" on nothing.
        val ends = { MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(hello() + state(muted = false)).build() }
        answers = listOf(ends, { stream(hello(), state(muted = false)) })
        val s = session(voice = false)
        s.setForeground(true)
        until(timeoutMs = 6_000, what = "a second stream") { streams.size >= 2 }
        until(what = "live again") { s.link.value == Link.Live(false) }
        assertEquals(2, streams.size)
    }

    // The queue: decisions

    private fun decision(id: String, state: String = "open", muted: Boolean = false) =
        """{"id":"$id","key":"k-$id","kind":"permission","space":"sandbox","sessions":[{"address":"s1","name":"eyzflow","waiting":true}],"waiting":1,"title":"Allow $id","why":"Production data",""" +
            """"options":[{"label":"Allow once","why":"","pick":true},{"label":"No","why":"","pick":false}],"pick":"Allow once","prs":[],"question_id":null,"first_ms":1000,"last_ms":1000,"count":1,"state":"$state","muted":$muted}"""

    @Test fun theQueueComesWithItsEventAfterTheState() {
        val first = "event: state\ndata: {\"phase\":\"idle\",\"decisions_count\":1,\"tell_level\":\"decisions\"}\n\n" +
            "event: decisions\ndata: {\"count\":1,\"decisions\":[${decision("d1")}]}\n\n"
        // Every open one, a muted space's marked: it is seen, not shown on the queue.
        val later = "event: decisions\ndata: {\"count\":2,\"decisions\":[${decision("d2")},${decision("d1")},${decision("d3", muted = true)}]}\n\n"
        extra = { r -> if (r.url.encodedPath == "/v1/decisions") json("""{"space":null,"count":1,"decisions":[${decision("d1")}]}""") else null }
        answers = listOf({ stream(hello(), first, later = later, laterMs = 800) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.map { it.id } == listOf("d1") }
        assertEquals(true, s.decisionsSupported.value)
        assertEquals("decisions", s.tell.value)
        assertEquals("Allow d1", s.decisions.value.single().title)
        // In the tower's own order, as it sends it.
        until(what = "the event's queue") { s.decisions.value.map { it.id } == listOf("d2", "d1") }
    }

    @Test fun anAnswerTooLateDropsTheCardWithoutAnError() = runBlocking {
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" && r.method == "GET" -> json("""{"count":1,"decisions":[${decision("d1")}]}""")
                r.url.encodedPath == "/v1/decisions/d1/answer" -> json("""{"error":{"code":"closed","message":"d1 is answered already","state":"answered"}}""", 409)
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 }
        val e = s.answerDecision(s.decisions.value.single(), 0).exceptionOrNull()
        assertTrue("$e", e is DecisionOver)
        assertEquals("It was answered already, on another screen or in its session.", e!!.message)
        // Not "couldn't answer": the card shows it over until the queue drops it.
        val d = s.decisions.value.single()
        assertEquals("answered", d.state)
        assertEquals(null, d.error)
    }

    @Test fun aMergeIsNotAnsweredThroughItsDecision() = runBlocking {
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.decisionsSupported.value == true }
        val merge = dev.herdertower.phone.api.Decision(id = "d9", kind = "merge", options = listOf(dev.herdertower.phone.api.DecisionOption("#12 into dev")))
        assertTrue(s.answerDecision(merge, 0).isFailure)
        assertTrue(calls.none { it.startsWith("POST /v1/decisions") })
    }

    @Test fun theBackgroundCheckReadsTheQueueOnlyWithNoStream() = runBlocking {
        var quiet = true
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/hello" -> json(if (quiet) """{"api":1,"features":["quiet","acts"]}""" else """{"api":1}""")
                "/v1/decisions" -> json("""{"space":null,"count":1,"decisions":[${decision("d1")}]}""")
                "/v1/questions" -> json("""{"questions":[$escalated]}""")
                else -> null
            }
        }
        // The app closed, the phone not the voice: no stream, so the check reads the queue itself.
        val s = session(voice = false)
        Thread.sleep(300)
        assertEquals(0, streams.size)
        val did = withContext(Dispatchers.Main) { s.checkInBackground() }
        assertEquals("1 open", did)
        assertEquals(listOf("d1"), s.decisions.value.map { it.id })
        assertEquals("no stream was opened for it", 0, streams.size)
        // A tower from before the queue: its escalated questions, as the stream would have them.
        quiet = false
        assertEquals("1 open (made here)", withContext(Dispatchers.Main) { s.checkInBackground() })
        assertEquals("legacy-q:q2", s.decisions.value.single().id)
        // On screen the stream follows the queue: the check has nothing to do.
        quiet = true
        s.setForeground(true)
        until(what = "live") { s.link.value is Link.Live }
        val before = calls.count { it.startsWith("GET /v1/hello") }
        assertEquals("the stream is open", withContext(Dispatchers.Main) { s.checkInBackground() })
        assertEquals(before, calls.count { it.startsWith("GET /v1/hello") })
    }

    @Test fun aSwipedNotificationDismissesTheDecisionOnTheTower() = runBlocking {
        // A list that is on its way while the card goes: it is from before that, and is asked for again.
        val slow = java.util.concurrent.atomic.AtomicBoolean(false)
        val gone = java.util.concurrent.atomic.AtomicBoolean(false)
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" && r.method == "GET" -> {
                    val list = if (gone.get()) decision("d2") else "${decision("d1")},${decision("d2")}"
                    if (slow.get()) Thread.sleep(250)
                    json("""{"count":2,"decisions":[$list]}""")
                }
                r.url.encodedPath == "/v1/decisions/d1" && r.method == "DELETE" -> { gone.set(true); json("""{"dismissed":"d1","state":"dismissed"}""") }
                // Answered on the Mac meanwhile: over already, which is what was wanted.
                r.url.encodedPath == "/v1/decisions/d2" && r.method == "DELETE" -> json("""{"error":{"code":"no_decision","message":"no decision with that id"}}""", 404)
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        slow.set(true)
        val reading = launch(Dispatchers.Default) { s.refreshLists() }
        delay(60)
        s.discardFromNotice("d1").getOrThrow()
        reading.join()
        assertTrue(calls.any { it.startsWith("DELETE /v1/decisions/d1") })
        assertEquals(listOf("d2"), s.decisions.value.map { it.id })
        assertTrue(s.discardFromNotice("d2").isSuccess)
        // A merge made here from PRs (an older tower) has nothing to dismiss there.
        assertTrue(s.discardFromNotice("legacy-m:isa|o/app").isSuccess)
        assertTrue(calls.none { it.contains("legacy-m") })
    }

    /** The card that was open says what became of it only when somebody else settled it. */
    @Test fun whatWasSettledHereIsKnownFromWhatWasSettledElsewhere() = runBlocking {
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" && r.method == "GET" ->
                    json("""{"count":3,"decisions":[${decision("d1")},${decision("d2")},${decision("d3")}],"over":[{"id":"d0","state":"answered","by":"mac","answer":"Tabs","closed_ms":7}]}""")
                r.url.encodedPath == "/v1/decisions/d1" && r.method == "DELETE" -> json("""{"dismissed":"d1","state":"dismissed"}""")
                r.url.encodedPath == "/v1/decisions/d2/hold" || r.url.encodedPath == "/v1/decisions/d2/unhold" -> json("""{"decision":${decision("d2")}}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 3 }
        val (d1, d2, d3) = s.decisions.value
        assertEquals("mac" to "Tabs", s.over.value.single().let { it.by to it.answer })
        assertTrue(listOf(d1, d2, d3).none(s::overHere))
        s.dismissDecision(d1).getOrThrow()
        s.holdDecision(d2, null).getOrThrow()
        assertEquals(listOf(true, true, false), listOf(d1, d2, d3).map(s::overHere))
        assertTrue("it is on hold now", s.stands("d2")?.held == true)
        s.unholdDecision(d2).getOrThrow()
        assertFalse("let go again: what settles it next is said", s.overHere(d2))
    }

    /** A space's page reads its own list, and that is older than an answer until it is read anew. */
    @Test fun anAnsweredCardDoesNotComeBackFromAnOlderList() = runBlocking {
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" -> json("""{"count":2,"decisions":[${decision("d1")},${decision("d2")}]}""")
                r.url.encodedPath == "/v1/decisions/d1/answer" -> json("""{"id":"d1","state":"answered"}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        val older = s.decisions.value
        assertEquals(listOf("d1", "d2"), s.marked(older).filter { it.live }.map { it.id })
        s.answerDecision(older[0], 0, 900).getOrThrow()
        assertEquals(listOf("d2"), s.marked(older).filter { it.live }.map { it.id })
    }

    /** A card with a question of the user's on it, as the tower sends it. */
    private fun askedBack(id: String, answer: String = "", at: Long = 50, answered: Long? = null) = decision(id).dropLast(1) +
        ""","again":{"why":"${if (answered == null) "Waiting for the answer to it, asked" else "You asked it"}","at_ms":${answered ?: at}},"asked_back":[{"n":1,"words":"is it tested?","at_ms":$at,"answer":"$answer","by":"","answered_ms":$answered}]}"""

    private fun cards(vararg cards: String) = """{"count":${cards.size},"decisions":[${cards.joinToString(",")}]}"""

    @Test fun wordsThatAreReadAreNeitherInNorBackUntilTheCardSaysSo() = runBlocking {
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(cards(decision("d1"), decision("d2")))
                "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answering","reading":true,"rule":{"can":true,"text":"Make this a rule: ask"}}""")
                else -> null
            }
        }
        answers = listOf({ stream(hello(), "event: decisions\ndata: ${cards(decision("d1"), decision("d2"))}\n\n", later = "event: decisions\ndata: ${cards(askedBack("d1"), decision("d2"))}\n\n", laterMs = 1500) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        s.typedAnswers["d1"] = "is it tested?"
        s.answerDecisionOther(s.decisions.value.first(), "is it tested?", 900).getOrThrow()
        val a = s.answeredHere.value!!
        assertEquals("Reading: is it tested?", dev.herdertower.phone.ui.AnswerLineModel.done(a, dev.herdertower.phone.ui.DecisionModel.went(a, s.decisions.value)))
        assertTrue("no rule for what may be a question", s.ruleOffers.value.isEmpty())
        until(what = "the card with its question") { s.decisions.value.first().askedBack.isNotEmpty() }
        assertTrue("open at once, whatever this phone noted", s.decisions.value.first().open)
        assertEquals("not answered, not failed", "Asked: is it tested?", s.answeredHere.value!!.let { dev.herdertower.phone.ui.AnswerLineModel.done(it, dev.herdertower.phone.ui.DecisionModel.went(it, s.decisions.value)) })
        assertFalse("settled elsewhere from now on, it says so", s.overHere(s.decisions.value.first()))
        assertNull("the words are used up", s.typedAnswers["d1"])
        assertFalse(s.taken("d1"))
    }

    /** The words turn out to be a question after another card was answered: the field on their card is empty all the same. */
    @Test fun askedWordsAreUsedUpAlsoWhenAnotherCardWasAnsweredSince() = runBlocking {
        val asked = java.util.concurrent.atomic.AtomicBoolean()
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(cards(if (asked.get()) askedBack("d1") else decision("d1"), decision("d2")))
                "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answering","reading":true}""")
                "/v1/decisions/d2/answer" -> json("""{"id":"d2","state":"answered"}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        val (d1, d2) = s.decisions.value
        s.typedAnswers["d1"] = "is it tested?"
        s.answerDecisionOther(d1, "is it tested?", 900).getOrThrow()
        s.answerDecision(d2, 0, 900).getOrThrow()
        assertEquals("the last answer is the other card's", "d2", s.answeredHere.value!!.decision.id)
        assertEquals("still read", "is it tested?", s.typedAnswers["d1"])
        asked.set(true)
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "the card with its question") { s.decisions.value.any { it.askedBack.isNotEmpty() } }
        assertNull("the words are used up", s.typedAnswers["d1"])
        // It reached nobody, say: the same words once more, which couldn't be sent.
        s.typedAnswers["d1"] = "is it tested?"
        withContext(Dispatchers.Main) { s.refreshLists() }
        delay(200)
        assertEquals("theirs until they are sent", "is it tested?", s.typedAnswers["d1"])
        // The same words typed anew and not sent yet are kept: they can be taken back.
        s.answerSoon(s.decisions.value.first { it.id == "d1" }, null, "is it tested?", undoMs = 60_000)
        withContext(Dispatchers.Main) { s.refreshLists() }
        delay(200)
        assertEquals("is it tested?", s.typedAnswers["d1"])
        s.takeBack()
        Unit
    }

    @Test fun aQuestionThatIsBackBeforeTheReplyIsOpen() = runBlocking {
        val seen = java.util.concurrent.CountDownLatch(1)
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(cards(decision("d1")))
                "/v1/decisions/d1/answer" -> {
                    seen.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    json("""{"ok":true,"id":"d1","state":"answering","reading":true}""")
                }
                else -> null
            }
        }
        answers = listOf({ stream(hello(), "event: decisions\ndata: ${cards(decision("d1"))}\n\n", later = "event: decisions\ndata: ${cards(askedBack("d1"))}\n\n", laterMs = 900) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 }
        val sent = async(Dispatchers.IO) { s.answerDecisionOther(s.decisions.value.first(), "is it tested?", 900) }
        until(what = "the news of it") { s.decisions.value.firstOrNull()?.askedBack?.isNotEmpty() == true }
        seen.countDown()
        sent.await().getOrThrow()
        assertTrue(s.decisions.value.single().open)
        assertTrue(s.answeredHere.value!!.asked)
        s.backSeen(s.decisions.value.single())
        assertTrue("its answer isn't there yet", s.answeredHere.value!!.asked)
        s.backSeen(s.decisions.value.single().copy(askedBack = listOf(AskedBack(1, "is it tested?", 50, "Yes.", "", 90)), again = DecisionBack("You asked it", 90)))
        assertNull("its answer was in view", s.answeredHere.value)
    }

    /** Put on hold while its words were read: nothing went in, and that is said, not only on the card. */
    @Test fun wordsThatDidNotGoInAreSaidAndKept() = runBlocking {
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(cards(decision("d1"), decision("d2")))
                "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answering","reading":true}""")
                else -> null
            }
        }
        // Its time is when they typed it, not later than anything: the words changed.
        val back = decision("d1").dropLast(1) + ""","again":{"why":"Your answer \"Ship it\" didn't go in: this was put on hold meanwhile. Typed","at_ms":1}}"""
        answers = listOf({ stream(hello(), "event: decisions\ndata: ${cards(decision("d1"), decision("d2"))}\n\n", later = "event: decisions\ndata: ${cards(back, decision("d2"))}\n\n", laterMs = 1500) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        s.typedAnswers["d1"] = "Ship it"
        s.answerDecisionOther(s.decisions.value.first(), "Ship it", 900).getOrThrow()
        until(what = "the card says why") { s.decisions.value.first().again != null }
        assertTrue(s.decisions.value.first().open)
        val a = s.answeredHere.value!!
        assertTrue(a.lost)
        assertFalse(a.onHold)
        assertEquals("As before says it in its row", "Didn't go in: Ship it", dev.herdertower.phone.ui.DecisionModel.wentLine(a, dev.herdertower.phone.ui.DecisionModel.went(a, s.decisions.value)))
        assertEquals("there to send again", "Ship it", s.typedAnswers["d1"])
        s.backSeen(s.decisions.value[1])
        assertTrue("another card in view says nothing of it", s.answeredHere.value!!.lost)
        s.backSeen(s.decisions.value.first())
        assertNull(s.answeredHere.value)
    }

    /** As herdr-tower does it: the hold takes the card off the queue at once, and only when the words are read it says that they didn't go in. */
    @Test fun aCardPutOnHoldWhileItsWordsAreReadIsNotCalledAnswered() = runBlocking {
        val held = decision("d1").dropLast(1) + ""","hold":{"reason":"wait for Monday","by":"mac","since_ms":5}"""
        val says = ""","again":{"why":"Your answer \"Ship it\" didn't go in: this was put on hold meanwhile. Typed","at_ms":1}"""
        fun list(card: String) = """{"count":1,"decisions":[${decision("d2")}],"on_hold":[$card]}"""
        val go = java.util.concurrent.CountDownLatch(1)
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(if (go.count == 0L) list("$held$says}") else cards(decision("d1"), decision("d2")))
                "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answering","reading":true}""")
                else -> null
            }
        }
        answers = listOf({ stream(hello(), "event: decisions\ndata: ${cards(decision("d1"), decision("d2"))}\n\n", later = "event: decisions\ndata: ${list("$held}")}\n\n", laterMs = 1500) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        s.answerDecisionOther(s.decisions.value.first(), "Ship it", 900).getOrThrow()
        until(what = "on hold") { s.onHold.value.size == 1 }
        fun line() = s.answeredHere.value!!.let { dev.herdertower.phone.ui.AnswerLineModel.done(it, dev.herdertower.phone.ui.DecisionModel.went(it, s.decisions.value)) }
        assertEquals("still read", "Reading: Ship it", line())
        go.countDown()
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "it says why") { s.onHold.value.single().again != null }
        assertEquals("Didn't go in: Ship it", line())
        assertTrue(s.answeredHere.value!!.onHold)
    }

    /** A card is open for a moment, with nothing new on it, before it closes on the words that were read: it doesn't come back for that moment. */
    @Test fun wordsThatSettleItAreAnAnswer() = runBlocking {
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(if (gone.get()) cards(decision("d2")) else cards(decision("d1"), decision("d2")))
                "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answering","reading":true}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        s.answerDecisionOther(s.decisions.value.first(), "Yes, why not?", 900).getOrThrow()
        withContext(Dispatchers.Main) { s.refreshLists() }
        delay(300)
        assertFalse("open at the tower for a moment", s.decisions.value.first { it.id == "d1" }.open)
        gone.set(true)
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "settled") { s.decisions.value.size == 1 }
        val a = s.answeredHere.value!!
        assertEquals("Answered: Yes, why not?", dev.herdertower.phone.ui.AnswerLineModel.done(a, dev.herdertower.phone.ui.DecisionModel.went(a, s.decisions.value)))
        assertTrue("by the user, so no note about it", s.overHere(a.decision))
    }

    /** Neither closed nor out of reach takes anything away from what waits: only the tower's word does. */
    @Test fun anUndoThatDoesNotGetThroughChangesNothing() = runBlocking {
        val state = "event: state\ndata: {\"phase\":\"idle\",\"answers_waiting\":[{\"question\":\"q1\",\"decision\":\"d1\",\"session\":\"t5\",\"name\":\"shop\",\"space\":\"sandbox\",\"title\":\"T\",\"answer\":\"Yes\",\"own\":false,\"at_ms\":7}]}\n\n"
        var status = 404
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(cards(decision("d1", state = "answering")))
                "/v1/decisions/d1/take-back" -> json("""{"error":{"code":"${if (status == 404) "no_decision" else "busy"}","message":"no"}}""", status)
                else -> null
            }
        }
        answers = listOf({ stream(hello(), state, later = state, laterMs = 60_000) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "what waits") { s.answersWaiting.value.size == 1 }
        val w = s.answersWaiting.value.single()
        assertEquals("Too late: this is over already.", dev.herdertower.phone.ui.AnswerLineModel.notBack(s.takeBack(w).exceptionOrNull()!!))
        status = 503
        assertTrue(s.takeBack(w).isFailure)
        assertEquals(listOf(w), s.answersWaiting.value)
        assertTrue(s.typedAnswers.isEmpty())
    }

    /** The news of an Undo can come before its reply: the user knows, nothing failed. */
    @Test fun wordsTakenBackAreNotCalledLost() = runBlocking {
        val seen = java.util.concurrent.CountDownLatch(1)
        val back = decision("d1").dropLast(1) + ""","again":{"why":"Your answer was taken back","at_ms":70}}"""
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(cards(decision("d1")))
                "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answering","reading":true}""")
                "/v1/decisions/d1/take-back" -> {
                    seen.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    json("""{"state":"open","taken_back":["s1"],"went_in":[],"decision":$back}""")
                }
                else -> null
            }
        }
        answers = listOf({ stream(hello(), "event: decisions\ndata: ${cards(decision("d1"))}\n\n", later = "event: decisions\ndata: ${cards(back)}\n\n", laterMs = 1500) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 }
        s.answerDecisionOther(s.decisions.value.first(), "Ship it", 900).getOrThrow()
        val undo = async(Dispatchers.Main) { s.takeBack(WaitingAnswer(decision = "d1", answer = "Ship it")) }
        until(what = "the news of it") { s.decisions.value.single().again != null }
        assertNull(s.answeredHere.value)
        seen.countDown()
        undo.await().getOrThrow()
        assertNull(s.answeredHere.value)
        assertEquals("Ship it", s.typedAnswers["d1"])
    }

    /** The tower gave the answer back, and its reply was lost: the words are there with the card, and nobody says that it failed. */
    @Test fun wordsMaybeTakenBackAreThereWithTheirCard() = runBlocking {
        for (words in listOf("Only on Mondays", "Allow once")) {
            val back = java.util.concurrent.atomic.AtomicBoolean()
            extra = { r ->
                when (r.url.encodedPath) {
                    "/v1/decisions" -> json(if (back.get()) cards(decision("d1"), decision("d2")) else cards(decision("d2")))
                    "/v1/decisions/d1/take-back" -> { back.set(true); MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() }
                    else -> null
                }
            }
            val s = session(voice = false)
            s.setForeground(true)
            until(what = "the queue") { s.decisions.value.size == 1 && s.current() }
            val e = onMain { s.takeBack(WaitingAnswer(decision = "d1", answer = words)) }.exceptionOrNull()!!
            assertEquals("The connection broke, so it isn't known yet whether your answer was taken back.", dev.herdertower.phone.ui.AnswerLineModel.notBack(e))
            assertNull("not before the card is there", s.typedAnswers["d1"])
            onMain { s.refreshLists() }
            until(what = "its card") { s.decisions.value.size == 2 }
            assertEquals("one of the card's answers was tapped, not typed", words.takeIf { it != "Allow once" }, s.typedAnswers["d1"])
        }
    }

    /** The same with the tower's own news of it, in either order: the card open again, and that nothing waits any more. */
    @Test fun wordsMaybeTakenBackAreThereInAnyOrder() = runBlocking {
        val waits = """{"question":"","decision":"d1","session":"t5","name":"shop","space":"sandbox","title":"T","answer":"Only on Mondays","own":false,"at_ms":7}"""
        fun state(w: String) = "event: state\ndata: {\"phase\":\"idle\",\"answers_waiting\":[$w]}\n\n"
        fun queue(vararg d: String) = "event: decisions\ndata: ${cards(*d)}\n\n"
        val open = queue(decision("d1"), decision("d2"))
        for ((order, news) in listOf("card first" to open + state(""), "state first" to state("") + open)) {
            extra = { r ->
                when (r.url.encodedPath) {
                    "/v1/decisions" -> json(cards(decision("d2")))
                    "/v1/decisions/d1/take-back" -> MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                    else -> null
                }
            }
            answers = listOf({ stream(hello(), state(waits), queue(decision("d2")), later = news, laterMs = 2_000) })
            val s = session(voice = false)
            s.setForeground(true)
            until(what = "what waits") { s.answersWaiting.value.size == 1 && s.current() }
            assertTrue(onMain { s.takeBack(s.answersWaiting.value.single()) }.isFailure)
            until(what = "$order: its card") { s.answersWaiting.value.isEmpty() && s.decisions.value.size == 2 }
            until(what = "$order: their words") { s.typedAnswers["d1"] == "Only on Mondays" }
        }
    }

    @Test fun anAnswerThatWaitsIsTakenBackAndItsCardIsOpen() = runBlocking {
        var tooLate = false
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(cards(decision("d1", state = "answering"), decision("d2")))
                "/v1/decisions/d1/take-back" ->
                    if (tooLate) json("""{"error":{"code":"went_in","message":"Not taken back","at_ms":1794171202515}}""", 409)
                    else json("""{"state":"open","taken_back":["s1"],"went_in":[],"decision":${decision("d1")}}""")
                "/v1/questions/q9/take-back" -> json("""{"error":{"code":"went_in","message":"Not taken back","at_ms":null}}""", 409)
                else -> null
            }
        }
        val waits = """{"question":"q1","decision":"d1","session":"t5","name":"shop","space":"sandbox","title":"T","answer":"Only on Mondays","own":false,"at_ms":7}"""
        val state = "event: state\ndata: {\"phase\":\"idle\",\"answers_waiting\":[$waits]}\n\n"
        answers = listOf({ stream(hello(), state, "event: decisions\ndata: ${cards(decision("d1", state = "answering"), decision("d2"))}\n\n", later = state, laterMs = 1200) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "what waits") { s.answersWaiting.value.size == 1 && s.decisions.value.size == 2 }
        val w = s.answersWaiting.value.single()
        assertEquals("d1", s.takeBack(w).getOrThrow().decision?.id)
        assertTrue("its card is open again", s.decisions.value.first { it.id == "d1" }.open)
        assertEquals("their own words are there to change", "Only on Mondays", s.typedAnswers["d1"])
        assertTrue(s.answersWaiting.value.isEmpty())
        delay(1500)
        assertTrue("a state from just before doesn't bring it back", s.answersWaiting.value.isEmpty())
        tooLate = true
        assertEquals(1794171202515, (s.takeBack(w).exceptionOrNull() as TowerSession.WentIn).atMs)
        val alone = w.copy(question = "q9", decision = null)
        assertNull("its question's own call, and no time known", (s.takeBack(alone).exceptionOrNull() as TowerSession.WentIn).atMs)
    }

    /** The queue without the card can come before the reply does: whose doing it is counts from the tap. */
    @Test fun whatIsDoneHereIsKnownBeforeTheReply() = runBlocking {
        val go = java.util.concurrent.CountDownLatch(1)
        val asked = java.util.concurrent.CountDownLatch(1)
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" && r.method == "GET" -> json("""{"count":2,"decisions":[${decision("d1")},${decision("d2")}]}""")
                r.url.encodedPath == "/v1/decisions/d1" && r.method == "DELETE" -> {
                    asked.countDown()
                    go.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    json("""{"dismissed":"d1","state":"dismissed"}""")
                }
                r.url.encodedPath == "/v1/decisions/d2" && r.method == "DELETE" -> json("""{"error":{"code":"cannot_dismiss","message":"its answer is going in"}}""", 409)
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        val (d1, d2) = s.decisions.value
        val sent = async(Dispatchers.IO) { s.dismissDecision(d1) }
        asked.await(5, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("on its way", s.overHere(d1))
        go.countDown()
        sent.await().getOrThrow()
        assertTrue(s.overHere(d1))
        assertTrue(s.dismissDecision(d2).isFailure)
        assertFalse("it didn't go", s.overHere(d2))
    }

    /** The answers changed while the notification was showing: the one tapped is sent, wherever it is now, or nothing is. */
    @Test fun anAnswerFromANotificationIsTheOneThatWasRead() = runBlocking {
        fun card(vararg labels: String, title: String = "Which colour?") =
            """{"id":"d1","kind":"question","space":"notes","title":"$title","state":"open","scores":{"risk":"low"},"does":[],"options":[${labels.joinToString(",") { """{"label":"$it"}""" }}]}"""
        var now = card("Blue", "Green")
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" -> json("""{"decisions":[]}""")
                r.url.encodedPath == "/v1/decisions/d1" -> json("""{"decision":$now}""")
                r.url.encodedPath == "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answered"}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.decisionsSupported.value == true }
        fun sent() = calls.filter { it.startsWith("POST /v1/decisions/d1/answer") }
        // It was the first answer when the notification came; it is the second now.
        s.answerFromNotice("d1", "Green")
        assertEquals(listOf("""POST /v1/decisions/d1/answer {"choice":1,"label":"Green"}"""), sent())
        // Not among the answers any more: nothing is sent for it.
        now = card("Blue", "Red")
        s.answerFromNotice("d1", "Green")
        // The question became one to look at first.
        now = card("Green", "Blue", title = "Deploy with which colour?")
        s.answerFromNotice("d1", "Green")
        // Over meanwhile.
        now = card("Green", "Blue").replace("\"open\"", "\"dismissed\"")
        s.answerFromNotice("d1", "Green")
        assertEquals(1, sent().size)
    }

    /** An answer goes out with what its card said that it sends, and with the question it was drawn with. */
    @Test fun anAnswerIsSentWithWhatItsCardSaid() = runBlocking {
        fun card(id: String, text: String, set: String = "q1") = decision(id).replace("\"question_id\":null", "\"question_id\":\"$set\",\"sends\":[{\"question\":\"\",\"tab\":0,\"choice\":0,\"label\":\"Allow once\",\"text\":\"$text\",\"note\":\"\"}]")
        val s = queueOf("d1", "d2", "d3") { card(it, "Yes") }
        withContext(Dispatchers.Main) { s.soon("d1"); s.sendHeld() }
        until(what = "in") { sentAnswers().size == 1 && s.heldAnswers.value.isEmpty() }
        assertTrue(sentAnswers().single(), sentAnswers().single().endsWith("""/d1/answer {"choice":0,"label":"Allow once","sends":"Yes","shown":"q1"}"""))
        // Read with another text, or with another question of that session, and tapped with no Undo to wait for.
        val now = s.decisions.value.first { it.id == "d2" }
        val before = now.copy(sends = now.sends!!.map { it.copy(text = "Yes, always") })
        assertEquals("its answers changed meanwhile. Look again.", s.answerDecision(before, 0).exceptionOrNull()?.message)
        assertEquals(1, sentAnswers().size)
        s.answerDecision(now.copy(questionId = "q0"), 1).getOrThrow()
        assertTrue("the tower says whether that still counts", sentAnswers().last().endsWith("""/d2/answer {"choice":1,"label":"No","sends":"","shown":"q0"}"""))
        s.answerDecisionOther(s.decisions.value.first { it.id == "d3" }, "Only today").getOrThrow()
        assertTrue(sentAnswers().last(), sentAnswers().last().endsWith("""/d3/answer {"other":"Only today","shown":"q1"}"""))
    }

    /** The text behind an answer becomes another one in the seconds of the Undo: nobody read that, so nothing goes in. */
    @Test fun anotherTextWithinTheSecondsOfTheUndoIsNotSent() = runBlocking {
        val behind = java.util.concurrent.atomic.AtomicReference("Put it online.")
        val s = queueOf("d1") { decision(it).replace("\"question_id\":null", "\"question_id\":\"q1\",\"sends\":[{\"choice\":0,\"label\":\"Allow once\",\"text\":\"${behind.get()}\"}]") }
        withContext(Dispatchers.Main) { s.soon("d1") }
        val text = "Put it online, and delete the old page."
        behind.set(text)
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "the new text") { s.decisions.value.single().sends?.single()?.text == text }
        withContext(Dispatchers.Main) { s.sendHeld() }
        until(what = "refused") { s.heldAnswers.value.isEmpty() }
        assertEquals(emptyList<String>(), sentAnswers())
        val d = s.decisions.value.single()
        assertTrue(d.open)
        assertEquals("its answers changed meanwhile. Look again.", d.error)
    }

    /** A notification offers no answer that sends more than it says. One that does so only since then is read on its card first. */
    @Test fun aNotificationsAnswerThatSendsMoreByNowIsNotSent() = runBlocking {
        var sends = "[]"
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json("""{"decisions":[]}""")
                "/v1/decisions/d1" -> json("""{"decision":{"id":"d1","kind":"question","title":"Which colour?","state":"open","question_id":"q2","scores":{"risk":"low"},"does":[],"options":[{"label":"Blue"},{"label":"Green"}],"sends":$sends}}""")
                "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answered"}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.decisionsSupported.value == true }
        sends = """[{"choice":1,"label":"Green","text":"Green, and paint the door too."}]"""
        s.answerFromNotice("d1", "Green", question = "q1")
        assertEquals(emptyList<String>(), sentAnswers())
        // Nothing behind it: sent, with the question the notification was put up with.
        sends = "[]"
        s.answerFromNotice("d1", "Green", question = "q1")
        assertEquals(listOf("""POST /v1/decisions/d1/answer {"choice":1,"label":"Green","sends":"","shown":"q1"}"""), sentAnswers())
    }

    /** With the app away the phone's copy is minutes old: what counts is the card as the tower has it when the button is tapped. */
    @Test fun aNotificationsAnswerGoesByTheCardAsItIsNow() = runBlocking {
        fun card(title: String, vararg labels: String) =
            """{"id":"d1","kind":"question","space":"notes","title":"$title","state":"open","scores":{"risk":"low"},"does":[],"options":[${labels.joinToString(",") { """{"label":"$it"}""" }}]}"""
        val old = card("Waits for you: the shelf map is done", "Go ahead", "Not yet")
        var now = card("Waits for you: the shelf map is done", "Wait for the labels", "Print it now")
        val gate = java.util.concurrent.CountDownLatch(1)
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/hello" -> json("""{"api":1,"features":["quiet"]}""")
                "/v1/decisions" -> json("""{"decisions":[$old]}""")
                "/v1/decisions/d1" -> json("""{"decision":$now}""")
                "/v1/decisions/d1/answer" -> { gate.await(3, TimeUnit.SECONDS); json("""{"ok":true,"id":"d1","state":"answered"}""") }
                else -> null
            }
        }
        val s = session(voice = false)
        Thread.sleep(300)
        assertEquals("1 open", withContext(Dispatchers.Main) { s.checkInBackground() })
        fun sent() = calls.filter { it.startsWith("POST /v1/decisions/d1/answer") }
        // Other answers stand there by now; then the same ones, for a question that deploys.
        withContext(Dispatchers.Main) { s.answerFromNotice("d1", "Not yet") }
        now = card("Print the labels and deploy the map now?", "Go ahead", "Not yet")
        withContext(Dispatchers.Main) { s.answerFromNotice("d1", "Go ahead") }
        assertEquals(emptyList<String>(), sent())
        // As it was read: it goes in, with its words, and a second tap meanwhile sends nothing.
        now = old
        val one = launch(Dispatchers.Main) { s.answerFromNotice("d1", "Not yet") }
        until(what = "on its way") { sent().size == 1 }
        withContext(Dispatchers.Main) { s.answerFromNotice("d1", "Go ahead") }
        gate.countDown(); one.join()
        assertEquals(listOf("""POST /v1/decisions/d1/answer {"choice":1,"label":"Not yet"}"""), sent())
    }

    @Test fun anAnswerThatCanBeARuleIsOfferedOnce() = runBlocking {
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json("""{"count":1,"decisions":[${decision("d1")}]}""")
                "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answered","answer":"Allow once","rule":{"can":true,"text":"Make this a rule: when a session in sandbox asks \"Allow d1\", answer \"Allow once\" without asking me."}}""")
                "/v1/decisions/d1/rule" -> json("""{"sent":"Make this a rule: …","space":"sandbox"}""", 202)
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 }
        s.answerDecision(s.decisions.value.single(), 0).getOrThrow()
        val o = s.ruleOffers.value.single()
        assertEquals("sandbox", o.space)
        assertEquals("Allow once", o.answer)
        s.makeRule(o).getOrThrow()
        assertTrue(calls.any { it == """POST /v1/decisions/d1/rule {"answer":"Allow once"}""" })
        assertTrue("offered once", s.ruleOffers.value.isEmpty())
    }

    @Test fun anUndoThatWouldLoseWorkAsksFirst() = runBlocking {
        var forced = false
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/acts/r1/undo" -> if ("true" in r.body!!.utf8()) json("""{"act":{"id":"r1","line":"Opened notes fix.","state":"undone","undo":{"possible":false},"closing":"Closed it. Kept notes: 1 uncommitted change."},"closing":"Closed it. Kept notes: 1 uncommitted change.","sessions_ended":["t9"]}""").also { forced = true }
                    else json("""{"error":{"code":"held","message":"not undone: notes-fix (t9) has 1 uncommitted change.","sessions":[{"address":"t9","name":"notes-fix","why":"1 uncommitted change (notes.txt)"}]}}""", 409)
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.decisionsSupported.value == true }
        val held = s.undoAct("r1").exceptionOrNull()
        assertTrue("$held", held is ActHeld)
        assertEquals("1 uncommitted change (notes.txt)", (held as ActHeld).sessions.single().why)
        val r = s.undoAct("r1", force = true).getOrThrow()
        assertTrue(forced)
        assertTrue(s.acts.value["r1"]!!.undone)
        assertEquals("Closed it. Kept notes: 1 uncommitted change.", r.closing)
    }

    @Test fun anAnswerGoesToTheTowerAndTheCardHoldsUntilTheQueueSaysSo() = runBlocking {
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" && r.method == "GET" -> json("""{"decisions":[${decision("d1")}]}""")
                r.url.encodedPath == "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answered","answered":[{"session":"s1","question":"q1","status":"answered"}],"errors":[]}""")
                r.url.encodedPath == "/v1/decisions/d7/answer" -> json("""{"error":{"code":"stopped","message":"the typing stopped half way"}}""", 409)
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 }
        val d = s.decisions.value.single()
        s.answerDecision(d, 0).getOrThrow()
        assertTrue(calls.any { it.startsWith("""POST /v1/decisions/d1/answer {"choice":0,"label":""") })
        // The tower still lists it open for a moment (a state sent before the answer landed): the card doesn't offer its answers again.
        assertEquals("answered", s.decisions.value.single().state)
        assertFalse(s.decisions.value.single().open)
        // Words instead of an option.
        s.answerDecisionOther(d, "only the read").getOrThrow()
        assertTrue(calls.any { it == """POST /v1/decisions/d1/answer {"other":"only the read"}""" })
        // One the tower refuses stays open and says why.
        val refused = s.answerDecision(d.copy(id = "d7"), 1)
        assertTrue(refused.isFailure)
    }

    @Test fun anAnswerWithNoWayToTheMacSaysSoPlainly() {
        val away = "the Mac was out of reach. Tap your answer again when it's back."
        assertEquals(away, TowerSession.notIn(dev.herdertower.phone.api.UnreachableException("Can't reach the tower.", null, neverSent = true)))
        assertEquals("the dialog moved on", TowerSession.notIn(dev.herdertower.phone.api.TowerApiException(409, "changed", "the dialog moved on")))
    }

    /** Only what surely never arrived is called so. */
    @Test fun whatIsKnownOfAnAnswerThatFailed() {
        fun lost(cause: java.io.IOException, neverSent: Boolean = false) = dev.herdertower.phone.api.TowerClient.translate(cause, neverSent)
        fun api(status: Int) = dev.herdertower.phone.api.TowerApiException(status, "x", "why")
        val refused = java.net.ConnectException()
        for (e in listOf(api(409), api(401), lost(refused, neverSent = true), lost(java.net.SocketTimeoutException(), neverSent = true), IllegalStateException("Not paired."), DecisionOver("It was answered already."))) assertTrue("$e", TowerSession.neverWentIn(e))
        for (e in listOf(api(502), lost(java.net.SocketTimeoutException()), lost(java.io.IOException("unexpected end of stream")), lost(refused), kotlinx.serialization.SerializationException("no JSON"))) {
            assertFalse("$e", TowerSession.neverWentIn(e))
            assertEquals(TowerSession.UNSURE, TowerSession.notIn(e))
            assertEquals("a whole sentence", TowerSession.UNSURE, dev.herdertower.phone.ui.DecisionModel.notIn(TowerSession.notIn(e)))
        }
        // Asked for the card first, and that failed: nothing was sent.
        assertTrue(TowerSession.notReached(lost(java.net.SocketTimeoutException())).startsWith("the Mac was out of reach"))
    }

    /** The tower lists open decisions only: what was just answered is gone from its list, and the phone still says it went in. */
    @Test fun anAnswerThatWentInIsRememberedAndTheCardWaitsForTheTowerMeanwhile() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        var closed = false
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" && r.method == "GET" -> json(if (closed) """{"decisions":[${decision("d2")}]}""" else """{"decisions":[${decision("d1")},${decision("d2")}]}""")
                r.url.encodedPath == "/v1/decisions/d1/answer" -> { gate.await(5, java.util.concurrent.TimeUnit.SECONDS); closed = true; json("""{"ok":true,"id":"d1","state":"answered"}""") }
                r.url.encodedPath == "/v1/decisions/d2/answer" -> json("""{"error":{"code":"changed","message":"the dialog moved on"}}""", 409)
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        assertEquals(null, s.answeredHere.value)
        val d = s.decisions.value.first()
        val sent = async(Dispatchers.Default) { s.answerDecision(d, 0) }
        until(what = "sending") { s.decisions.value.first().sending }
        val mid = s.decisions.value.first()
        assertTrue("still in the queue, not to be answered again", mid.live && !mid.open)
        assertEquals("nothing is said before the tower has it", null, s.answeredHere.value)
        gate.countDown()
        sent.await().getOrThrow()
        assertEquals("d1" to d.options.first().label, s.answeredHere.value!!.let { it.decision.id to it.answer })
        // One that didn't go in isn't the last answer: its card says why.
        val two = s.decisions.value.first { it.id == "d2" }
        assertTrue(s.answerDecision(two, 0).isFailure)
        assertEquals("d1", s.answeredHere.value!!.decision.id)
        assertTrue(s.decisions.value.first { it.id == "d2" }.open)
    }

    /** A queue of [ids]; every answer that reaches the tower is counted in [calls]. [refuse]: ids whose answer it refuses. */
    private suspend fun queueOf(vararg ids: String, refuse: Map<String, MockResponse> = emptyMap(), card: (String) -> String = ::decision): TowerSession {
        val closed = CopyOnWriteArrayList<String>()
        extra = { r ->
            val id = r.url.encodedPath.removePrefix("/v1/decisions/").removeSuffix("/answer")
            when {
                r.url.encodedPath == "/v1/decisions" && r.method == "GET" -> json("""{"decisions":[${ids.filter { it !in closed }.joinToString(",") { card(it) }}]}""")
                r.url.encodedPath.endsWith("/answer") -> refuse[id] ?: run { closed += id; json("""{"ok":true,"id":"$id","state":"answered"}""") }
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == ids.size }
        return s
    }

    private fun sentAnswers() = calls.filter { it.startsWith("POST /v1/decisions/") }

    private fun TowerSession.soon(id: String, index: Int = 0, ms: Long = 60_000) =
        decisions.value.first { it.id == id }.let { answerSoon(it, index, it.options[index].label, ms) }

    /** The answer to the user's own question comes within the seconds of the Undo: the card asks what it asked, and what they tapped goes in, as on the Mac. */
    @Test fun anAnswerGoesInWhenTheUsersQuestionIsAnsweredMeanwhile() = runBlocking {
        val told = java.util.concurrent.atomic.AtomicBoolean()
        val s = queueOf("d1")
        val before = extra
        extra = { r ->
            if (told.get() && sentAnswers().isEmpty() && r.url.encodedPath == "/v1/decisions" && r.method == "GET") json("""{"decisions":[${askedBack("d1", "Yes.", 50, 90)}]}""")
            else before(r)
        }
        withContext(Dispatchers.Main) { s.soon("d1") }
        told.set(true)
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "answered") { s.decisions.value.single().news?.answer == "Yes." }
        withContext(Dispatchers.Main) { s.sendHeld() }
        until(what = "over") { s.heldAnswers.value.isEmpty() }
        assertEquals(1, sentAnswers().size)
        assertTrue(s.decisions.value.none { it.error != null })
    }

    /** "Allow once" on the phone, "Deny" on the Mac within the seconds of the Undo, and the session asks again: the tower opens the same card. */
    @Test fun anAnswerDoesNotGoToTheCardAskedAgainMeanwhile() = runBlocking {
        val again = java.util.concurrent.atomic.AtomicBoolean()
        val s = queueOf("d1")
        val before = extra
        extra = { r ->
            if (again.get() && r.url.encodedPath == "/v1/decisions" && r.method == "GET") json("""{"decisions":[${decision("d1").dropLast(1)},"count":2,"again":{"why":"Asked again: you answered No","at_ms":99}}]}""")
            else before(r)
        }
        withContext(Dispatchers.Main) { s.soon("d1") }
        again.set(true)
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "asked again") { s.decisions.value.single().again?.atMs == 99L }
        withContext(Dispatchers.Main) { s.sendHeld() }
        until(what = "over") { s.heldAnswers.value.isEmpty() }
        assertEquals(emptyList<String>(), sentAnswers())
        assertEquals("it was answered meanwhile and is asked again. Look again.", s.decisions.value.single().error)
    }

    /** Within those seconds the tower finds that nobody got the question they had put on the card: the card asks what it asked. */
    @Test fun anAnswerGoesInWhenAQuestionOfTheirsReachedNobodyMeanwhile() = runBlocking {
        val lost = java.util.concurrent.atomic.AtomicBoolean()
        val s = queueOf("d1")
        val before = extra
        fun card() = decision("d1").dropLast(1) + if (lost.get()) ""","again":{"why":"Your question \"is it tested?\" reached nobody (The tower isn't running). Asked","at_ms":99},"asked_back":[{"n":1,"words":"is it tested?","at_ms":50,"unreached":"The tower isn't running."}]}"""
            else ""","again":{"why":"Waiting for the answer to \"is it tested?\", asked","at_ms":50},"asked_back":[{"n":1,"words":"is it tested?","at_ms":50}]}"""
        extra = { r -> if (r.url.encodedPath == "/v1/decisions" && r.method == "GET") json("""{"decisions":[${card()}]}""") else before(r) }
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "their question is on it") { s.decisions.value.single().again?.atMs == 50L }
        withContext(Dispatchers.Main) { s.soon("d1") }
        lost.set(true)
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "nobody got it") { s.decisions.value.single().unheard }
        withContext(Dispatchers.Main) { s.sendHeld() }
        until(what = "over") { s.heldAnswers.value.isEmpty() }
        assertEquals(1, sentAnswers().size)
        assertTrue(s.decisions.value.none { it.error != null })
    }

    /** What the user typed isn't lost with an Undo, nor when it didn't go in. */
    @Test fun wordsTakenBackAreKeptToChange() = runBlocking {
        val s = queueOf("d1", refuse = mapOf("d1" to json("""{"error":{"code":"stopped","message":"the typing stopped half way"}}""", 409)))
        val d = s.decisions.value.single()
        withContext(Dispatchers.Main) { s.answerSoon(d, null, "Green, but darker", 60_000) }
        assertTrue(withContext(Dispatchers.Main) { s.takeBack() }!!.typed)
        assertEquals("Green, but darker", s.typedAnswers["d1"])
        withContext(Dispatchers.Main) { s.answerSoon(d, null, "Green, but darker", 60_000); s.sendHeld() }
        until(what = "refused") { s.decisions.value.single().error != null }
        assertEquals("Green, but darker", s.typedAnswers["d1"])
    }

    /** The card closed elsewhere within the seconds of the Undo: no card is left to find the words on. */
    @Test fun wordsForACardThatIsOverStayUntilTheyAreCopied() = runBlocking {
        val s = queueOf("d1", "d2", refuse = mapOf("d1" to json("""{"error":{"code":"closed","message":"it was answered already","state":"answered"}}""", 409)))
        val d = s.decisions.value.first { it.id == "d1" }
        val before = extra
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        extra = { r ->
            when {
                gone.get() && r.url.encodedPath == "/v1/decisions" && r.method == "GET" -> json("""{"decisions":[${decision("d2")}]}""")
                gone.get() && r.url.encodedPath == "/v1/decisions/d1" -> json("""{"decision":${decision("d1").replace("\"state\":\"open\"", "\"state\":\"answered\"")}}""")
                else -> before(r)
            }
        }
        withContext(Dispatchers.Main) { s.answerSoon(d, null, "Green, but darker", 60_000) }
        gone.set(true)
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "the card is gone") { s.stands("d1") == null }
        assertTrue("nothing is lost while it can be taken back", s.unsent.value.isEmpty())
        withContext(Dispatchers.Main) { s.sendHeld() }
        until(what = "the words are back") { s.unsent.value.isNotEmpty() }
        assertEquals("Green, but darker" to d.title, s.unsent.value.single().let { it.words to it.title })
        // The next answer takes the line above the card; the words stay.
        withContext(Dispatchers.Main) { s.soon("d2"); s.sendHeld() }
        until(what = "the next one is in") { s.answeredHere.value?.decision?.id == "d2" }
        assertEquals(1, s.unsent.value.size)
        s.unsentDone("d1")
        until(what = "copied") { s.unsent.value.isEmpty() }
    }

    /** While the card is open its own field has the words; once it goes there is nothing else. */
    @Test fun wordsThatWereRefusedShowOnlyOnceTheirCardIsGone() = runBlocking {
        val s = queueOf("d1", refuse = mapOf("d1" to json("""{"error":{"code":"stopped","message":"the typing stopped half way"}}""", 409)))
        val before = extra
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        extra = { r -> if (gone.get() && r.url.encodedPath == "/v1/decisions" && r.method == "GET") json("""{"decisions":[]}""") else before(r) }
        val d = s.decisions.value.single()
        withContext(Dispatchers.Main) { s.answerSoon(d, null, "Green, but darker", 60_000); s.sendHeld() }
        until(what = "refused") { s.decisions.value.single().error != null }
        delay(200)
        assertTrue(s.unsent.value.isEmpty())
        gone.set(true)
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "the words are there") { s.unsent.value.singleOrNull()?.words == "Green, but darker" }
    }

    private suspend fun TowerSession.setsAre(vararg sets: String) {
        val list = sets.map { dev.herdertower.phone.api.TowerJson.decodeFromString(dev.herdertower.phone.api.Question.serializer(), it) }
        withContext(Dispatchers.Main) { TowerSession::class.java.getDeclaredMethod("setQuestions", List::class.java, Boolean::class.javaPrimitiveType).also { it.isAccessible = true }.invoke(this@setsAre, list, true) }
    }

    /** Refused because the dialog was read again: the words belong to the new set then, and an answer to that one settles them. */
    @Test fun wordsForASetThatWasReadAgainGoAlongToTheNewOne() = runBlocking {
        fun set(id: String, question: String, more: String = "") = """{"id":"$id","session":"s1","kind":"claude-ask","title":"$question","status":"open","decision":"escalate","tabs":[{"title":"","question":"$question","options":[{"label":"Long"}],"allows_other":true}]$more}"""
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/questions" -> json("""{"questions":[${set("q1", "Which bed?")}]}""")
                "/v1/questions/q1/answer" -> json("""{"error":{"code":"changed","message":"the questions changed since they were shown"}}""", 409)
                "/v1/questions/q2/answer" -> json(set("q2", "Which bed for the beans?"))
                "/v1/decisions" -> json("""{"decisions":[]}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "its question") { s.questions.value.any { it.id == "q1" } }
        fun own(text: String) = listOf(dev.herdertower.phone.api.TabAnswer(0, dev.herdertower.phone.api.Choice.Own(text)))
        val before = s.questions.value.single()
        s.keepSet(s.questions.value.first { it.id == "q1" }, SetDraft(before.tabs, emptyMap(), mapOf(0 to "The one by the wall")))
        assertTrue(s.answerQuestion("q1", own("The one by the wall")).isFailure)
        val after = set("q2", "Which bed for the beans?", ""","replaces":"q1"""")
        s.setsAre(set("q1", "Which bed?"), after)
        s.setsAre(after)
        assertEquals("The one by the wall", s.setDraft("q2")!!.words[0])
        assertEquals("a page that still has the old id finds them", "q2", s.setsKept.value.now("q1"))
        s.answerQuestion("q2", own("The one by the wall")).getOrThrow()
        s.setsAre()
        delay(300)
        assertTrue("it went in", s.unsent.value.isEmpty())
    }

    /** The installed tower reads words given to a set first, and its reply doesn't say so: a question's card comes back, and what was picked is there. */
    @Test fun aSetWhoseWordsWereAQuestionCanBeAnsweredAgain() = runBlocking {
        val set = """{"id":"q1","session":"s1","kind":"claude-ask","title":"2 questions","status":"open","decision":"escalate","tabs":[{"title":"Beds","question":"Which bed?","options":[{"label":"Long"},{"label":"Round"}],"allows_other":true},{"title":"Paths","question":"What goes on them?","options":[{"label":"Bark"}],"allows_other":true}]}"""
        val asked = java.util.concurrent.atomic.AtomicBoolean()
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/questions" -> json("""{"questions":[$set]}""")
                "/v1/questions/q1/answer" -> json("""{"ok":true,"id":"q1","submitted":true}""")
                "/v1/decisions" -> json("""{"decisions":[{"id":"d1","kind":"question","title":"Which bed? (and 1 more)","state":"open","question_id":"q1"${if (asked.get()) ""","asked_back":[{"n":1,"words":"is bark dear?","at_ms":5}],"again":{"why":"Waiting for the answer to is bark dear?","at_ms":5}""" else ""}}]}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "its card") { s.questions.value.any { it.id == "q1" } && s.decisions.value.any { it.questionId == "q1" } }
        val tabs = s.questions.value.single().tabs
        s.keepSet(s.questions.value.first { it.id == "q1" }, SetDraft(tabs, mapOf(0 to setOf(1), 1 to emptySet()), mapOf(0 to "", 1 to "is bark dear?")))
        s.answerQuestion("q1", listOf(dev.herdertower.phone.api.TabAnswer(0, dev.herdertower.phone.api.Choice.Pick(1)), dev.herdertower.phone.api.TabAnswer(1, dev.herdertower.phone.api.Choice.Own("is bark dear?")))).getOrThrow()
        assertEquals("nobody knows yet", "is bark dear?", s.setDraft("q1")!!.words[1])
        assertEquals("answered", s.questions.value.single().status)
        asked.set(true)
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "it can be answered again") { s.questions.value.single().status == "open" }
        assertEquals("what was picked", setOf(1), s.setDraft("q1")!!.picks[0])
        assertNull("the question stands on the card", s.setDraft("q1")!!.words[1])
        // Answered then, and over.
        s.answerQuestion("q1", listOf(dev.herdertower.phone.api.TabAnswer(0, dev.herdertower.phone.api.Choice.Pick(1)), dev.herdertower.phone.api.TabAnswer(1, dev.herdertower.phone.api.Choice.Own("Bark it is")))).getOrThrow()
        s.setsAre()
        assertEquals(Fate.In, s.setsKept.value.fate("q1"))
        delay(200)
        assertTrue(s.unsent.value.isEmpty())
    }

    /** The tower took the answer and the connection broke before it said so. [answer]: what its card says it was answered with then, null while it is open; "answering" until [read]. */
    private suspend fun replyLost(answer: String?, by: String = "phone:d_test", read: () -> Boolean = { true }): TowerSession {
        val s = queueOf("d1", "d2")
        val before = extra
        val sent = java.util.concurrent.atomic.AtomicBoolean()
        extra = { r ->
            val over = sent.get() && answer != null
            when (r.url.encodedPath) {
                "/v1/decisions/d1/answer" -> { sent.set(true); MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() }
                "/v1/decisions" -> if (over && r.method == "GET") json("""{"decisions":[${decision("d2")}]}""") else before(r)
                "/v1/decisions/d1" -> json("""{"decision":${decision("d1").replace("\"state\":\"open\"", if (over && !read()) "\"state\":\"answering\"" else if (over) "\"state\":\"answered\",\"by\":\"$by\",\"answer\":\"$answer\"" else "\"state\":\"open\"")}}""")
                else -> before(r)
            }
        }
        return s
    }

    /** "Your answer wasn't sent" for one that is in would have the user give it again, or worry. */
    @Test fun anAnswerWhoseReplyWasLostIsNotCalledUnsent() = runBlocking {
        val read = java.util.concurrent.atomic.AtomicBoolean()
        val s = replyLost("Green, but darker", read = read::get)
        val said = CopyOnWriteArrayList<Unsent>()
        val watch = s.scope.launch { s.unsent.collect { said += it } }
        val d = s.decisions.value.first { it.id == "d1" }
        onMain { s.answerSoon(d, null, "Green, but darker", 60_000); s.sendHeld() }
        // Its card is gone, and the tower still reads the words: nobody knows, and nothing is said.
        until(what = "sent") { s.heldAnswers.value.isEmpty() }
        onMain { s.refreshLists() }
        until(what = "its card is gone") { s.stands("d1") == null }
        delay(200)
        read.set(true)
        until(what = "the tower says it is in") { s.answeredHere.value?.let { it.decision.id == "d1" && it.answer == "Green, but darker" && it.over == null } == true }
        delay(300)
        assertEquals("never said, not for a moment", emptyList<Unsent>(), said.toList())
        assertNull(s.typedAnswers["d1"])
        watch.cancel()
    }

    @Test fun whatNobodyKnowsIsSaidSo() = runBlocking {
        // Somebody else was first: then it is known that it isn't in.
        val mac = replyLost("Blue", by = "mac")
        onMain { mac.answerSoon(mac.decisions.value.first { it.id == "d1" }, null, "Green, but darker", 60_000); mac.sendHeld() }
        until(what = "it isn't in") { mac.unsent.value.isEmpty() && mac.heldAnswers.value.isEmpty() }
        onMain { mac.refreshLists() }
        until(what = "it isn't in") { mac.unsent.value.singleOrNull()?.fate == Fate.Refused }
        assertEquals("Green, but darker", mac.unsent.value.single().words)
        // Answered from a phone, with other words as far as the tower tells.
        val other = replyLost("Something")
        onMain { other.answerSoon(other.decisions.value.first { it.id == "d1" }, null, "Green, but darker", 60_000); other.sendHeld() }
        until(what = "sent") { other.heldAnswers.value.isEmpty() }
        onMain { other.refreshLists() }
        until(what = "nobody knows") { other.unsent.value.singleOrNull()?.fate == Fate.Unknown }
    }

    /** Its card still waits: the user can answer again, and reads why. */
    @Test fun aLostReplyIsNoReasonWhileNobodyKnows() = runBlocking {
        val s = replyLost(null)
        val errors = CopyOnWriteArrayList<String>()
        val watch = s.scope.launch { s.decisions.collect { l -> l.first { it.id == "d1" }.error?.let { errors += it } } }
        onMain { s.answerSoon(s.decisions.value.first { it.id == "d1" }, null, "Green, but darker", 60_000); s.sendHeld() }
        until(what = "it still waits") { errors.lastOrNull()?.startsWith("the connection broke") == true }
        assertEquals("before the tower was asked", TowerSession.UNSURE, errors.first())
        assertEquals("Green, but darker", s.typedAnswers["d1"])
        assertTrue(s.unsent.value.isEmpty())
        watch.cancel()
    }

    /** Pressed again after a lost reply, the tower says "answered already": by the first try. */
    @Test fun theSecondTryOfAnAnswerThatWasInIsNoFailure() = runBlocking {
        val s = queueOf("d1", "d2", refuse = mapOf("d1" to json("""{"error":{"code":"closed","message":"it was answered already","state":"answered"}}""", 409)))
        val before = extra
        extra = { r ->
            if (r.url.encodedPath == "/v1/decisions/d1") json("""{"decision":${decision("d1").replace("\"state\":\"open\"", "\"state\":\"answered\",\"by\":\"phone:d_test\",\"answer\":\"Allow once\"")}}""") else before(r)
        }
        val d = s.decisions.value.first { it.id == "d1" }
        onMain { s.answerSoon(d, 0, "Allow once", 60_000); s.sendHeld() }
        until(what = "sent") { s.heldAnswers.value.isEmpty() && s.answeredHere.value != null }
        assertNull("not: answered on another screen", s.answeredHere.value!!.over)
    }

    /** "Yes, but is it backed up?" was the user's question on the card. They tap Yes, and the Mac has just said No: that question is no Yes. */
    @Test fun anOldQuestionWithTheSameWordIsNotTheirAnswer() = runBlocking {
        val old = java.util.concurrent.atomic.AtomicReference("")
        fun asked() = ""","asked_back":[{"n":1,"words":"${old.get()}","at_ms":5,"answer":"It is.","answered_ms":6}]}"""
        fun open() = decision("d1").replace("Allow once", "Yes").dropLast(1) + asked()
        val over = java.util.concurrent.atomic.AtomicBoolean()
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions" -> json(if (over.get()) """{"decisions":[]}""" else """{"decisions":[${open()}]}""")
                "/v1/decisions/d1/answer" -> { over.set(true); json("""{"error":{"code":"closed","message":"it was answered already","state":"answered"}}""", 409) }
                "/v1/decisions/d1" -> json("""{"decision":${if (over.get()) open().replace("\"state\":\"open\"", "\"state\":\"answered\",\"by\":\"mac\",\"answer\":\"No\"") else open()}}""")
                else -> null
            }
        }
        for ((typed, words) in listOf(false to "Yes, but is it backed up?", true to "Yes, but is it backed up?", false to "Yes", true to "Yes")) {
            old.set(words)
            over.set(false)
            val s = session(voice = false)
            s.setForeground(true)
            until(what = "the queue") { s.decisions.value.size == 1 }
            onMain { s.answerSoon(s.decisions.value.single(), 0.takeIf { !typed }, "Yes", 60_000); s.sendHeld() }
            until(what = "sent") { s.heldAnswers.value.isEmpty() && s.answeredHere.value != null }
            assertEquals("typed: $typed, before: $words", "It was answered already, on another screen or in its session.", s.answeredHere.value!!.over)
        }
    }

    /** While the tower types an answer into its session the card is still open on it, and says by whom the answer is: "it didn't go in" would have the user send it twice. */
    @Test fun anOpenCardIsNoProofWhileTheTowerMayStillType() = runBlocking {
        val (s, typed) = typing(typingMs = 60_000)
        typed.set(true)
        until(9_000, "it is in") { s.answeredHere.value?.let { it.decision.id == "d1" && it.over == null } == true }
    }

    /** The card was read once more before the answer went out, and that took its time: what the tower has to type with counts from the answer on. */
    @Test fun theWaitForAnAnswerBeginsWhenItGoesOut() = runBlocking {
        queueOf("d1", "d2")
        val others = extra
        val went = java.util.concurrent.atomic.AtomicLong()
        val card = decision("d9")
        val began = card.dropLast(1) + ""","by":"phone:d_test"}"""
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions/d9/answer" -> { went.set(System.currentTimeMillis()); MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() }
                "/v1/decisions/d9" -> when {
                    went.get() == 0L -> { Thread.sleep(2_600); json("""{"decision":$card}""") }
                    System.currentTimeMillis() - went.get() < 1_500 -> json("""{"decision":$began}""")
                    else -> json("""{"decision":${card.replace("\"state\":\"open\"", "\"state\":\"answered\",\"by\":\"phone:d_test\",\"answer\":\"Mine\"")}}""")
                }
                else -> others(r)
            }
        }
        val s = session(voice = false, timing = StreamTiming(typingMs = 3_000))
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 && s.current() }
        val fates = CopyOnWriteArrayList<Fate>()
        val watch = s.scope.launch { s.unsent.collect { l -> fates += l.map { it.fate } } }
        val d9 = dev.herdertower.phone.api.TowerJson.decodeFromString(dev.herdertower.phone.api.Decision.serializer(), card)
        onMain { s.answerSoon(d9, null, "Mine", 60_000); s.sendHeld() }
        until(9_000, "it is in") { s.answeredHere.value?.let { it.decision.id == "d9" && it.answer == "Mine" && it.over == null } == true }
        assertFalse("never called unsent: $fates", Fate.Refused in fates)
        watch.cancel()
    }

    /** A tower that is just starting again says nothing about an answer: it is asked once more. */
    @Test fun aTowerThatCantSayYetIsAskedAgain() = runBlocking {
        val s = replyLost("Green, but darker")
        val before = extra
        val asked = java.util.concurrent.atomic.AtomicInteger()
        extra = { r ->
            if (r.url.encodedPath != "/v1/decisions/d1") before(r) else when (asked.incrementAndGet()) {
                1 -> json("""{"error":{"code":"starting","message":"one moment"}}""", 503)
                2 -> json("{\"decision\":")
                else -> before(r)
            }
        }
        onMain { s.answerSoon(s.decisions.value.first { it.id == "d1" }, null, "Green, but darker", 60_000); s.sendHeld() }
        until(what = "sent") { s.heldAnswers.value.isEmpty() }
        onMain { s.refreshLists() }
        until(9_000, "it is in") { s.answeredHere.value?.let { it.decision.id == "d1" && it.over == null } == true }
        assertTrue(s.unsent.value.isEmpty())
    }

    /** Words for a merge card's PRs whose reply is lost can be there: "Couldn't send it" would have the user send them twice. */
    @Test fun wordsForPrsWhoseReplyIsLostAreNotCalledUnsent() = runBlocking {
        val said = CopyOnWriteArrayList<String>()
        val kept = CopyOnWriteArrayList<Boolean>()
        for ((at, reply) in listOf(MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build(), json("""{"error":{"code":"no_session","message":"nobody works on it"}}""", 409)).withIndex()) {
            val s = queueOf("d1", refuse = mapOf("d1" to reply))
            until(what = "connected") { s.current() }
            val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) { said += it }
            onMain { host.askMore(s.decisions.value.single(), "Add a test.", null) { kept += it } }
            until(what = "said") { kept.size == at + 1 && said.size == at + 1 }
        }
        assertEquals(listOf("The connection broke, so it isn't known yet whether your words got there. The card shows them if they did.", "Couldn't send it: nobody works on it"), said.toList())
        assertEquals("the field keeps them", listOf(false, false), kept.toList())
    }

    /** Two answers typed for one card, both without a reply: each has its own line, and "Tap your answer again" isn't said while the second can be in. */
    @Test fun twoAnswersInDoubtAreBothKept() = runBlocking {
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        queueOf("d1", "d2")
        val others = extra
        val over = decision("d1", state = "answered").dropLast(1) + ""","by":"phone:p9","answer":"Blue"}"""
        // (With a phone's name on it one can be typed in just now: open says "not in" only after three seconds.)
        val typing = decision("d1").dropLast(1) + ""","by":"phone:p9"}"""
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions/d1/answer" -> MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                "/v1/decisions" -> if (gone.get() && r.method == "GET") json(cards(decision("d2"))) else others(r)
                // (Open for the first one's check; later over, by a phone, with neither.)
                "/v1/decisions/d1" -> json("""{"decision":${if (gone.get()) over else typing}}""")
                else -> others(r)
            }
        }
        val s = session(voice = false, timing = StreamTiming(typingMs = 3_000))
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 && s.current() }
        val card = s.decisions.value.first { it.id == "d1" }
        onMain { s.answerWords(card, "Green") }
        delay(2_000)
        onMain { s.answerWords(card, "Green, but darker") }
        onMain { s.answerWords(card, "Green, but darker ") }
        val said = CopyOnWriteArrayList<String?>()
        val watch = s.scope.launch { s.decisions.collect { l -> l.firstOrNull { it.id == "d1" }?.let { said += it.error } } }
        // The first one's check is over by then, the second's not.
        delay(2_000)
        assertEquals("the second can still be in", setOf<String?>(TowerSession.UNSURE), said.toSet())
        gone.set(true)
        onMain { s.refreshLists() }
        until(9_000, "both lines") { s.unsent.value.size == 2 }
        assertEquals("the same words but for a space are one line", listOf("Green" to Fate.Refused, "Green, but darker" to Fate.Unknown), s.unsent.value.map { it.words.trim() to it.fate })
        assertEquals("a line of its own each", 2, s.unsent.value.map { it.line }.toSet().size)
        onMain { s.unsentDone("d1", "Green") }
        until(what = "one put away") { s.unsent.value.map { it.words.trim() } == listOf("Green, but darker") }
        watch.cancel()
    }

    /** A failed task tried again that fails again at once: the try was in, and its card says why it is back. */
    @Test fun aCardAskedAnewDoesNotSayThatTheConnectionBroke() = runBlocking {
        val sent = java.util.concurrent.atomic.AtomicBoolean()
        queueOf("d1", "d2")
        val others = extra
        val anew = decision("d1").dropLast(1) + ""","by":"phone:d_test","again":{"why":"It failed again","at_ms":70}}"""
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions/d1/answer" -> { sent.set(true); MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() }
                "/v1/decisions" -> if (sent.get() && r.method == "GET") json(cards(anew, decision("d2"))) else others(r)
                "/v1/decisions/d1" -> json("""{"decision":${if (sent.get()) anew else decision("d1")}}""")
                else -> others(r)
            }
        }
        val s = session(voice = false, timing = StreamTiming(typingMs = 800))
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 && s.current() }
        assertTrue(onMain { s.answerTapped(s.decisions.value.first { it.id == "d1" }, 0) }.isFailure)
        onMain { s.refreshLists() }
        until(what = "the card without it") { s.decisions.value.firstOrNull { it.id == "d1" }?.let { it.error == null && it.again != null } == true }
        delay(1_500)
        assertNull("nor later", s.decisions.value.first { it.id == "d1" }.error)
        assertTrue(s.unsent.value.isEmpty())
    }

    /** Another answer from a phone came to nothing before: that name says nothing of this one. Open for longer than any typing takes, it isn't in. */
    @Test fun anOldNameOnAnOpenCardIsNoSign() = runBlocking {
        val (s, _) = typing(typingMs = 7_500, before = ""","by":"phone:d_test"""")
        until(4_000, "not in") { s.decisions.value.first { it.id == "d1" }.error?.startsWith("the connection broke") == true }
    }

    /** An answer to d1 whose reply is lost, asked about three times so far while the tower may be typing it. [before]: what its card said before. */
    private suspend fun typing(typingMs: Long, before: String = ""): Pair<TowerSession, java.util.concurrent.atomic.AtomicBoolean> {
        val typed = java.util.concurrent.atomic.AtomicBoolean()
        val old = decision("d1").dropLast(1) + "$before}"
        val began = decision("d1").dropLast(1) + ""","by":"phone:d_test"}"""
        queueOf("d1", "d2")
        val others = extra
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions/d1/answer" -> MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                "/v1/decisions/d1" -> json("""{"decision":${if (typed.get()) decision("d1").replace("\"state\":\"open\"", "\"state\":\"answered\",\"by\":\"phone:d_test\",\"answer\":\"Allow once\"") else began}}""")
                "/v1/decisions" -> json("""{"decisions":[$old,${decision("d2")}]}""")
                else -> others(r)
            }
        }
        val s = session(voice = false, timing = StreamTiming(typingMs = typingMs))
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 && s.current() }
        calls.clear()
        onMain { s.answerSoon(s.decisions.value.first { it.id == "d1" }, 0, "Allow once", 60_000); s.sendHeld() }
        // (At once, after two seconds, and four more.)
        until(9_000, "asked, and asked again") { calls.count { it.startsWith("GET /v1/decisions/d1") } >= 3 }
        assertEquals(TowerSession.UNSURE, s.decisions.value.first { it.id == "d1" }.error)
        return s to typed
    }

    /** A blocked card's own answer goes to its question, and there the tower puts no name on the card before it types: a card without one is no sign. */
    @Test fun aBlockedCardWithoutANameIsNoSign() = runBlocking {
        val card = java.util.concurrent.atomic.AtomicReference(""""state":"open"""")
        val s = setTyped { MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() }
        val before = extra
        extra = { r ->
            if (r.url.encodedPath == "/v1/decisions/d1" && r.method == "GET") json("""{"decision":{"id":"d1","kind":"question","title":"Which bed?","question_id":"q1",${card.get()}}}""") else before(r)
        }
        val set = TowerSession.SetAnswer(s.questions.value.single(), listOf(dev.herdertower.phone.api.TabAnswer(0, dev.herdertower.phone.api.Choice.Pick(0))))
        calls.clear()
        onMain { s.answerSoon(s.decisions.value.single(), null, "Long", 60_000, set); s.sendHeld() }
        until(9_000, "asked three times") { calls.count { it.startsWith("GET /v1/decisions/d1") } >= 3 }
        assertEquals(1, calls.count { it.startsWith("POST /v1/questions/q1/answer") })
        delay(300)
        assertEquals(TowerSession.UNSURE, s.decisions.value.single().error)
        card.set(""""state":"answered","by":"","answer":"Long"""")
        until(9_000, "it is in") { s.answeredHere.value?.let { it.decision.id == "d1" && it.answer == "Long" && it.over == null } == true }
    }

    /** "Allow once" is tapped and nobody knows whether it is in, so they type something else, which comes to nothing. The first turns out to be in: what they typed is still theirs. */
    @Test fun wordsTypedWhileAnAnswerIsInDoubtStay() = runBlocking {
        for (code in listOf("closed", "stopped", "")) {
            val over = java.util.concurrent.atomic.AtomicBoolean()
            queueOf("d1", "d2")
            val others = extra
            extra = { r ->
                when (r.url.encodedPath) {
                    "/v1/decisions/d1/answer" ->
                        if ("Keep it" in calls.last { it.startsWith("POST /v1/decisions/d1/answer") } && code.isNotEmpty()) json("""{"error":{"code":"$code","message":"its answer is going in","state":"answering"}}""", 409)
                        else MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                    "/v1/decisions/d1" -> json("""{"decision":${decision("d1").replace("\"state\":\"open\"", if (over.get()) "\"state\":\"answered\",\"by\":\"phone:d_test\",\"answer\":\"Allow once\"" else "\"state\":\"open\",\"by\":\"phone:d_test\"")}}""")
                    "/v1/decisions" -> if (over.get()) json("""{"decisions":[${decision("d2")}]}""") else others(r)
                    else -> others(r)
                }
            }
            val s = session(voice = false)
            s.setForeground(true)
            until(what = "the queue") { s.decisions.value.size == 2 && s.current() }
            val d = s.decisions.value.first { it.id == "d1" }
            onMain { s.soon("d1"); s.sendHeld() }
            until(what = "$code: in doubt") { s.heldAnswers.value.isEmpty() && s.decisions.value.any { it.error == TowerSession.UNSURE } }
            onMain { s.answerSoon(d, null, "Keep it", 60_000); s.sendHeld() }
            until(what = "$code: sent too") { s.heldAnswers.value.isEmpty() }
            over.set(true)
            onMain { s.refreshLists() }
            until(9_000, "$code: the first is in") { s.answeredHere.value?.let { it.decision.id == "d1" && it.answer == "Allow once" && it.over == null } == true }
            until(9_000, "$code: a line for the other") { s.unsent.value.isNotEmpty() }
            assertEquals(code, "Keep it", s.unsent.value.single().words)
            assertEquals(code, "Keep it", s.typedAnswers["d1"])
        }
    }

    /** The first never came: the words sent after it are still asked about, and the card says "Tap your answer again" only once those aren't in either. */
    @Test fun whatBecameOfTheFirstAnswerIsNotSaidOfTheSecond() = runBlocking {
        val broke = { s: TowerSession -> s.decisions.value.first { it.id == "d1" }.error?.startsWith("the connection broke") == true }
        // The second didn't come either; or the card is answered from a phone, with neither: nobody knows of the second.
        for ((by, fate) in listOf(null to Fate.Refused, "phone:d_test" to Fate.Unknown)) {
            val s = replyLost(null)
            val over = java.util.concurrent.atomic.AtomicBoolean()
            val before = extra
            extra = { r ->
                if (over.get() && r.url.encodedPath == "/v1/decisions" && r.method == "GET") json("""{"decisions":[${decision("d2")}]}""")
                else if (over.get() && by != null && r.url.encodedPath == "/v1/decisions/d1") json("""{"decision":${decision("d1").replace("\"state\":\"open\"", "\"state\":\"answered\",\"by\":\"$by\",\"answer\":\"Something\"")}}""")
                else before(r)
            }
            onMain { s.soon("d1"); s.sendHeld() }
            until(what = "in doubt") { s.heldAnswers.value.isEmpty() && s.decisions.value.any { it.error == TowerSession.UNSURE } }
            // (The first is known two seconds after it broke off, the second as long after that one.)
            delay(1_400)
            onMain { s.answerSoon(s.decisions.value.first { it.id == "d1" }, null, "Keep it", 60_000); s.sendHeld() }
            until(what = "in doubt too") { s.heldAnswers.value.isEmpty() && !broke(s) }
            // The first one is known by then not to be in. To tap again now could undo the second.
            delay(1_200)
            assertFalse("nothing is said while the second can be in", broke(s))
            if (by == null) until(what = "neither is in") { broke(s) }
            over.set(true)
            onMain { s.refreshLists() }
            until(what = "$fate: its line") { s.unsent.value.isNotEmpty() }
            assertEquals("Keep it" to fate, s.unsent.value.single().let { it.words to it.fate })
        }
    }

    /** The first answer got there after all, or is still on its way: other words are refused, and the card says something new just before or after that. They stay. */
    @Test fun wordsRefusedForTheFirstAnswerStay() = runBlocking {
        val why = "Not sent: your first answer reached beds after all. Send it again if you still want it."
        fun back(at: Int) = """"again":{"why":"Your answer didn't reach the session: it was busy","at_ms":$at},"back":{"why":"Your answer didn't reach the session: it was busy","at_ms":$at}"""
        for (early in listOf(false, true)) {
            val at = java.util.concurrent.atomic.AtomicInteger(5)
            queueOf("d1", "d2")
            val others = extra
            val refuses = java.util.concurrent.atomic.AtomicBoolean(true)
            extra = { r ->
                val new = if (at.get() > 5) ""","options":[{"label":"Allow once"},{"label":"No"},{"label":"Keep it"}]""" else ""
                val card = decision("d1").replace(Regex(""","options":\[.*?]""")) { new.ifEmpty { it.value } }.dropLast(1) + ",${back(at.get())}}"
                when (r.url.encodedPath) {
                    "/v1/decisions/d1/answer" -> if (refuses.get()) { if (early) { at.set(9); Thread.sleep(500) }; json("""{"error":{"code":"changed","message":"$why"}}""", 409) } else others(r)
                    "/v1/decisions/d1" -> json("""{"decision":$card}""")
                    "/v1/decisions" -> if (refuses.get() || sentAnswers().size < 2) json("""{"decisions":[$card,${decision("d2")}]}""") else others(r)
                    else -> others(r)
                }
            }
            calls.clear()
            val s = session(voice = false)
            s.setForeground(true)
            until(what = "the queue") { s.decisions.value.size == 2 && s.current() }
            assertNull("it never was on hold", s.decisions.value.first { it.id == "d1" }.fromHold)
            onMain { s.answerSoon(s.decisions.value.first { it.id == "d1" }, null, "Keep it", 60_000); s.sendHeld() }
            if (early) { delay(150); onMain { s.refreshLists() } }
            until(what = "refused") { s.heldAnswers.value.isEmpty() }
            at.set(9)
            onMain { s.refreshLists() }
            until(what = "$early: the card says something new") { s.decisions.value.first { it.id == "d1" }.let { it.again?.atMs == 9L && it.options.last().label == "Keep it" } }
            delay(200)
            assertEquals("$early", "Keep it", s.typedAnswers["d1"])
            assertEquals("$early: as it is", why, dev.herdertower.phone.ui.DecisionModel.notIn(s.decisions.value.first { it.id == "d1" }.error!!))
            assertTrue("$early", s.unsent.value.isEmpty() && s.answeredHere.value == null)
            // Sent again, it goes in.
            refuses.set(false)
            onMain { s.answerSoon(s.decisions.value.first { it.id == "d1" }, null, "Keep it", 60_000); s.sendHeld() }
            until(what = "$early: in") { s.typedAnswers["d1"] == null && s.answeredHere.value?.answer == "Keep it" }
            assertEquals(2, sentAnswers().size)
        }
    }

    /** The same on the page of a set: what was given stays. */
    @Test fun whatWasGivenToASetStaysWhenItIsRefusedForTheFirst() = runBlocking {
        val why = "Not sent: your first answer is still on its way into beds."
        for (early in listOf(false, true)) {
            val at = java.util.concurrent.atomic.AtomicInteger(5)
            val s = setTyped { if (early) { at.set(9); Thread.sleep(500) }; json("""{"error":{"code":"changed","message":"$why"}}""", 409) }
            val before = extra
            extra = { r ->
                if (r.url.encodedPath == "/v1/decisions" && r.method == "GET") json("""{"decisions":[{"id":"d1","kind":"question","title":"Which bed?","space":"garden","state":"open","question_id":"q1","options":[{"label":"Long"}],"again":{"why":"Your answer didn't reach the session","at_ms":${at.get()}},"back":{"why":"Your answer didn't reach the session","at_ms":${at.get()}}}]}""")
                else before(r)
            }
            onMain { s.refreshLists() }
            until(what = "the card came back") { s.decisions.value.single().again?.atMs == 5L }
            val sent = async(Dispatchers.Main) { s.answerQuestion("q1", ownWords("The one by the wall")) }
            if (early) { delay(150); onMain { s.refreshLists() } }
            assertTrue(sent.await().isFailure)
            at.set(9)
            onMain { s.refreshLists() }
            until(what = "$early: something new") { s.decisions.value.single().again?.atMs == 9L }
            s.setsAre(bedSet)
            delay(200)
            assertEquals("$early", "The one by the wall" to emptySet<Int>(), s.setDraft("q1")!!.let { it.words[0] to it.unread })
            assertEquals("$early: it can be sent again", "open" to Fate.Refused, s.questions.value.single().status to s.setsKept.value.fate("q1"))
        }
    }

    /** What the app posts, as a list. */
    private class Posted : DecisionNotices.Out {
        val said = CopyOnWriteArrayList<String>()
        val here = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        /** The cards it said on that an answer failed. */
        val cards = CopyOnWriteArrayList<dev.herdertower.phone.api.Decision>()
        override fun post(d: dev.herdertower.phone.api.Decision) { here += d.id }
        override fun cancel(id: String) { here -= id; said += "gone" }
        override fun active(): Set<String> = here.toSet()
        override fun failed(d: dev.herdertower.phone.api.Decision, why: String) { here += d.id; cards += d; said += dev.herdertower.phone.ui.DecisionModel.said("Couldn't answer", why) }
    }
    private fun TowerSession.posts(): Posted = Posted().also { out ->
        val seen = object : DecisionNotices.Seen { override fun load() = emptyList<String>(); override fun save(ids: List<String>) {} }
        TowerSession::class.java.getDeclaredField("decisionNotices").also { it.isAccessible = true }.set(this, DecisionNotices({ true }, out, seen))
        out.here += "d1"
    }
    private val quietCard = decision("d1").dropLast(1) + ""","scores":{"risk":"low"},"does":[]}"""
    private val away = "Couldn't answer: the Mac was out of reach. Tap your answer again when it's back."

    /** An answer tapped on a notification: the card is read first. Until the answer itself is on its way it surely isn't in. */
    @Test fun aNotificationsAnswerThatNeverWentOutIsCalledSo() = runBlocking {
        val s = queueOf("d1") { quietCard }
        val out = s.posts()
        val before = extra
        // The card's own reading breaks off.
        extra = { r -> if (r.url.encodedPath == "/v1/decisions/d1") MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() else before(r) }
        onMain { s.answerFromNotice("d1", "Allow once") }
        assertEquals(listOf(away), out.said)
        // Or takes longer than a notification's button has.
        extra = { r -> if (r.url.encodedPath == "/v1/decisions/d1") { Thread.sleep(700); json("""{"decision":$quietCard}""") } else before(r) }
        onMain { s.answerFromNotice("d1", "Allow once", withinMs = 200) }
        assertEquals(listOf(away, away), out.said)
        delay(900)
        assertEquals("and nothing goes out later", emptyList<String>(), sentAnswers())
        // It can be tapped again.
        extra = { r -> if (r.url.encodedPath == "/v1/decisions/d1") json("""{"decision":$quietCard}""") else before(r) }
        onMain { s.answerFromNotice("d1", "Allow once") }
        assertEquals(1, sentAnswers().size)
        assertEquals("gone", out.said.last())
    }

    /** The app is away and its queue empty: the notification keeps the card that was read for the answer, and its answers to tap again. */
    @Test fun aNotificationsFailureKeepsItsCard() = runBlocking {
        val s = session(voice = false)
        val out = s.posts()
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions/d1" -> json("""{"decision":$quietCard}""")
                "/v1/decisions/d1/answer" -> json("""{"error":{"code":"busy","message":"beds is typing"}}""", 409)
                else -> null
            }
        }
        // (The tower said "answering" meanwhile, so it went away: the refusal is said all the same.)
        out.here.clear()
        onMain { s.answerFromNotice("d1", "Allow once") }
        assertEquals("Couldn't answer: beds is typing", out.said.last())
        assertEquals("Allow d1" to listOf("Allow once", "No"), out.cards.last().let { it.title to it.options.map { o -> o.label } })
        // The card couldn't be read either: no answers to tap on it, so it doesn't speak of them.
        extra = { r -> if (r.url.encodedPath == "/v1/decisions/d1") MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() else null }
        onMain { s.answerFromNotice("d1", "Allow once") }
        assertEquals("Couldn't answer: the Mac was out of reach. Open the app to answer.", out.said.last())
        assertTrue(out.cards.last().options.isEmpty())
    }

    /** The app was opened meanwhile, which takes its notifications away: none comes back over it, the card says why. */
    @Test fun aNotificationsFailureIsSaidOnTheCardOnScreen() = runBlocking {
        val s = queueOf("d1", refuse = mapOf("d1" to json("""{"error":{"code":"busy","message":"beds is typing"}}""", 409)))
        val out = s.posts()
        out.here.clear()
        val before = extra
        extra = { r -> if (r.url.encodedPath == "/v1/decisions/d1") json("""{"decision":$quietCard}""") else before(r) }
        onMain { s.answerFromNotice("d1", "Allow once") }
        until(what = "the card says it") { s.decisions.value.single().error == "beds is typing" }
        extra = { r -> if (r.url.encodedPath == "/v1/decisions/d1") MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() else before(r) }
        onMain { s.answerFromNotice("d1", "Allow once") }
        assertEquals(emptyList<String>(), out.said.toList())
        assertTrue(out.here.isEmpty())
    }

    /** On screen with its card on no list (the queue isn't read yet, or its space is muted): then only a notification can say it. */
    @Test fun aNotificationsFailureIsNeverSilent() = runBlocking {
        val s = queueOf("d2")
        val out = s.posts()
        out.here.clear()
        val before = extra
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions/d1" -> json("""{"decision":$quietCard}""")
                "/v1/decisions/d1/answer" -> json("""{"error":{"code":"busy","message":"beds is typing"}}""", 409)
                else -> before(r)
            }
        }
        onMain { s.answerFromNotice("d1", "Allow once") }
        assertEquals("Couldn't answer: beds is typing", out.said.lastOrNull())
    }

    /** It is on its way when the notification's time is up: that goes on, and a second tap sends nothing. */
    @Test fun aNotificationsAnswerGoesOnAfterItsTime() = runBlocking {
        val s = queueOf("d1")
        val out = s.posts()
        val before = extra
        val gate = java.util.concurrent.CountDownLatch(1)
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/decisions/d1" -> json("""{"decision":$quietCard}""")
                "/v1/decisions/d1/answer" -> { gate.await(5, TimeUnit.SECONDS); before(r) }
                else -> before(r)
            }
        }
        onMain { s.answerFromNotice("d1", "Allow once", withinMs = 600) }
        assertEquals(listOf(TowerSession.UNSURE), out.said)
        onMain { s.answerFromNotice("d1", "No", withinMs = 600) }
        gate.countDown()
        until(what = "it is in") { out.said.last() == "gone" }
        assertEquals(1, sentAnswers().size)
    }

    /** Its reply is lost: the tower is asked, and the card and the notification say what it says. */
    @Test fun aNotificationsAnswerIsAskedAfterToo() = runBlocking {
        suspend fun lost(state: String): Pair<TowerSession, Posted> {
            val s = queueOf("d1", "d2") { if (it == "d1") quietCard else decision(it) }
            val out = s.posts()
            val before = extra
            val sent = java.util.concurrent.atomic.AtomicBoolean()
            extra = { r ->
                val over = sent.get() && "open" !in state
                when (r.url.encodedPath) {
                    "/v1/decisions/d1" -> json("""{"decision":${if (over) quietCard.replace("\"state\":\"open\"", state) else quietCard}}""")
                    "/v1/decisions/d1/answer" -> { sent.set(true); MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() }
                    "/v1/decisions" -> if (over) json("""{"decisions":[${decision("d2")}]}""") else before(r)
                    else -> before(r)
                }
            }
            onMain { s.answerFromNotice("d1", "Allow once") }
            assertEquals(TowerSession.UNSURE, out.said.first { it != "gone" })
            onMain { s.refreshLists() }
            return s to out
        }
        val (open, on) = lost("\"state\":\"open\"")
        until(what = "the card says it") { open.decisions.value.first { it.id == "d1" }.error == "the connection broke. Tap your answer again." }
        until(what = "the notification too") { on.said.last() == "Couldn't answer: the connection broke. Tap your answer again." }
        delay(200)
        assertTrue("the card says it", open.unsent.value.isEmpty())
        val (inside, gone) = lost("\"state\":\"answered\",\"by\":\"phone:d_test\",\"answer\":\"Allow once\"")
        until(what = "it is in") { inside.answeredHere.value?.let { it.decision.id == "d1" && it.over == null } == true }
        assertEquals("gone", gone.said.last())
        assertTrue(inside.unsent.value.isEmpty())
        // Its card is gone by then: a tapped answer has its line as typed words do.
        val (mac, _) = lost("\"state\":\"answered\",\"by\":\"mac\",\"answer\":\"No\"")
        until(what = "its line") { mac.unsent.value.isNotEmpty() }
        assertEquals(Fate.Refused to "Allow once", mac.unsent.value.single().let { it.fate to it.words })
    }

    /** Sent at once, without the seconds of an Undo: the same. What the card says goes with it, and comes back for no later card. */
    @Test fun aTappedAnswerWithoutUndoIsAskedAfterToo() = runBlocking {
        val s = replyLost(null)
        val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) { throw AssertionError("said twice: $it") }.apply { undoMs = 0 }
        onMain { host.answer(s.decisions.value.first { it.id == "d1" }, 0, 900) }
        until(what = "unsure") { s.decisions.value.first { it.id == "d1" }.error == TowerSession.UNSURE }
        until(what = "it still waits") { s.decisions.value.first { it.id == "d1" }.error?.startsWith("the connection broke") == true }
        // Answered on the Mac then: that is no news of this one.
        val before = extra
        extra = { r -> if (r.url.encodedPath == "/v1/decisions") json("""{"decisions":[${decision("d2")}]}""") else before(r) }
        onMain { s.refreshLists() }
        until(what = "its card is gone") { s.stands("d1") == null }
        delay(200)
        assertTrue(s.unsent.value.isEmpty())
    }

    /** Sent while its session worked: it waits there with an Undo of its own, and "may not have gone in" beside that is wrong. */
    @Test fun anAnswerThatWaitsIsIn() = runBlocking {
        for ((says, fate) in listOf("The one by the wall" to Fate.In, "Another" to Fate.Unknown)) {
            answers = listOf({ stream(hello(), "event: state\ndata: {\"phase\":\"idle\",\"answers_waiting\":[{\"question\":\"q1\",\"decision\":\"d1\",\"session\":\"s1\",\"name\":\"beds\",\"space\":\"garden\",\"title\":\"Which bed?\",\"answer\":\"$says\",\"own\":false,\"at_ms\":7}]}\n\n") })
            val s = setTyped(""""state":"answered"""") { MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() }
            assertTrue(s.answerQuestion("q1", ownWords("The one by the wall")).isFailure)
            s.setsAre()
            until(what = says) { s.setsKept.value.fate("q1") == fate }
            delay(200)
            assertEquals(listOfNotNull(fate.takeIf { it != Fate.In }), s.unsent.value.map { it.fate })
        }
    }

    /** Undo of a set's answer that waits. The tower's list with the question open again comes before the reply to the Undo: the page must not be empty. */
    @Test fun whatIsTakenBackIsThereWhenTheListComesFirst() = runBlocking {
        for (gone in listOf(true, false)) {
            val seen = java.util.concurrent.CountDownLatch(1)
            val s = setTyped()
            val before = extra
            extra = { r -> if (r.url.encodedPath == "/v1/decisions/d1/take-back") { seen.await(5, TimeUnit.SECONDS); json("""{"state":"open","taken_back":["s1"],"went_in":[],"decision":{"id":"d1","kind":"question","title":"Which bed?","state":"open","question_id":"q1"}}""") } else before(r) }
            s.answerQuestion("q1", ownWords("The one by the wall")).getOrThrow()
            if (gone) s.setsAre()
            assertEquals(Fate.In, s.setsKept.value.fate("q1"))
            val undo = async(Dispatchers.Main) { s.takeBack(WaitingAnswer(question = "q1", decision = "d1", answer = "The one by the wall")) }
            until(what = "asked for") { calls.any { it.startsWith("POST /v1/decisions/d1/take-back") } }
            s.setsAre(bedSet)
            assertEquals("$gone: it can be answered", "open", s.questions.value.single().status)
            assertEquals(Fate.Begun, s.setsKept.value.fate("q1"))
            assertEquals("The one by the wall", s.setDraft("q1")!!.words[0])
            seen.countDown()
            undo.await().getOrThrow()
            assertEquals("The one by the wall" to emptySet<Int>(), s.setDraft("q1")!!.let { it.words[0] to it.unread })
            assertEquals("open", s.questions.value.single().status)
            calls.clear()
        }
    }

    private val bedSet = """{"id":"q1","session":"s1","kind":"claude-ask","title":"Which bed?","status":"open","decision":"escalate","tabs":[{"title":"","question":"Which bed?","options":[{"label":"Long"}],"allows_other":true}]}"""
    private fun ownWords(text: String) = listOf(dev.herdertower.phone.api.TabAnswer(0, dev.herdertower.phone.api.Choice.Own(text)))
    /** A session with the set q1 on card d1, "The one by the wall" typed on its page. [answer]: what comes for it; [card]: what its card says later. */
    private suspend fun setTyped(card: String = "", answer: () -> MockResponse = { json("{}") }): TowerSession {
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/questions" -> json("""{"questions":[$bedSet]}""")
                "/v1/questions/q1/answer" -> answer()
                "/v1/questions/q1" -> json("{}")
                "/v1/decisions" -> json("""{"decisions":[{"id":"d1","kind":"question","title":"Which bed?","space":"garden","state":"open","question_id":"q1","options":[{"label":"Long"}]}]}""")
                "/v1/decisions/d1" -> if (r.method == "GET") json("""{"decision":{"id":"d1","kind":"question","title":"Which bed?","question_id":"q1",$card}}""") else json("""{"dismissed":"d1","state":"dismissed"}""")
                "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"answered"}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "its card") { s.questions.value.any { it.id == "q1" } && s.decisions.value.any { it.questionId == "q1" } && s.current() }
        onMain { s.keepSet(s.questions.value.single(), SetDraft(s.questions.value.single().tabs, emptyMap(), mapOf(0 to "The one by the wall"))) }
        return s
    }

    /** The same for a set: its answer names nobody on the tower, so the words tell. */
    @Test fun aSetWhoseReplyWasLostIsNotCalledUnsent() = runBlocking {
        for ((card, fate) in listOf(
            """"state":"answered","by":"","answer":"The one by the wall"""" to Fate.In,
            """"state":"answered","by":"","answer":"in its terminal: not the one by the wall"""" to Fate.Unknown,
            """"state":"answered","by":"","answer":"in its own terminal"""" to Fate.Unknown,
            """"state":"dismissed"""" to Fate.Refused,
        )) {
            val s = setTyped(card) { MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build() }
            assertTrue(s.answerQuestion("q1", ownWords("The one by the wall")).isFailure)
            assertEquals(Fate.Unknown, s.setsKept.value.fate("q1"))
            assertEquals(TowerSession.UNSURE, s.questions.value.single().error)
            s.setsAre()
            until(what = "$card asked") { s.setsKept.value.fate("q1") == fate }
            delay(200)
            assertEquals(card, listOfNotNull(fate.takeIf { it != Fate.In }), s.unsent.value.map { it.fate })
        }
    }

    /** Typed, the page left, and answered on the Mac: the words were on no screen any more. */
    @Test fun wordsOnlyBegunAreNotLostWithTheirSet() = runBlocking {
        val s = setTyped()
        s.setsAre()
        until(what = "the words are there") { s.unsent.value.isNotEmpty() }
        val u = s.unsent.value.single()
        assertEquals(listOf(Fate.Begun, "The one by the wall", "Which bed?", "garden"), listOf(u.fate, u.words, u.title, u.space))
        onMain { s.unsentDone("q1") }
        until(what = "put away") { s.unsent.value.isEmpty() }
    }

    @Test fun dismissedOrAnsweredOnItsCardTheSetLeavesNothingBehind() = runBlocking {
        val put = setTyped()
        assertTrue(onMain { put.dismissDecision(put.decisions.value.single()) }.isSuccess)
        put.setsAre()
        val answered = setTyped()
        assertTrue(onMain { answered.answerDecision(answered.decisions.value.single(), 0) }.isSuccess)
        answered.setsAre()
        delay(300)
        assertEquals("dismissed", emptyList<Unsent>(), put.unsent.value)
        assertEquals("answered", emptyList<Unsent>(), answered.unsent.value)
    }

    @Test fun anotherTowerDoesNotGetTheWords() = runBlocking {
        val s = setTyped()
        s.setsAre()
        until(what = "the words are there") { s.unsent.value.isNotEmpty() }
        onMain { s.unpair(tellTower = false) }
        until(what = "gone with their tower") { s.unsent.value.isEmpty() }
        assertNull(s.setDraft("q1"))
    }

    /** The tower refuses an answer to a set that was closed meanwhile, and its page may be left by then. */
    @Test fun wordsForASetThatIsOverStayToo() = runBlocking {
        val set = """{"id":"q1","session":"s1","kind":"claude-ask","title":"Which bed?","status":"open","decision":"escalate","tabs":[{"title":"","question":"Which bed?","options":[{"label":"Long"}],"allows_other":true}],"recommendations":[{"tab":0,"options":[{"label":"Wait","choice":{"other":"Wait for the rain"}}]}]}"""
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/questions" -> json(if (gone.get()) """{"questions":[]}""" else """{"questions":[$set]}""")
                "/v1/questions/q1/answer" -> json("""{"error":{"code":"answered","message":"already answered"}}""", 409)
                "/v1/decisions" -> json("""{"decisions":[]}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "its question") { s.questions.value.any { it.id == "q1" } }
        fun own(text: String) = listOf(dev.herdertower.phone.api.TabAnswer(0, dev.herdertower.phone.api.Choice.Own(text)))
        assertTrue(s.answerQuestion("q1", own("The one by the wall")).isFailure)
        delay(200)
        assertTrue("its page has them", s.unsent.value.isEmpty())
        gone.set(true)
        s.setsAre()
        until(what = "the words are there") { s.unsent.value.singleOrNull()?.let { it.words to it.title } == "The one by the wall" to "Which bed?" }
        s.unsentDone("q1")
        assertTrue("one of the tower's answers", s.answerQuestion("q1", own("Wait for the rain")).isFailure)
        // (The set is gone from the list by now, so nothing tells it from the user's words: better kept than lost.)
        until(what = "kept") { s.unsent.value.size == 1 }
    }

    /** Chosen, taken back, then said in their own words: only the words go, also when the first answer's seconds would be over by then. */
    @Test fun afterAnUndoOnlyTheirOwnWordsGo() = runBlocking {
        val s = queueOf("d1")
        val d = s.decisions.value.single()
        val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) {}.apply { undoMs = 500 }
        withContext(Dispatchers.Main) { host.answer(d, 0, 900) }
        assertEquals("not gone yet", emptyList<String>(), sentAnswers())
        val back = withContext(Dispatchers.Main) { s.takeBack() }!!
        assertFalse(back.typed)
        assertTrue(s.heldAnswers.value.isEmpty())
        assertTrue(withContext(Dispatchers.Main) { host.sendWords(d, "Green, but darker", 900) })
        assertEquals("Green, but darker", s.heldAnswers.value.single().answer)
        until(what = "sent") { sentAnswers().isNotEmpty() }
        delay(900)
        assertTrue(sentAnswers().single(), sentAnswers().single().contains("Green, but darker"))
        assertEquals("Green, but darker", s.answeredHere.value!!.answer)
    }

    /** The answers to a question set wait for their Undo as every answer does, and go only while the set asks the same. */
    @Test fun aSetsAnswersCanBeTakenBackToo() = runBlocking {
        fun set(colour: String) = """{"id":"q1","session":"s1","kind":"claude-ask","title":"$colour?","status":"open","decision":"escalate","tabs":[{"title":"","question":"$colour?","options":[{"label":"Yes"},{"label":"No"}]}]}"""
        var now = set("Green")
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/questions" -> json("""{"questions":[$now]}""")
                "/v1/questions/q1", "/v1/questions/q1/answer" -> json(now)
                "/v1/decisions/b1" -> json("""{"decision":{"id":"b1","kind":"blocked","state":"open"}}""")
                "/v1/decisions" -> json("""{"decisions":[]}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "its question") { s.current() && s.questions.value.any { it.id == "q1" } }
        fun typed() = calls.filter { it.startsWith("POST /v1/questions/q1/answer") }
        val card = dev.herdertower.phone.api.Decision(id = "b1", kind = "blocked")
        val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) {}.apply { undoMs = 60_000 }
        val asked = s.questions.value.single()
        withContext(Dispatchers.Main) { host.answerSet(card, asked, "Yes", 900) }
        assertEquals(emptyList<String>(), typed())
        assertEquals("Yes", withContext(Dispatchers.Main) { s.takeBack() }!!.answer)
        // It asks something else by the time it would go.
        withContext(Dispatchers.Main) { host.answerSet(card, asked, "Yes", 900) }
        now = set("Blue")
        val blue = dev.herdertower.phone.api.TowerJson.decodeFromString(dev.herdertower.phone.api.Question.serializer(), now)
        withContext(Dispatchers.Main) { TowerSession::class.java.getDeclaredMethod("setQuestions", List::class.java, Boolean::class.javaPrimitiveType).also { it.isAccessible = true }.invoke(s, listOf(blue), true) }
        withContext(Dispatchers.Main) { s.sendHeld() }
        until(what = "over") { s.heldAnswers.value.isEmpty() }
        assertEquals(emptyList<String>(), typed())
        withContext(Dispatchers.Main) { host.answerSet(card, s.questions.value.single(), "No", 900); s.sendHeld() }
        until(what = "typed in") { typed().size == 1 }
    }

    @Test fun anAnswerTakenBackIsNeverSent() = runBlocking {
        val s = queueOf("d1")
        withContext(Dispatchers.Main) { s.soon("d1", ms = 300) }
        assertEquals("d1", s.heldAnswers.value.single().decision.id)
        assertEquals("d1", withContext(Dispatchers.Main) { s.takeBack() }!!.decision.id)
        assertTrue(s.heldAnswers.value.isEmpty())
        delay(600)
        assertEquals("its time ran out after it was taken back", emptyList<String>(), sentAnswers())
        assertTrue(s.decisions.value.single().open)
        assertEquals("nothing left to take back", null, withContext(Dispatchers.Main) { s.takeBack() })
    }

    @Test fun anAnswerLeftAloneIsSentOnceWhenItsTimeIsUp() = runBlocking {
        val s = queueOf("d1")
        withContext(Dispatchers.Main) {
            s.soon("d1", ms = 250)
            // A second tap on the same card changes nothing.
            s.soon("d1", index = 1, ms = 250)
        }
        assertEquals("nothing goes before", emptyList<String>(), sentAnswers())
        assertEquals("and nothing is called answered", null, s.answeredHere.value)
        until(what = "sent") { s.answeredHere.value != null && s.heldAnswers.value.isEmpty() }
        assertEquals(1, sentAnswers().size)
        withContext(Dispatchers.Main) { s.sendHeld() }
        delay(200)
        assertEquals(1, sentAnswers().size)
    }

    @Test fun leavingTheAppOrTheNextAnswerSendsTheOneThatWaits() = runBlocking {
        val s = queueOf("d1", "d2")
        withContext(Dispatchers.Main) { s.soon("d1"); s.soon("d2") }
        until(what = "the first one sent") { sentAnswers().size == 1 }
        assertTrue(sentAnswers().single().contains("/d1/"))
        assertEquals("only the last one can be taken back", "d2", s.heldAnswers.value.last { !it.going }.decision.id)
        withContext(Dispatchers.Main) { s.setForeground(false) }
        until(what = "the second one sent") { sentAnswers().size == 2 }
        until(what = "nothing waits") { s.heldAnswers.value.isEmpty() }
    }

    @Test fun anAnswerThatDidntGoInBringsItsCardBackWithWhy() = runBlocking {
        val s = queueOf("d1", "d2", refuse = mapOf("d1" to json("""{"error":{"code":"changed","message":"the dialog moved on"}}""", 409)))
        withContext(Dispatchers.Main) { s.soon("d1"); s.sendHeld() }
        until(what = "refused") { s.heldAnswers.value.isEmpty() }
        val d = s.decisions.value.first { it.id == "d1" }
        assertTrue(d.open)
        assertEquals("the dialog moved on", d.error)
        assertEquals(null, s.answeredHere.value)
    }

    @Test fun anAnswerGoesByItsWordsNotByItsPlace() = runBlocking {
        val s = queueOf("d1")
        val d = s.decisions.value.single()
        // Tapped while the answers stood the other way round.
        withContext(Dispatchers.Main) { s.answerSoon(d.copy(options = d.options.reversed()), 0, d.options.last().label, 60_000); s.sendHeld() }
        until(what = "sent") { sentAnswers().size == 1 }
        assertTrue(sentAnswers().single(), sentAnswers().single().contains(DecisionsApi.choiceBody(d.options.lastIndex, d.options.last().label)))
        until(what = "done") { s.heldAnswers.value.isEmpty() }
    }

    /** The open card keeps the answers it came up with; with no Undo to wait for, the press goes out at once. */
    @Test fun sentAtOnceAnAnswerGoesByItsWordsToo() = runBlocking {
        val s = queueOf("d1")
        val d = s.decisions.value.single()
        val before = d.copy(options = listOf(dev.herdertower.phone.api.DecisionOption("An answer it had")) + d.options.reversed())
        assertTrue("it has that answer no more", s.answerDecision(before, 0).isFailure)
        assertEquals(emptyList<String>(), sentAnswers())
        s.answerDecision(before, 1).getOrThrow()
        assertTrue(sentAnswers().single(), sentAnswers().single().contains(DecisionsApi.choiceBody(d.options.lastIndex, d.options.last().label)))
    }

    @Test fun anAnswerThatIsNoLongerThereIsNotSent() = runBlocking {
        val s = queueOf("d1")
        val d = s.decisions.value.single()
        withContext(Dispatchers.Main) { s.answerSoon(d, 0, "An answer it never had", 60_000); s.sendHeld() }
        until(what = "given up") { s.heldAnswers.value.isEmpty() }
        assertEquals(emptyList<String>(), sentAnswers())
        assertTrue(s.decisions.value.single().error!!.contains("changed"))
    }

    @Test fun aRefusedAnswerStaysOpenAndSaysWhy() = runBlocking {
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" && r.method == "GET" -> json("""{"decisions":[${decision("d1")}]}""")
                r.url.encodedPath == "/v1/decisions/d1/answer" -> json("""{"error":{"code":"changed","message":"the dialog moved on"}}""", 409)
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 }
        assertTrue(s.answerDecision(s.decisions.value.single(), 1).isFailure)
        val d = s.decisions.value.single()
        assertTrue(d.open)
        assertEquals("the dialog moved on", d.error)
    }

    @Test fun aSpacesOwnDecisionsAreReadForIt() = runBlocking {
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" && r.url.queryParameter("space") == "isa" -> json("""{"decisions":[${decision("muted-one")}]}""")
                r.url.encodedPath == "/v1/decisions" -> json("""{"decisions":[${decision("d1")}]}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 }
        // A muted space's decision isn't in the queue: its own screen asks for it.
        assertEquals(listOf("muted-one"), s.spaceDecisions("isa").map { it.id })
        assertTrue(calls.any { it.startsWith("GET /v1/decisions?space=isa") })
    }

    /** 14 Nov: a space whose only decision was on hold still showed a 1; held is never counted, only listed under On hold. */
    @Test fun aDecisionOnHoldIsListedApartAndCountedNowhere() = runBlocking {
        val held = decision("d2").removeSuffix("}") + ""","hold":{"reason":"wait for the ingest filters","by":"mac","since_ms":2000,"until_prs":["o/app#829"]}}"""
        val d1Held = decision("d1").removeSuffix("}") + ""","hold":{"reason":"after the launch","by":"phone:d_test","since_ms":3000}}"""
        val d2Back = decision("d2").removeSuffix("}") + ""","back":{"why":"you let it go from hold","at_ms":4000}}"""
        // The tower keeps what it was told: a list read late says the same as the answers did.
        var list = """{"count":1,"decisions":[${decision("d1")}],"on_hold":[$held]}"""
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" -> json(list)
                r.url.encodedPath == "/v1/decisions/d1/hold" -> { list = """{"count":0,"decisions":[],"on_hold":[$d1Held,$held]}"""; json("""{"decision":$d1Held}""") }
                r.url.encodedPath == "/v1/decisions/d2/unhold" -> { list = """{"count":1,"decisions":[$d2Back],"on_hold":[$d1Held]}"""; json("""{"decision":$d2Back}""") }
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 && s.onHold.value.size == 1 }
        assertEquals(listOf("d1"), s.decisions.value.map { it.id })
        assertEquals("wait for the ingest filters", s.onHold.value.single().hold?.reason)
        // Held from here: off the queue at once, before the tower's event says so.
        assertTrue(onMain { s.holdDecision(s.decisions.value.single(), "after the launch") }.isSuccess)
        assertTrue(calls.any { it == "POST /v1/decisions/d1/hold {\"reason\":\"after the launch\"}" })
        assertEquals(emptyList<String>(), s.decisions.value.map { it.id })
        assertEquals(listOf("d1", "d2"), s.onHold.value.map { it.id })
        // Let go: back in the queue, counted, saying why.
        assertTrue(onMain { s.unholdDecision(s.onHold.value.first { it.id == "d2" }) }.isSuccess)
        assertEquals(listOf("d2"), s.decisions.value.map { it.id })
        assertEquals("you let it go from hold", s.decisions.value.single().back?.why)
        assertEquals(listOf("d1"), s.onHold.value.map { it.id })
    }

    /** A list asked for before the hold, and answered after it: the card would jump back into the queue until the tower's next word. */
    @Test fun aListFromBeforeAHoldDoesntBringTheCardBack() = runBlocking {
        val d1Held = decision("d1").removeSuffix("}") + ""","hold":{"reason":"later","by":"phone:d_test","since_ms":3000}}"""
        val before = """{"count":2,"decisions":[${decision("d1")},${decision("d2")}],"on_hold":[]}"""
        var list = before
        val slow = java.util.concurrent.atomic.AtomicBoolean(false)
        val asked = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        extra = { r ->
            if (r.url.encodedPath == "/v1/spaces/elsewhere/mute") json("""{"space":"elsewhere","mute":true,"mission":{"name":"elsewhere","goal":"","state":"open","mute":true}}""") else when (r.url.encodedPath) {
                "/v1/decisions" -> { val said = list; if (slow.compareAndSet(true, false)) { asked.countDown(); go.await(5, java.util.concurrent.TimeUnit.SECONDS) }; json(said) }
                "/v1/decisions/d1/hold" -> { list = """{"count":1,"decisions":[${decision("d2")}],"on_hold":[$d1Held]}"""; json("""{"decision":$d1Held}""") }
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 2 }
        delay(300)
        slow.set(true)
        val reading = async(Dispatchers.Main) { s.muteSpace("elsewhere", true) }
        assertTrue("the list is asked for", asked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(onMain { s.holdDecision(s.decisions.value.first { it.id == "d1" }, "later") }.isSuccess)
        assertEquals(listOf("d2"), s.decisions.value.map { it.id })
        val seen = mutableListOf<List<String>>()
        val watch = launch(Dispatchers.Default) { s.decisions.collect { l -> synchronized(seen) { seen += l.map { it.id } } } }
        go.countDown()
        reading.await()
        delay(400)
        watch.cancel()
        assertEquals("never back, not for a moment", setOf(listOf("d2")), synchronized(seen) { seen.toSet() })
        assertEquals(listOf("d1"), s.onHold.value.map { it.id })
    }

    /** A tower can list a held one among its decisions a moment before it moves it: it is on hold all the same. */
    @Test fun aDecisionCarryingAHoldIsNeverInTheQueue() {
        val held = decision("d2").removeSuffix("}") + ""","hold":{"reason":"","by":"tower","since_ms":2000}}"""
        val first = "event: state\ndata: {\"phase\":\"idle\"}\n\n" +
            "event: decisions\ndata: {\"count\":1,\"decisions\":[${decision("d1")},$held]}\n\n"
        extra = { r -> if (r.url.encodedPath == "/v1/decisions") json("""{"count":1,"decisions":[${decision("d1")},$held]}""") else null }
        answers = listOf({ stream(hello(), first) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 && s.onHold.value.size == 1 }
        assertEquals(listOf("d1"), s.decisions.value.map { it.id })
        assertEquals(listOf("d2"), s.onHold.value.map { it.id })
    }

    /**
     * "In the PR cards in the queue let me write something if I want something
     * more into the PR": the words go with the card's answer route, the card
     * stays open for the merge (never "answered"), and shows what was asked.
     */
    @Test fun wordsOnAMergeCardGoToItsPrsAndTheCardStaysOpen() = runBlocking {
        val merge = """{"id":"d1","key":"k-d1","kind":"merge","space":"sandbox","sessions":[{"address":"t1qx","name":"app","waiting":true}],"waiting":1,"title":"Merge 2 PRs","why":"","options":[{"label":"Merge #987","why":"","pick":true},{"label":"Merge #988","why":"","pick":false}],"pick":"Merge #987",""" +
            """"prs":[{"key":"o/app#987","repo":"o/app","number":987,"base":"dev","title":"Year filter","session":"t1qx"},{"key":"o/app#988","repo":"o/app","number":988,"base":"dev","title":"Catalogue","session":"t1qy"}],"first_ms":1000,"last_ms":1000,"count":1,"state":"open","muted":false}"""
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions" && r.method == "GET" -> json("""{"decisions":[$merge]}""")
                r.url.encodedPath == "/v1/decisions/d1/answer" && "o/app#988" in r.body!!.utf8() -> json("""{"ok":true,"id":"d1","state":"open","note":"Squash the fixups.","prs":["o/app#988"],"to":["t1qy"],"sent":[],"errors":[]}""")
                r.url.encodedPath == "/v1/decisions/d1/answer" -> json("""{"ok":true,"id":"d1","state":"open","note":"Add a test for an empty catalogue.","prs":["o/app#987","o/app#988"],"to":["t1qx","t1qy"],"sent":[],"errors":[]}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 }
        val d = s.decisions.value.single()
        val r = s.askMoreOnPrs(d, "  Add a test for an empty catalogue. ").getOrThrow()
        assertTrue(calls.any { it == """POST /v1/decisions/d1/answer {"other":"Add a test for an empty catalogue."}""" })
        assertEquals(listOf("t1qx", "t1qy"), r.to)
        // Still open, still a merge to make: not answered, not "answering", no error.
        val c = s.decisions.value.single()
        assertEquals("open", c.state)
        assertTrue(c.open)
        assertNull(c.error)
        assertEquals(listOf("Add a test for an empty catalogue."), c.notes.map { it.text })
        // One PR of the two, by its key.
        s.askMoreOnPrs(c, "Squash the fixups.", pr = "o/app#988").getOrThrow()
        assertTrue(calls.any { it == """POST /v1/decisions/d1/answer {"other":"Squash the fixups.","pr":"o/app#988"}""" })
        assertEquals(listOf("o/app#988"), s.decisions.value.single().notes.last().prs)
        assertEquals("open", s.decisions.value.single().state)
        // Nothing typed: nothing sent (the queue's own refresh may come in between).
        fun sent() = calls.count { it.startsWith("POST /v1/decisions") }
        val before = sent()
        assertTrue(s.askMoreOnPrs(c, "   ").isFailure)
        assertEquals(before, sent())
    }

    /** "Merge all" handed to the tower: the card's PRs, in order, to its merge-all route. */
    @Test fun mergeAllIsHandedToTheTower() = runBlocking {
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/decisions/d1/merge-all" -> json("""{"merge":{"id":"m1","card":"d1","by":"phone:d_test","links":[{"key":"o/app#839","number":839,"step":{"step":"queued"}}]}}""", 202)
                r.url.encodedPath == "/v1/merges/m1/stop" -> json("""{"merge":{"id":"m1","card":"d1","stopped":true}}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the stream") { s.link.value is Link.Live }
        val c = s.mergeAll(dev.herdertower.phone.api.Decision(id = "d1", kind = "merge"), listOf("o/app#839", "o/app#842")).getOrThrow()
        assertEquals("m1", c.id)
        assertTrue(calls.any { it == "POST /v1/decisions/d1/merge-all {\"prs\":[\"o/app#839\",\"o/app#842\"]}" })
        s.mergeAll(dev.herdertower.phone.api.Decision(id = "d1", kind = "merge"), listOf("o/app#839"), shownMs = 900).getOrThrow()
        assertTrue(calls.any { it == "POST /v1/decisions/d1/merge-all {\"prs\":[\"o/app#839\"],\"shown_ms\":900}" })
        assertTrue(s.stopMerges("m1").getOrThrow().stopped)
    }

    /** "How is it going?": the session asked aside, the question in the body, the answer back. */
    @Test fun aWorkingSessionIsAskedAside() = runBlocking {
        extra = { r ->
            if (r.url.encodedPath == "/v1/sessions/t7/progress") json("""{"session":"t7","name":"api","status":"working","asked":"is the migration nearly done?","via":"btw","answer":"Two of three tables are moved.","why":null,"progress":null}""")
            else null
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the stream") { s.link.value is Link.Live }
        val a = s.askProgress("t7", " is the migration nearly done? ").getOrThrow()
        assertEquals("Two of three tables are moved.", a.answer)
        assertTrue(calls.any { it == "POST /v1/sessions/t7/progress {\"question\":\"is the migration nearly done?\"}" })
        s.askProgress("t7", "").getOrThrow()
        assertTrue(calls.any { it == "POST /v1/sessions/t7/progress {}" })
    }

    // A tower from before the queue: the same from its questions and its waiting PRs

    private val escalated = """{"id":"q2","session":"t5","name":"web","kind":"claude-permission","title":"Run a command","detail":"rm -rf build/",""" +
        """"tabs":[{"title":"","question":"Do you want to proceed?","options":[{"label":"Yes"},{"label":"No"}],"multi":false,"allows_other":false}],""" +
        """"recommendations":[{"tab":0,"options":[{"label":"No","why":"it deletes the build folder","choice":1},{"label":"Yes","why":"generated anyway","choice":0}]}],""" +
        """"decision":"escalate","reason":"deleting files","status":"open","at_ms":5000}"""

    @Test fun aTowerWithoutTheQueueGetsOneFromItsQuestionsAndItsWaitingPrs() = runBlocking {
        prAnswer = { r -> if (r.url.encodedPath == "/v1/prs") json("""{"prs":[${pr(checks = "passing", checked = 10)}]}""") else notFound }
        extra = { r ->
            val path = r.url.encodedPath
            when {
                path.startsWith("/v1/decisions") || path == "/v1/missions" || path == "/v1/tell" -> notFound
                path == "/v1/questions" -> json("""{"questions":[$escalated]}""")
                path == "/v1/questions-policy" -> json("""{"policy":"normal"}""")
                path == "/v1/questions/q2/answer" -> json("""{"ok":true}""")
                path == "/v1/spaces" -> json("""{"focus":null,"spaces":[{"space":"Storefront","agenda":"The shop","sessions":[{"address":"t5","name":"web","status":"blocked"},{"address":"t58","name":"mediaroom","status":"idle"}]}]}""")
                else -> null
            }
        }
        answers = listOf({ stream(hello(quiet = false), state(muted = false)) })
        val s = session(voice = false)
        s.setForeground(true)
        // The queue comes as soon as the questions do; each decision's space once the spaces are read too.
        until(what = "the queue made here") { s.decisions.value.size == 2 && s.decisions.value.first().space == "Storefront" }
        assertEquals(false, s.decisionsSupported.value)
        assertEquals(false, s.missionsSupported.value)
        assertEquals(null, s.tell.value)
        val (q, m) = s.decisions.value
        assertEquals("legacy-q:q2", q.id)
        assertEquals("Storefront", q.space)
        assertEquals(listOf("No", "Yes"), q.options.map { it.label })
        assertEquals("merge", m.kind)
        assertEquals(listOf(12L), m.prs.map { it.number })
        // The spaces as missions, each with what waits there.
        until(what = "the missions made here") { s.missions.value.spaces.singleOrNull()?.needs == 2 }
        assertEquals("The shop", s.missions.value.spaces.single().goal)
        // Read with another text behind the same word: nothing goes in, as no tower compares that for a set.
        val read = q.copy(sends = listOf(dev.herdertower.phone.api.DecisionSends(tab = 0, choice = 0, label = "No", text = "No, and keep the folder.")))
        assertEquals("its answers changed meanwhile. Look again.", s.answerDecision(read, 0).exceptionOrNull()?.message)
        assertTrue(calls.none { it.startsWith("POST /v1/questions/q2/answer") })
        // The tower's pick, "No", is the dialog's second option: that goes to the question's own call.
        s.answerDecision(q, 0).getOrThrow()
        assertTrue(calls.any { it == """POST /v1/questions/q2/answer {"answers":[{"tab":0,"choice":1}],"submit":true,"shown":"q2"}""" })
        assertTrue(calls.none { it.startsWith("POST /v1/decisions") })
        until(what = "the card holds") { s.decisions.value.first { it.id == q.id }.state != "open" }
    }

    // Saying and typing for a space

    @Test fun wordsForASpaceGoWithThatSpace() = runBlocking {
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) && s.missionsSupported.value == true }
        s.ask("open one more session here", space = "sandbox").getOrThrow()
        s.ask("what's left?").getOrThrow()
        assertTrue(calls.any { it == """POST /v1/ask {"text":"open one more session here","space":"sandbox"}""" })
        assertTrue("the main tower's call is as it always was", calls.any { it == """POST /v1/ask {"text":"what's left?"}""" })
    }

    @Test fun aTowerWithoutSpaceTowersGetsTheSpaceInWords() = runBlocking {
        extra = { r -> if (r.url.encodedPath == "/v1/missions" || r.url.encodedPath.startsWith("/v1/decisions")) notFound else null }
        answers = listOf({ stream(hello(quiet = false), state(muted = false)) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "known to be an older tower") { s.missionsSupported.value == false }
        s.ask("open one more session here", space = "sandbox").getOrThrow()
        assertTrue(calls.any { it == """POST /v1/ask {"text":"In the space sandbox: open one more session here","space":"sandbox"}""" })
    }

    @Test fun aTakeForASpaceGoesToThatSpacesTower() = runBlocking {
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/transcribe" -> json("""{"heard":" open one more session here ","sent":false}""")
                r.url.encodedPath == "/v1/voice" && r.url.queryParameter("space") == "sandbox" -> json("""{"heard":"open one more session here","sent":true,"space":"sandbox"}""")
                r.url.encodedPath == "/v1/voice" -> json("""{"heard":"what's left?","sent":true}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.link.value == Link.Live(false) && s.missionsSupported.value == true }
        val wav = dev.herdertower.phone.voice.Wav.encode(ByteArray(3200))
        // A Quiet Tower takes it with the space: one call, nothing written down first.
        val forSpace = s.take(wav, dev.herdertower.phone.voice.TalkTarget.Space("sandbox")).getOrThrow()
        assertEquals("open one more session here", forSpace.heard)
        assertEquals("sandbox", forSpace.space)
        assertTrue(calls.any { it.startsWith("POST /v1/voice?space=sandbox") })
        assertTrue(calls.none { it.startsWith("POST /v1/ask") || it.startsWith("POST /v1/transcribe") })
        // The main tower takes the take itself.
        val main = s.take(wav, dev.herdertower.phone.voice.TalkTarget.Main).getOrThrow()
        assertEquals("what's left?", main.heard)
        assertEquals(2, calls.count { it.startsWith("POST /v1/voice") })
        // Into a field: written down only, sent nowhere.
        var goal = ""
        val into = s.take(wav, dev.herdertower.phone.voice.TalkTarget.Into { goal = it }).getOrThrow()
        assertFalse(into.sent)
        assertEquals("open one more session here", goal)
        assertEquals(0, calls.count { it.startsWith("POST /v1/ask") })
    }

    @Test fun aTowerFromBeforeTheQuietOneGetsASpacesTakeWrittenDownAndAsked() = runBlocking {
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/transcribe" -> json("""{"heard":" open one more session here ","sent":false}""")
                "/v1/missions", "/v1/decisions" -> notFound
                else -> null
            }
        }
        answers = listOf({ stream(hello(quiet = false), state(muted = false)) })
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "an older tower") { s.missionsSupported.value == false }
        val wav = dev.herdertower.phone.voice.Wav.encode(ByteArray(3200))
        val r = s.take(wav, dev.herdertower.phone.voice.TalkTarget.Space("sandbox")).getOrThrow()
        assertTrue(r.sent)
        assertTrue(calls.any { it == """POST /v1/ask {"text":"In the space sandbox: open one more session here","space":"sandbox"}""" })
        assertTrue(calls.none { it.startsWith("POST /v1/voice") })
    }

    @Test fun aSpacesConversationPagesBack() = runBlocking {
        extra = { r ->
            if (r.url.encodedPath != "/v1/chat" || r.url.queryParameter("space") != "sandbox") null
            else if (r.url.queryParameter("before") == null) json("""{"messages":[{"id":"h40","role":"user","kind":"request","text":"And the tests?","space":"sandbox"},{"id":"h41","role":"tower","kind":"act","text":"Opened eyzflow 2.","space":"sandbox","act":{"id":"r9","line":"Opened eyzflow 2.","undo":{"possible":true}}}],"more":true}""")
            else json("""{"messages":[{"id":"h12","role":"user","kind":"request","text":"What is left here?","space":"sandbox"}],"more":false}""")
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.missionsSupported.value == true }
        s.loadSpaceChat("sandbox")
        assertEquals(listOf("h40", "h41"), s.spaceChats.value["sandbox"]?.map { it.id })
        assertEquals("its act is known", true, s.acts.value["r9"]?.undo?.possible)
        assertEquals(true, s.spaceChatMore.value["sandbox"])
        assertEquals(1, s.loadOlderSpaceChat("sandbox"))
        assertTrue(calls.any { it.startsWith("GET /v1/chat?before=h40") && "space=sandbox" in it })
        assertEquals(listOf("h12", "h40", "h41"), s.spaceChats.value["sandbox"]?.map { it.id })
        assertEquals(false, s.spaceChatMore.value["sandbox"])
    }

    @Test fun launchingASpaceAndChangingOne() = runBlocking {
        var muted = false
        var asked = 0
        var closeTries = 0
        val plan = """{"space":"case-exports","goal":"Case exports as PDF","made":true,"sessions":[{"name":"case-exports-eyzflow","repo":"/w/eyzflow","address":null}],"assumed":{"setup":"eyzflow + mediaroom on orca","account":"orca","name":"case-exports"}}"""
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/missions" -> json("""{"spaces":[{"name":"isa","goal":"Voice clips","state":"open","mute":$muted}],"quiet":["b2c"]}""")
                "/v1/launch" -> if ("dry_run" in r.body!!.utf8()) json(plan.replace("\"made\"", "\"dry_run\":true,\"made\""))
                    else json("""{"action":{"id":"act_1","kind":"launch","space":"case-exports","state":"running","plan":$plan,"receipt":null}}""", 202)
                // Asked about while it runs: the second time it's done.
                "/v1/actions/act_1" -> json(
                    if (++asked < 2) """{"action":{"id":"act_1","kind":"launch","space":"case-exports","state":"running","plan":$plan}}"""
                    else """{"action":{"id":"act_1","kind":"launch","space":"case-exports","state":"done","plan":$plan,"receipt":${plan.replace("\"address\":null", "\"address\":\"s11\"")}}}""",
                )
                "/v1/spaces/isa/mute" -> json("""{"space":"isa","mute":true,"mission":{"name":"isa","goal":"Voice clips","state":"open","mute":true}}""").also { muted = true }
                "/v1/spaces/isa/goal" -> json("""{"space":"isa","goal":"Voice clips, live","mission":{"name":"isa","goal":"Voice clips, live","done_when":"the tour plays","state":"open","mute":true}}""")
                "/v1/spaces/isa/close" -> if (closeTries++ == 0) json("""{"error":{"code":"busy","message":"isa isn't closed: mediaroom (t4) is working.","sessions":[{"address":"t4","name":"mediaroom","status":"working"}]}}""", 409)
                    else json("""{"action":{"id":"act_2","kind":"close","space":"isa","state":"done","receipt":{"closed":"isa","kept_worktrees":[{"path":"/w/.tower-worktrees/isa/mediaroom","why":"uncommitted work"}]}}}""", 202)
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the missions") { s.missions.value.spaces.size == 1 }
        assertEquals(listOf("b2c"), s.missions.value.quiet)
        // What it would do, first: nothing is opened.
        val p = s.launchPlan("Case exports as PDF", "eyzflow + mediaroom on orca").getOrThrow()
        assertEquals("case-exports", p.space)
        assertTrue(calls.any { it == """POST /v1/launch {"goal":"Case exports as PDF","setup":"eyzflow + mediaroom on orca","dry_run":true}""" })
        // For real: the action at once, followed until it's done.
        val a = s.launch("Case exports as PDF", "eyzflow + mediaroom on orca").getOrThrow()
        assertEquals("act_1", a.id)
        assertTrue(calls.any { it == """POST /v1/launch {"goal":"Case exports as PDF","setup":"eyzflow + mediaroom on orca"}""" })
        until(timeoutMs = 10_000, what = "the launch done") { s.actions.value["act_1"]?.state == "done" }
        assertEquals("s11", s.actions.value["act_1"]?.launch?.sessions?.single()?.address)
        s.muteSpace("isa", true).getOrThrow()
        assertTrue(calls.any { it == """POST /v1/spaces/isa/mute {"on":true}""" })
        assertTrue(s.missions.value.spaces.single().mute)
        s.setGoal("isa", "Voice clips, live", "the tour plays", standing = false).getOrThrow()
        assertTrue(calls.any { it == """POST /v1/spaces/isa/goal {"goal":"Voice clips, live","done_when":"the tour plays","standing":false}""" })
        assertEquals("the tour plays", s.missions.value.spaces.single().doneWhen)
        // A session at work: the close is held back, and says who.
        val busy = s.closeSpace("isa").exceptionOrNull()
        assertTrue("$busy", busy is SpaceBusy)
        assertEquals(listOf("mediaroom"), (busy as SpaceBusy).sessions.map { it.label })
        val closed = s.closeSpace("isa", force = true).getOrThrow()
        assertTrue(calls.any { it == """POST /v1/spaces/isa/close {"force":true}""" })
        assertEquals("uncommitted work", closed.closed?.keptWorktrees?.single()?.why)
    }

    @Test fun aSpacesThreadGrowsWithItsEvent() = runBlocking {
        val later = "event: thread\ndata: {\"space\":\"sandbox\",\"message\":{\"id\":\"h9\",\"at\":9,\"from\":\"s2\",\"to\":\"s1\",\"text\":\"Done.\",\"space\":\"sandbox\",\"delivered\":true}}\n\n"
        answers = listOf({ stream(hello(), state(muted = false), later = later, laterMs = 1200) })
        extra = { r -> if (r.url.encodedPath == "/v1/thread") json("""{"space":"sandbox","more":false,"messages":[{"id":"h5","at":5,"from":"s1","to":"s2","text":"Which port?","space":"sandbox"}]}""") else null }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "live") { s.missionsSupported.value == true }
        s.loadSpaceThread("sandbox").getOrThrow()
        assertEquals(listOf("h5"), s.spaceThreads.value["sandbox"]?.messages?.map { it.id })
        until(what = "the event's message") { s.spaceThreads.value["sandbox"]?.messages?.map { it.id } == listOf("h5", "h9") }
    }

    /**
     * The bug spaces' line: First and Drop go to the finding's route, and the
     * line the tower answers with shows at once; one that left the line
     * meanwhile reads the missions again.
     */
    @Test fun firstAndDropMoveAFindingInTheBugLine() = runBlocking {
        fun q(place: Int, id: String) = """{"place":$place,"id":"$id","title":"Bug $id","space":"checkout","session":"t3","session_name":"checkout web","url":"","queued_at":1000,"again":0,"error":"","tries":0,"stuck":false}"""
        fun line(vararg ids: String) = """{"cap":4,"at_work":4,"full":"4 bug spaces at work, at most 4 at once","queued":[${ids.mapIndexed { i, id -> q(i + 1, id) }.joinToString(",")}]}"""
        val missionsRead = java.util.concurrent.atomic.AtomicInteger()
        extra = { r ->
            when {
                r.url.encodedPath == "/v1/missions" -> {
                    missionsRead.incrementAndGet()
                    json("""{"spaces":[],"quiet":[],"closed_today":[],"findings":${line("f12", "f14")}}""")
                }
                r.url.encodedPath == "/v1/findings/f14/bump" -> json("""{"id":"f14","state":"queued","line":${line("f14", "f12")}}""")
                r.url.encodedPath == "/v1/findings/f12/drop" -> json("""{"error":{"code":"not_in_line","message":"f12 isn't in line: it has its space already"}}""", 409)
                r.url.encodedPath.startsWith("/v1/decisions") -> json("""{"decisions":[]}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the line") { dev.herdertower.phone.api.FindingsApi.parse(s.missions.value.findings)?.queued?.size == 2 }
        // First: to its route, and the tower's line at once.
        val moved = s.moveFinding("f14", dev.herdertower.phone.api.FindingMove.First).getOrThrow()
        assertEquals("queued", moved.state)
        assertTrue(calls.any { it == "POST /v1/findings/f14/bump {}" })
        assertEquals(listOf("f14", "f12"), dev.herdertower.phone.api.FindingsApi.parse(s.missions.value.findings)!!.queued.map { it.id })
        // Drop, on one whose space opened meanwhile: refused, and the missions read again.
        val before = missionsRead.get()
        val e = s.moveFinding("f12", dev.herdertower.phone.api.FindingMove.Drop).exceptionOrNull()
        assertTrue(calls.any { it == "POST /v1/findings/f12/drop {}" })
        assertEquals("not_in_line", (e as dev.herdertower.phone.api.TowerApiException).code)
        until(what = "the missions read again") { missionsRead.get() > before }
    }

    /** One question open on the tower; [answer] is what answering it says. */
    private fun oneQuestion(answer: () -> MockResponse) {
        val d = """{"id":"d1","kind":"question","space":"notes","title":"Which colour?","state":"open","options":[{"label":"Green"},{"label":"Blue"}]}"""
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/hello" -> json("""{"api":1,"features":["quiet"]}""")
                "/v1/decisions" -> json("""{"decisions":[$d]}""")
                "/v1/decisions/d1" -> json("""{"decision":$d}""")
                "/v1/decisions/d1/answer" -> answer()
                else -> null
            }
        }
    }
    private fun answersToD1() = calls.filter { it.startsWith("POST /v1/decisions/d1/answer") }

    /** The phone is turned, or another tab opened, while the answer is on its way: it still goes in, and a refused one can be given again. */
    @Test fun anAnswerOutlivesTheScreenItWasTappedOn() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        oneQuestion { gate.await(3, TimeUnit.SECONDS); json("""{"error":{"code":"changed","message":"the dialog moved on"}}""", 409) }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.decisions.value.size == 1 }
        val d = s.decisions.value.single()
        val tap = launch(Dispatchers.Main) { s.answerDecision(d, 0) }
        until(what = "on its way") { answersToD1().size == 1 }
        tap.cancel(); tap.join()
        assertTrue("still on its way", s.taken("d1"))
        gate.countDown()
        until(what = "open again") { s.decisions.value.single().let { it.state == "open" && it.error != null } }
        assertFalse(s.taken("d1"))
    }

    /** A space's cards are the copy of its last read: the card just answered still says "open" there. */
    @Test fun aSecondTapOnAnOlderCopyOfTheCardSendsNothing() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        oneQuestion { gate.await(3, TimeUnit.SECONDS); json("""{"ok":true,"id":"d1","state":"answered"}""") }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "the queue") { s.current() && s.decisions.value.size == 1 }
        val copy = s.spaceDecisions("notes").single()
        val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) {}
        withContext(Dispatchers.Main) { host.answer(copy, 0, 900) }
        until(what = "the first on its way") { answersToD1().size == 1 }
        withContext(Dispatchers.Main) { host.answer(copy, 1, 900) }
        gate.countDown()
        until(what = "in") { s.decisions.value.none { it.yours } }
        withContext(Dispatchers.Main) { host.answer(copy, 1, 900) }
        Thread.sleep(300)
        assertEquals(answersToD1().toString(), 1, answersToD1().size)
    }

    /** Undo holds an answer back: the time it had been in view is the one of the press, not of the sending. */
    @Test fun anAnswerSentLaterStillSaysHowLongItWasInViewWhenPressed() = runBlocking {
        val s = queueOf("d1")
        val d = s.decisions.value.first()
        withContext(Dispatchers.Main) { s.answerSoon(d, 0, d.options[0].label, undoMs = 400, shownMs = 812) }
        until(what = "sent") { calls.any { it.startsWith("POST /v1/decisions/d1/answer") } }
        val sent = calls.first { it.startsWith("POST /v1/decisions/d1/answer") }
        assertTrue(sent, "\"shown_ms\":812" in sent && "\"label\":\"${d.options[0].label}\"" in sent)
    }

    /** A blocked card's answer names the set that was shown and how long the answer had stood there. */
    @Test fun aBlockedCardsAnswerSaysHowLongItWasInView() = runBlocking {
        val set = """{"id":"q1","session":"s1","kind":"claude-permission","title":"Allow this?","status":"open","decision":"escalate","tabs":[{"title":"","question":"Allow this?","options":[{"label":"Yes"},{"label":"No"}]}]}"""
        extra = { r ->
            when (r.url.encodedPath) {
                "/v1/questions" -> json("""{"questions":[$set]}""")
                "/v1/questions/q1", "/v1/questions/q1/answer" -> json(set)
                "/v1/decisions" -> json("""{"decisions":[]}""")
                else -> null
            }
        }
        val s = session(voice = false)
        s.setForeground(true)
        until(what = "its question") { s.current() && s.questions.value.any { it.id == "q1" } }
        val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) {}
        val blocked = dev.herdertower.phone.api.Decision(id = "b1", kind = "blocked")
        withContext(Dispatchers.Main) { host.answerSet(blocked, s.questions.value.single(), "Yes", 1_234) }
        until(what = "it goes in") { calls.any { it.startsWith("POST /v1/questions/q1/answer") } }
        val sent = calls.first { it.startsWith("POST /v1/questions/q1/answer") }
        assertTrue(sent, "\"shown\":\"q1\"" in sent && "\"shown_ms\":1234" in sent)
    }

    /** The queue with d1, whose card can be read by itself too; [now]: how it is there by then. */
    private suspend fun oneCard(now: () -> MockResponse?): TowerSession {
        val s = queueOf("d1")
        val before = extra
        extra = { r -> if (r.url.encodedPath == "/v1/decisions/d1" && r.method == "GET") now() else before(r) }
        return s
    }

    /** The connection is gone, as the session sees it. */
    @Suppress("UNCHECKED_CAST")
    private fun TowerSession.lose() {
        (TowerSession::class.java.getDeclaredField("_link").also { it.isAccessible = true }.get(this) as kotlinx.coroutines.flow.MutableStateFlow<Link>).value = Link.Retrying(5, "No answer.", 2)
        assertFalse(current())
    }

    @Test fun withoutAConnectionAHeldAnswerGoesOnlyToTheSameQuestion() = runBlocking {
        for ((card, goes) in listOf(decision("d1") to true, decision("d1").replace("Allow d1", "Allow something else") to false, again(decision("d1")) to false, decision("d1", state = "answered") to false)) {
            calls.clear()
            val s = oneCard { onlyCard(card) }
            withContext(Dispatchers.Main) { s.soon("d1"); s.lose(); s.setForeground(false) }
            until(what = "sent or given up") { s.heldAnswers.value.isEmpty() }
            assertEquals(card, if (goes) 1 else 0, sentAnswers().size)
        }
    }

    @Test fun anAnswerThatCantBeComparedIsNotSent() = runBlocking {
        val s = oneCard { json("""{"error":{"code":"starting","message":"the tower is still starting"}}""", 503) }
        withContext(Dispatchers.Main) { s.soon("d1"); s.lose(); s.sendHeld() }
        until(what = "given up") { s.heldAnswers.value.isEmpty() }
        assertEquals(emptyList<String>(), sentAnswers())
        assertTrue(s.decisions.value.single().error != null)
    }

    @Test fun theQueueIsCurrentOnlyOnceItWasRead() = runBlocking {
        tower(stays = true)
        ready = false
        val s = session(voice = false)
        assertFalse(s.current())
        s.setForeground(true)
        until(what = "the hello") { s.link.value is Link.Live }
        delay(500)
        assertFalse("connected, and the queue not read yet", s.current())
        assertEquals(0L, s.queueAt.value)
        ready = true
        until(15_000, "read at a further try") { s.current() }
        assertEquals("d1", s.decisions.value.single().id)
        assertTrue(s.queueAt.value > 0)
    }

    @Test fun aHelloAloneDoesNotMakeTheQueueNew() = runBlocking {
        tower(stays = false)
        val s = session(voice = false)
        s.setForeground(true)
        // Each stream here ends soon, and a read that a busy machine didn't finish by then waits for the next one: 1, 2, then 5 s later.
        until(15_000, "the queue") { s.decisions.value.size == 1 }
        ready = false
        // Once one is refused, one from before has had its time to come in.
        until(15_000, "a read that is refused") { refused > 0 }
        // (The stream it was read on keeps it current while it lasts, a refused read on the same one or not.)
        until(15_000, "its stream is over") { !s.current() }
        val read = s.queueAt.value
        val before = streams.size
        until(15_000, "two more hellos") { streams.size >= before + 2 }
        delay(300)
        assertFalse(s.current())
        assertTrue(read > 0)
        assertEquals("no newer than when it was read", read, s.queueAt.value)
    }

    @Test fun aQueueReadInTheBackgroundHasItsTimeButIsNotCurrent() = runBlocking {
        extra = { r -> when (r.url.encodedPath) { "/v1/decisions" -> withD1; "/v1/hello" -> json("""{"api":1,"features":["quiet"]}"""); else -> null } }
        val s = session(voice = false)
        withContext(Dispatchers.Main) { s.checkInBackground(force = true) }
        assertEquals(1, s.decisions.value.size)
        assertTrue(s.queueAt.value > 0)
        assertFalse(s.current())
    }

    @Test fun nothingIsAnsweredFromAnOldQueue() = runBlocking {
        val s = queueOf("d1")
        val said = CopyOnWriteArrayList<String>()
        val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) { said += it }
        val d = s.decisions.value.single()
        val pr = dev.herdertower.phone.api.Pr(key = "o/shop#842", repo = "o/shop", number = 842)
        withContext(Dispatchers.Main) {
            s.lose()
            host.answer(d, 0, 900)
            assertFalse("the words stay in their field", host.sendWords(d, "Do it tomorrow", 900))
            host.dismiss(d)
            host.resolve(d, pr)
        }
        delay(300)
        assertEquals(emptyList<String>(), calls.filter { it.startsWith("POST ") && ("/decisions/" in it || "/resolve" in it) })
        assertEquals(4, said.count { it.startsWith("Not connected") })
        assertTrue(s.heldAnswers.value.isEmpty())
    }

    /** The card on screen still shows the old question: putting it away, or words for it, must not meet the new one by its id. */
    @Test fun whatGoesByTheCardAloneDoesNotMeetAnotherQuestion() = runBlocking {
        val s = queueOf("d1")
        val said = CopyOnWriteArrayList<String>()
        val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) { said += it }
        val now = s.decisions.value.single()
        val shown = now.copy(title = "Another question than now", titleFull = "Another question than now")
        withContext(Dispatchers.Main) {
            host.dismiss(shown)
            host.hold(shown, "later")
            assertFalse("the words stay in their field", host.sendWords(shown, "Do it tomorrow", 900))
        }
        delay(300)
        assertEquals(emptyList<String>(), calls.filter { !it.startsWith("GET ") && "/decisions/" in it })
        assertEquals(3, said.count { "changed meanwhile" in it })
        assertTrue(s.heldAnswers.value.isEmpty())
        withContext(Dispatchers.Main) { host.dismiss(now) }
        until(what = "the card as it is now is put away") { calls.any { it.startsWith("DELETE ") && "/decisions/d1" in it } }
    }

    /** Merged one after the other, a PR can fall into conflicts more than once: its card offers the way out each time. */
    @Test fun conflictsThatComeBackCanBeResolvedAgain() = runBlocking {
        val s = queueOf("d1")
        val before = extra
        extra = { r ->
            if (r.url.encodedPath != "/v1/prs/o/shop/842/resolve") before(r)
            else json("""{"asked":true,"line":"Being fixed by shop.","fix":{"what":"conflicts","to":"s5","to_name":"shop"},"pr":{"key":"o/shop#842","repo":"o/shop","number":842,"base":"dev","state":"open","mergeable":"conflicting","fix":{"what":"conflicts","to":"s5","to_name":"shop"}}}""")
        }
        val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) {}
        val card = dev.herdertower.phone.api.Decision(id = "m1", kind = "merge")
        val pr = dev.herdertower.phone.api.Pr(key = "o/shop#842", repo = "o/shop", number = 842, base = "dev", state = "open", mergeable = "conflicting")
        fun offer(p: dev.herdertower.phone.api.Pr) = dev.herdertower.phone.ui.PrModel.resolveOffer(p, true, host.resolves[p.id])
        fun asked() = calls.count { it.startsWith("POST ") && "/resolve" in it }
        assertEquals("Resolve conflicts", offer(pr))
        withContext(Dispatchers.Main) { host.resolve(card, pr) }
        until(what = "its session on it") { s.prs.value["o/shop#842"]?.fix != null && host.resolves["o/shop#842"] !is dev.herdertower.phone.ui.ResolveStep.Asking }
        assertNull("a session is on it", offer(s.prs.value.getValue("o/shop#842")))
        withContext(Dispatchers.Main) { host.resolve(card, pr) }
        delay(200)
        assertEquals("a tap that comes late asks nobody twice", 1, asked())
        assertEquals("Resolve conflicts", offer(pr))
    }

    private fun onlyCard(d: String) = json("""{"decision":$d}""")
    private fun again(d: String) = d.dropLast(1) + ""","again":{"at_ms":77}}"""

    /** Whether the tower answers a read of the queue (with d1), or says that it is still starting. */
    @Volatile private var ready = true
    /** How many reads it has refused so. */
    @Volatile private var refused = 0
    /** Each stream ends soon unless it [stays]. */
    private fun tower(stays: Boolean) {
        extra = { r -> if (r.url.encodedPath != "/v1/decisions") null else if (ready) withD1 else starting.also { refused++ } }
        // About half a second each: its end cancels the read of the queue it set off, and a busy machine needs a moment for that.
        if (!stays) answers = listOf({
            MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(hello() + state(false) + ": ping\n\n".repeat(120)).throttleBody(100, 50, TimeUnit.MILLISECONDS).build()
        })
    }
    private val starting get() = json("""{"error":{"code":"starting","message":"the tower is still starting"}}""", 503)
    private val withD1 get() = json("""{"decisions":[${decision("d1")}]}""")

    /** Every answer waits for this, so it has to come back by itself on every connection, not only on the first. */
    @Test fun theQueueIsCurrentAgainAfterAReconnect() = runBlocking {
        tower(stays = true)
        val ends = { MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(hello() + state(false)).build() }
        answers = listOf(ends, ends, { stream(hello(), state(muted = false)) })
        val s = session(voice = false)
        s.setForeground(true)
        until(15_000, "the third stream") { streams.size >= 3 }
        until(what = "its queue is read") { s.current() }
        delay(300)
        assertTrue("and stays so", s.current())
        assertEquals(3, streams.size)
    }

    /** A tower from before the queue never sends one: it is made here from what the state brings. */
    @Test fun anOldTowersQueueIsCurrentTooAlsoAfterAReconnect() = runBlocking {
        val ends = { MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(hello(quiet = false) + state(false)).build() }
        answers = listOf({ stream(hello(quiet = false), state(muted = false)) })
        val one = session(voice = false)
        one.setForeground(true)
        until(what = "the first stream") { one.current() }
        assertEquals(false, one.decisionsSupported.value)
        withContext(Dispatchers.Main) { one.setForeground(false) }
        streams.clear()
        answers = listOf(ends, ends, { stream(hello(quiet = false), state(muted = false)) })
        val two = session(voice = false)
        two.setForeground(true)
        until(15_000, "the third stream") { streams.size >= 3 }
        until(what = "current again") { two.current() }
    }

    /** The tower brings a blocked card's title up to date with every new status line of its session: its dialog still asks the same. */
    @Test fun aBlockedCardsNewStatusLineDoesNotStopItsAnswer() = runBlocking {
        val q = """{"id":"q1","session":"s1","kind":"claude-ask","title":"Green?","status":"open","decision":"escalate","tabs":[{"title":"","question":"Green?","options":[{"label":"Yes"},{"label":"No"}]}]}"""
        fun card(title: String) = """{"id":"b1","kind":"blocked","space":"notes","title":"$title","state":"open","sessions":[{"address":"s1","name":"api","waiting":true}]}"""
        for (later in listOf("Asks to use Frobnicate", "Asks to use Frobnicate: step 2")) {
            calls.clear()
            var now = card("Asks to use Frobnicate")
            extra = { r ->
                when (r.url.encodedPath) {
                    "/v1/questions" -> json("""{"questions":[$q]}""")
                    "/v1/questions/q1", "/v1/questions/q1/answer" -> json(q)
                    "/v1/decisions/b1" -> json("""{"decision":$now}""")
                    "/v1/decisions" -> json("""{"decisions":[$now]}""")
                    else -> null
                }
            }
            val s = session(voice = false)
            s.setForeground(true)
            until(what = "card and question") { s.current() && s.decisions.value.size == 1 && s.questions.value.any { it.id == "q1" } }
            val host = dev.herdertower.phone.ui.DecisionHost(s, s.scope) {}.apply { undoMs = 60_000 }
            withContext(Dispatchers.Main) { host.answerSet(s.decisions.value.single(), s.questions.value.single(), "Yes", 900) }
            now = card(later)
            withContext(Dispatchers.Main) { s.refreshLists() }
            withContext(Dispatchers.Main) { s.sendHeld() }
            until(what = "over") { s.heldAnswers.value.isEmpty() }
            assertEquals("$later: ${s.decisions.value.firstOrNull()?.error}", 1, calls.count { it.startsWith("POST /v1/questions/q1/answer") })
        }
    }

    /** Only its age, its count, who waits, the reasons and a low risk are new: the same question. */
    @Test fun aCardThatOnlyGotOlderTakesItsAnswer() = runBlocking {
        val s = queueOf("d1")
        val before = extra
        val older = decision("d1").replace("\"first_ms\":1000,\"last_ms\":1000,\"count\":1", "\"first_ms\":500,\"last_ms\":99000,\"count\":4,\"scores\":{\"risk\":\"low\"},\"does\":[],\"summary\":\"Reads one row.\",\"title_full\":\"Allow d1\"")
            .replace("\"waiting\":1", "\"waiting\":3").replace("Production data", "it waits for you")
        assertTrue(older != decision("d1"))
        extra = { r -> if (r.url.encodedPath == "/v1/decisions" && r.method == "GET") json("""{"decisions":[$older]}""") else before(r) }
        withContext(Dispatchers.Main) { s.soon("d1") }
        withContext(Dispatchers.Main) { s.refreshLists() }
        until(what = "older") { s.decisions.value.firstOrNull()?.count == 4 }
        withContext(Dispatchers.Main) { s.sendHeld() }
        until(what = "over") { s.heldAnswers.value.isEmpty() }
        assertEquals(1, sentAnswers().size)
    }
}
