package dev.herdertower.phone.data

import android.content.Context
import android.os.Build
import android.util.Log
import dev.herdertower.phone.api.AccountsResponse
import dev.herdertower.phone.api.BehaviorChange
import dev.herdertower.phone.api.BehaviorResult
import dev.herdertower.phone.api.BehaviorsResponse
import dev.herdertower.phone.api.Question
import dev.herdertower.phone.api.QuestionsApi
import dev.herdertower.phone.api.TabAnswer
import dev.herdertower.phone.api.Agent
import dev.herdertower.phone.api.Act
import dev.herdertower.phone.api.BrainModel
import dev.herdertower.phone.api.HeldSession
import dev.herdertower.phone.api.UndoResult
import dev.herdertower.phone.api.BusySession
import dev.herdertower.phone.api.LaunchPlan
import dev.herdertower.phone.api.TowerAction
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.DecisionAnswered
import dev.herdertower.phone.api.DecisionsApi
import dev.herdertower.phone.api.FilePart
import dev.herdertower.phone.api.Mission
import dev.herdertower.phone.api.MissionsApi
import dev.herdertower.phone.api.MissionsResponse
import dev.herdertower.phone.api.Setup
import dev.herdertower.phone.api.ThreadMessage
import dev.herdertower.phone.api.VoiceResult
import dev.herdertower.phone.voice.TalkTarget
import dev.herdertower.phone.api.CertificateMismatchException
import dev.herdertower.phone.api.ChatApi
import dev.herdertower.phone.api.ChatMessage
import dev.herdertower.phone.api.MergeConfirm
import dev.herdertower.phone.api.MergeResult
import dev.herdertower.phone.api.Pr
import dev.herdertower.phone.api.PrRef
import dev.herdertower.phone.api.PrsApi
import dev.herdertower.phone.api.ActiveRoute
import dev.herdertower.phone.api.Endpoint
import dev.herdertower.phone.api.Hosts
import dev.herdertower.phone.api.TowerHost
import dev.herdertower.phone.api.UnreachableException
import dev.herdertower.phone.api.Fingerprint
import dev.herdertower.phone.api.HistoryEntry
import dev.herdertower.phone.api.Job
import dev.herdertower.phone.api.SSLMismatch
import dev.herdertower.phone.api.Screenshot
import dev.herdertower.phone.api.SpacesResponse
import dev.herdertower.phone.api.TowerApiException
import dev.herdertower.phone.api.TowerClient
import dev.herdertower.phone.api.TowerEvent
import dev.herdertower.phone.api.TowerState
import dev.herdertower.phone.api.UnauthorizedException
import dev.herdertower.phone.api.Unreachable
import dev.herdertower.phone.voice.ClipPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job as CoJob
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The connection to the tower, as the app shows it. */
sealed interface Link {
    /** No tower paired yet. */
    data object Unpaired : Link
    /** In the background a while (past [TowerSession.BACKGROUND_KEEP_MS]) and not the voice: the stream is closed on purpose, and opens again quietly when the app comes back. */
    data object Idle : Link
    /** Opening the stream; [failing] is why the last attempt failed (null on a first try), so a retry in flight still shows it. */
    data class Connecting(val attempt: Int, val failing: String? = null) : Link
    /**
     * The stream is open. [resuming]: it is being opened again after the app
     * was away (or a live stream dropped), and the app stays live meanwhile,
     * so nothing flashes "not connected"; it lands in a moment, or turns into
     * [Connecting] after [TowerSession.RESUME_GRACE_MS].
     */
    data class Live(val voice: Boolean, val resuming: Boolean = false) : Link
    /** Dropped; trying again in [seconds]. */
    data class Retrying(val seconds: Int, val reason: String, val attempt: Int) : Link
    /**
     * The Mac didn't answer for a while (shut down, asleep, away): the phone
     * stopped trying, so nothing wakes it or drains the battery. It tries
     * again when the app comes on screen, on Connect, or when the network
     * changes. [reason] is the last failure, [sinceMs] when the outage began.
     */
    data class Offline(val reason: String, val sinceMs: Long) : Link
    /** The token stopped working (revoked, or the Mac forgot this phone): pair again. */
    data class Revoked(val message: String) : Link
    /** The tower's certificate isn't the paired one. */
    data class CertificateChanged(val got: String) : Link
}

/**
 * Everything the app knows about the tower and the one event stream it
 * keeps open: the panel's feed while the app is on screen (and for a few
 * minutes after it leaves, so switching apps doesn't drop it), or the voice
 * stream (`?voice=1`) for as long as the phone is the tower's voice, screen
 * on or off (kept alive by [dev.herdertower.phone.voice.VoiceService]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TowerSession(
    private val context: Context,
    private val store: CredentialStore,
    val settings: Settings,
    /** The phone's side of Tailscale (whether its VPN is up), for saying why the Mac can't be reached. */
    private val net: PhoneNet = SystemPhoneNet(context),
    /** Finds the tower on this network by Bonjour when no stored address answers. */
    private val finder: TowerFinder = NsdTowerFinder(context),
    /** How long the tower may stay unreachable before the phone stops trying ([GIVE_UP_MS]; tests shorten it). */
    private val giveUpMs: Long = GIVE_UP_MS,
    /** And how many tries it takes at least ([GIVE_UP_TRIES]). */
    private val giveUpTries: Int = GIVE_UP_TRIES,
    /** How long the stream is held off screen, and when a dropped or silent one opens again at once (tests shorten them). */
    private val timing: StreamTiming = StreamTiming(),
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _creds = MutableStateFlow(store.load())
    val credentials: StateFlow<Credentials?> = _creds.asStateFlow()

    /** Read once, with the first call. */
    private val appVersion by lazy { dev.herdertower.phone.api.AppVersion.of(context) }

    /** The client for the route in use (the last that worked, until a connect picks again). */
    @Volatile private var client: TowerClient? = _creds.value?.let { c -> clientAt(c, c.hosts.firstOrNull { it.id == settings.lastRoute } ?: c.hosts.first()) }

    private val _activeRoute = MutableStateFlow<ActiveRoute?>(null)
    /** How the phone reaches the tower now (Wi-Fi or Tailscale), once a connect got through; shown while live. */
    val activeRoute: StateFlow<ActiveRoute?> = _activeRoute.asStateFlow()

    private val _link = MutableStateFlow<Link>(if (_creds.value == null) Link.Unpaired else Link.Idle)
    val link: StateFlow<Link> = _link.asStateFlow()

    private val _state = MutableStateFlow<TowerState?>(null)
    val state: StateFlow<TowerState?> = _state.asStateFlow()

    private val _history = MutableStateFlow<List<HistoryEntry>>(emptyList())
    /** Oldest first. */
    val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    private val _spaces = MutableStateFlow(SpacesResponse())
    val spaces: StateFlow<SpacesResponse> = _spaces.asStateFlow()

    private val _jobs = MutableStateFlow<List<Job>>(emptyList())
    val jobs: StateFlow<List<Job>> = _jobs.asStateFlow()

    private val _agents = MutableStateFlow<List<Agent>>(emptyList())
    val agents: StateFlow<List<Agent>> = _agents.asStateFlow()
    private val _unreachable = MutableStateFlow<List<Unreachable>>(emptyList())
    val unreachable: StateFlow<List<Unreachable>> = _unreachable.asStateFlow()

    private val _thread = MutableStateFlow<List<ChatMessage>>(emptyList())
    /** The tower's main chat thread, the same as the Mac panel's (oldest first). */
    val thread: StateFlow<List<ChatMessage>> = _thread.asStateFlow()

    private val _threadSupported = MutableStateFlow<Boolean?>(null)
    /** Whether the tower has the thread (`/v1/chat`); false: a tower from before, the chat is built from the history. */
    val threadSupported: StateFlow<Boolean?> = _threadSupported.asStateFlow()

    private val _threadMore = MutableStateFlow(true)
    /** Whether older messages may exist before the oldest loaded. */
    val threadMore: StateFlow<Boolean> = _threadMore.asStateFlow()

    private val _screenshots = MutableStateFlow<List<Screenshot>>(emptyList())
    /** Screenshots sessions sent, newest first. */
    val screenshots: StateFlow<List<Screenshot>> = _screenshots.asStateFlow()

    /** Screenshot images, fetched with the token and cached. */
    val images = Images(this) { context.cacheDir?.let { java.io.File(it, "thumbs") } }

    private val _accounts = MutableStateFlow(AccountsResponse())
    val accounts: StateFlow<AccountsResponse> = _accounts.asStateFlow()

    private val _voiceOn = MutableStateFlow(settings.voice && _creds.value != null)
    /** Whether this phone is (meant to be) the tower's voice. */
    val voiceOn: StateFlow<Boolean> = _voiceOn.asStateFlow()

    private val _towerName = MutableStateFlow(settings.towerName)
    /** The Mac's name for greetings: what the user set, or a guess from its address. */
    val towerName: StateFlow<String> = _towerName.asStateFlow()

    private val _route = MutableStateFlow<String?>(settings.audioRoute)
    /** Where the replies to what this phone sends are heard: "phone" or "mac" (the Mac keeps it; this is its last known value). */
    val audioRoute: StateFlow<String?> = _route.asStateFlow()

    /** After this phone asks something, the stream stays open a while even in the background, so the reply isn't missed. */
    private val _lingering = MutableStateFlow(false)
    private var lingerJob: CoJob? = null
    /**
     * The app just went to the background: the panel's feed stays open for
     * [StreamTiming.keepMs], so switching to another app and back doesn't drop it.
     */
    private val _kept = MutableStateFlow(false)
    private var keepJob: CoJob? = null
    /**
     * The connection service runs ([LinkService]): the process stays in the
     * foreground as far as Android is concerned, so the panel's feed stays
     * open off screen for as long as it runs, and retries there like the voice.
     */
    private val _held = MutableStateFlow(false)
    private val _newLayout = MutableStateFlow(settings.newLayout)
    /** The new open card and queue; off: the screens as they were. */
    val newLayout: StateFlow<Boolean> = _newLayout.asStateFlow()

    fun setNewLayout(on: Boolean) {
        settings.newLayout = on
        _newLayout.value = on
    }

    private val _stayConnected = MutableStateFlow(settings.stayConnected)
    /** Whether the connection is kept open in the background, by [LinkService] and its notification. */
    val stayConnected: StateFlow<Boolean> = _stayConnected.asStateFlow()
    /** When the app last left the screen; null while on it. */
    private var awaySince: Long? = null
    /** When the stream last brought anything (a ping at least, every 10 s): a kept stream silent for longer is dead. */
    @Volatile private var lastHeardMs = 0L

    private val _queueAt = MutableStateFlow(0L)
    /** When the queue on screen was last known to be the tower's: read, or its stream heard since. 0: not since the app started. */
    val queueAt: StateFlow<Long> = _queueAt.asStateFlow()
    /** The queue was read on the stream that is open now: from then on every change to it comes by itself. */
    private val _readHere = MutableStateFlow(false)
    /** Back from being frozen for a while: the open stream has to say something before it counts as open. */
    private val _silent = MutableStateFlow(false)

    /**
     * Whether the queue on screen is the tower's as it is now: read in this
     * connection, which still stands. Until then it is an old one: it is
     * shown with its time, "nothing needs you" is not said of it, and its
     * answers can't be tapped.
     */
    val queueCurrent: StateFlow<Boolean> = combine(_link, _readHere, _silent) { l, r, s -> isCurrent(l, r, s) }.stateIn(scope, SharingStarted.Eagerly, false)
    fun current(): Boolean = isCurrent(_link.value, _readHere.value, _silent.value)
    private fun isCurrent(link: Link, read: Boolean, silent: Boolean) = read && !silent && (link as? Link.Live)?.resuming == false

    /** Which stream this is, counted by its hello: a read asked for on the one before says nothing of this one. */
    @Volatile private var streamNo = 0

    private fun queueRead(askedOn: Int = streamNo) {
        if (askedOn == streamNo) _readHere.value = true
        _queueAt.value = System.currentTimeMillis()
    }
    /** The next stream opens quietly: the app was live when it went (or its kept stream dropped in the background). */
    private var quietNext = false
    /** The last clip heard (or seen) here, to ask for what was missed after a gap. */
    @Volatile private var lastClip: String? = settings.lastClip
        set(v) {
            field = v
            settings.lastClip = v
        }

    private val _offline = MutableStateFlow(settings.offlineSince > 0)
    /**
     * The Mac is offline: the phone gave up trying and waits for the app to
     * open, Connect, or a network change. The voice service stops, and the
     * background check is off, while it is.
     */
    val offline: StateFlow<Boolean> = _offline.asStateFlow()

    private val _foreground = MutableStateFlow(false)
    /** Whether the app is on screen (what may start a foreground service). */
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()
    /**
     * Skip the backoff: conflated, so a tap (or the Wi-Fi coming back) while
     * an attempt is still in flight isn't lost; it retries as soon as that
     * attempt fails. Drained once the stream is live.
     */
    private val retryNow = Channel<Unit>(Channel.CONFLATED)

    // Declared before init: its coroutines start at once on the main thread and read these.
    /** Network changes, settled and acted on in init (see [networkChanged]). */
    private val netChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Drops the live stream so the next connect picks the route again (the LAN first), without the retry card. */
    private val kick = Channel<Unit>(Channel.CONFLATED)
    /** The token was refused or the certificate changed: no stream until this phone pairs again. */
    private val _blocked = MutableStateFlow<Link?>(null)
    private var refreshJob: CoJob? = null

    val player = ClipPlayer(context, scope) { clip ->
        (client ?: throw IllegalStateException("not paired")).audio(clip)
    }

    init {
        _creds.value?.let { guessName(it.host) }
        scope.launch {
            // Keyed on the mode, not on each flag: with the phone as the voice, going to the background
            // or back must not reopen the voice stream (the Mac would take over mid-reply).
            // Held open off screen: a reply being waited for, or the app only just gone to the background.
            val holding = combine(_lingering, _kept, _held) { linger, kept, held -> linger || kept || held }
            combine(_creds, _voiceOn, _foreground, holding, _blocked) { c, v, fg, hold, blocked ->
                // The pairing, not its address list: the tower sending its current addresses mustn't reopen the stream.
                if (c == null) null else Want("${c.deviceId}|${c.fingerprint}|${c.token.hashCode()}", streamMode(v, fg, hold), blocked)
            }
                .distinctUntilChanged()
                .collectLatest { want ->
                    when {
                        want == null -> {
                            player.hush()
                            quietNext = false
                            _link.value = Link.Unpaired
                        }
                        want.blocked != null -> {
                            player.hush()
                            quietNext = false
                            _link.value = want.blocked
                        }
                        want.mode == StreamMode.Idle -> {
                            player.hush()
                            // Closed while live: the app coming back opens it again quietly.
                            if (_link.value is Link.Live) quietNext = true
                            Log.i(TAG, "stream: closed in the background")
                            _link.value = Link.Idle
                        }
                        else -> {
                            if (want.mode != StreamMode.Voice) player.hush()
                            // Live (another mode) or closed while live: no flash of "not connected" while it opens.
                            val quiet = quietNext || _link.value is Link.Live
                            quietNext = false
                            stream(want.mode == StreamMode.Voice, quiet)
                        }
                    }
                }
        }
        // Network changes: settle, then see whether the route still holds (or the LAN is back).
        scope.launch {
            netChanges.collectLatest {
                delay(NET_SETTLE_MS)
                recheckRoute()
            }
        }
        // While the app is on screen: refresh what isn't pushed every 20 s.
        scope.launch {
            combine(_link, _foreground) { l, fg -> l is Link.Live && fg }.distinctUntilChanged().collectLatest { on ->
                var n = 0
                while (on) {
                    delay(20_000)
                    refreshLists()
                    // The accounts change rarely: every minute (the panel re-reads them every 30 s).
                    if (++n % 3 == 0) quietly { _accounts.value = it.accounts() }
                }
            }
        }
    }

    private data class Want(val pairing: String, val mode: StreamMode, val blocked: Link?)

    /** Which stream to keep open: none, the panel's feed, or the voice stream (which also feeds the panel). */
    enum class StreamMode { Idle, Panel, Voice }

    /** What to do when the stream drops (see [afterDrop]). */
    enum class Drop {
        /** Wait the backoff and try again (the retry card shows). */
        Backoff,
        /** Open it again now; the app stays live meanwhile. */
        AtOnce,
        /** Off screen, held open only because the app just left: stop, and open it again when the app comes back. */
        StopInBackground,
    }

    /**
     * The app came on screen ([fg]) or left it. Leaving keeps the panel's feed
     * open for [StreamTiming.keepMs]; coming back within that finds it still open (a
     * stream that went silent meanwhile is replaced at once, quietly, see
     * [checkKeptStream]), and after it reopens it quietly. The flags change
     * in the order that never passes through Idle, so the stream isn't
     * dropped in between.
     */
    fun setForeground(fg: Boolean) {
        val now = System.currentTimeMillis()
        if (fg) {
            _foreground.value = true
            if (now - lastHeardMs > timing.staleMs) _silent.value = true
            keepJob?.cancel()
            _kept.value = false
            val away = awaySince?.let { now - it }
            awaySince = null
            // On screen, the cards show: their notifications go.
            decisionNotices.clearAll()
            // The app opened: the one time the phone tries again by itself after giving up.
            if (_offline.value) tryAgain() else if (away != null) checkKeptStream(away)
        } else {
            if (!_foreground.value) return
            sendHeld()
            awaySince = now
            keepJob?.cancel()
            _kept.value = true
            keepJob = scope.launch {
                delay(timing.keepMs)
                _kept.value = false
            }
            _foreground.value = false
        }
    }

    /**
     * Back on screen after [awayMs] with the stream still open: the process
     * may have been frozen or the network cut (Doze) meanwhile. What it
     * buffered arrives at once on waking, a ping at least every 10 s; a
     * stream that brought nothing for [StreamTiming.staleMs] is dead, and is replaced now
     * (the app stays live meanwhile) instead of after its read timeout.
     */
    private fun checkKeptStream(awayMs: Long) {
        scope.launch {
            delay(RESUME_CHECK_MS)
            val link = _link.value
            if (link !is Link.Live || link.resuming) return@launch
            val silent = System.currentTimeMillis() - lastHeardMs
            if (silent > timing.staleMs) {
                Log.i(TAG, "stream: back after ${awayMs / 1000} s, nothing heard for ${silent / 1000} s: opening it again quietly")
                kick.trySend(Unit)
            } else {
                Log.i(TAG, "stream: back after ${awayMs / 1000} s, still open (heard ${silent / 1000} s ago)")
            }
        }
    }

    /** Keep the connection open in the background (with its notification), or not. */
    fun setStayConnected(on: Boolean) {
        settings.stayConnected = on
        _stayConnected.value = on
    }

    /** The connection service started ([on]) or stopped: while it runs the stream is held open off screen. */
    fun setHeld(on: Boolean) {
        if (_held.value == on) return
        Log.i(TAG, if (on) "stream: held open by the connection service" else "stream: the connection service stopped")
        _held.value = on
    }

    fun setVoice(on: Boolean) {
        settings.voice = on
        _voiceOn.value = on && _creds.value != null
    }

    /** Skip the backoff wait and reconnect now; after giving up (the Mac offline), try again for another while (Connect). */
    fun reconnect() {
        if (_offline.value) tryAgain() else retryNow.trySend(Unit)
    }

    /** Leaves the offline state and tries again: a fresh window, given up again if the Mac still doesn't answer. */
    private fun tryAgain() {
        _offline.value = false
        retryNow.trySend(Unit)
    }

    /** The Mac answered: whatever gave up is back on (the background check, the counts). */
    private fun markOnline() {
        if (_offline.value) _offline.value = false
        if (settings.offlineSince != 0L) settings.offlineSince = 0L
        if (settings.missedChecks != 0) settings.missedChecks = 0
    }

    /** The phone stops trying: the Mac is offline since [sinceMs]. */
    private fun markOffline(sinceMs: Long) {
        settings.offlineSince = sinceMs
        _offline.value = true
    }

    /**
     * The phone's network changed (Wi-Fi joined or lost, Tailscale's VPN on
     * or off). Not connected: try again now. Connected: the route in use may
     * be gone (Tailscale turned off leaves the stream silent until its read
     * timeout), or the LAN may be back while on Tailscale; either way the
     * stream moves at once (see [recheckRoute]).
     */
    fun networkChanged() {
        netChanges.tryEmit(Unit)
    }


    /** The stream was dropped on purpose to move to another route. */
    private class RouteChanged : java.io.IOException("Moving to another route.")

    /** The tower ended the stream. */
    private class StreamEnded : java.io.IOException("The tower closed the connection.")

    /** After a network change has settled: is the route in use still there, and is the LAN back? */
    private suspend fun recheckRoute() {
        val c = _creds.value ?: return
        // Offline and no stream wanted (the app in the background, not the voice): one look, which turns it back on if the Mac answers.
        if (_offline.value && _link.value == Link.Idle) {
            checkInBackground(force = true)
            return
        }
        if (_offline.value) {
            tryAgain()
            return
        }
        if ((_link.value as? Link.Live)?.resuming != false) {
            retryNow.trySend(Unit)
            return
        }
        val route = _activeRoute.value?.host ?: return
        if (probe(c, route).outcome != RouteOutcome.Answered) {
            // It just failed: the next connect tries it last, not first again.
            avoidRoute = route.id
            kick.trySend(Unit)
            return
        }
        // On Tailscale and the LAN answers again (home): the direct path.
        // Only this network's LAN address: another network's would just time out.
        val ranges = net.localRanges()
        if (route.tailscale && Hosts.candidates(c.hosts, c.magicDns, null, ranges).filter { !it.tailscale && (ranges.isEmpty() || it.range in ranges) }.any { probe(c, it).outcome == RouteOutcome.Answered }) {
            kick.trySend(Unit)
        }
    }

    fun renameTower(name: String) {
        settings.towerName = name.trim()
        _towerName.value = name.trim()
    }

    /** A Mac answers to its name on the LAN (reverse DNS / mDNS): use it until the user names it. */
    private fun guessName(host: String) {
        if (settings.towerName.isNotBlank()) return
        scope.launch {
            val name = withContext(Dispatchers.IO) {
                runCatching { java.net.InetAddress.getByName(host).canonicalHostName }.getOrNull()
            }?.takeIf { it != host && !it.first().isDigit() }
                ?.substringBefore('.')
                ?.replace('-', ' ')
            if (!name.isNullOrBlank() && settings.towerName.isBlank()) _towerName.value = name
        }
    }

    private fun clientAt(c: Credentials, h: TowerHost) = TowerClient(c.endpointAt(h), { _creds.value?.token }, app = { appVersion })

    // Routes: the LAN, then Tailscale

    private sealed interface Pick {
        data class Found(val host: TowerHost) : Pick
        /** Every address answered with another certificate. */
        data class Mismatch(val got: String) : Pick
        data class Nowhere(val message: String) : Pick
    }

    private val _routeTries = MutableStateFlow<List<RouteTry>>(emptyList())
    /** What each address did on the last try (shown in the menu, and in the message when none answered). */
    val routeTries: StateFlow<List<RouteTry>> = _routeTries.asStateFlow()

    /** Why nothing answered, in words that say what to do on this phone. */
    private fun unreachable(c: Credentials): String = RouteWords.unreachable(
        tailnet = Hosts.candidates(c.hosts, c.magicDns, null).any { it.tailscale },
        vpnOn = net.vpnOn(),
        tailscaleInstalled = net.tailscaleInstalled(),
        onWifi = net.onWifi(),
        localNetworkBlocked = net.localNetworkBlocked(),
        lan = _routeTries.value.firstOrNull { !it.host.tailscale && it.outcome != RouteOutcome.Answered },
        online = net.online(),
    )

    /** Tries one address: hello over a short connect, the pinned certificate checked as everywhere. */
    private suspend fun probe(c: Credentials, h: TowerHost): RouteTry {
        val client = TowerClient(c.endpointAt(h), { _creds.value?.token }, connectTimeoutMs = PROBE_CONNECT_MS, app = { appVersion })
        val outcome = try {
            withTimeoutOrNull(PROBE_TOTAL_MS) { client.hello(); RouteOutcome.Answered } ?: RouteOutcome.TimedOut
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnauthorizedException) {
            RouteOutcome.Answered // it's there; the stream then says the token was refused
        } catch (e: TowerApiException) {
            RouteOutcome.Answered
        } catch (e: SSLMismatch) {
            return RouteTry(h, RouteOutcome.OtherCertificate, System.currentTimeMillis(), e.mismatch.got)
        } catch (e: Exception) {
            RouteOutcome.of(e)
        }
        return RouteTry(h, outcome, System.currentTimeMillis())
    }

    /**
     * Where the tower answers now: each address in turn (the LAN first, with
     * a short connect timeout), the same pinned certificate for all. One
     * address only: no probe, the stream's own connect says.
     */
    /** A route that just failed a check: tried last by the next connect (once). */
    @Volatile private var avoidRoute: String? = null

    private suspend fun pick(c: Credentials): Pick {
        val avoid = avoidRoute.also { avoidRoute = null }
        val all = Hosts.candidates(c.hosts, c.magicDns, settings.lastRoute, net.localRanges()).sortedBy { it.id == avoid }
        if (all.size <= 1) return Pick.Found(all.firstOrNull() ?: c.hosts.first())
        val tries = mutableListOf<RouteTry>()
        var got = ""
        try {
            for (h in all) {
                val t = probe(c, h)
                tries += t
                if (t.outcome == RouteOutcome.Answered) return Pick.Found(h)
                // Another machine at this address (another network's 192.168.x): not the tower, try the next.
                t.got?.let { got = it }
            }
        } finally {
            _routeTries.value = tries.toList()
        }
        if (tries.all { it.outcome == RouteOutcome.OtherCertificate }) return Pick.Mismatch(got)
        // Nothing stored answers: on Wi-Fi the Mac may be here under an address the phone hasn't seen.
        discover(c)?.let { return Pick.Found(it) }
        return Pick.Nowhere(unreachable(c))
    }

    /** When a Bonjour search last ran: once in a while, not on every retry. */
    @Volatile private var lastDiscoveryMs = 0L

    /**
     * Looks for the paired tower on this network by Bonjour (its certificate's
     * fingerprint in the service's TXT): one that answers, pinned as always,
     * with this phone's token, is stored as this network's address. No pairing
     * again. Null: not on Wi-Fi, searched a moment ago, or not found.
     */
    private suspend fun discover(c: Credentials): TowerHost? {
        if (net.onWifi() == false) {
            _search.value = Search(System.currentTimeMillis(), "not on Wi-Fi: no search")
            return null
        }
        val now = System.currentTimeMillis()
        if (now - lastDiscoveryMs < DISCOVERY_EVERY_MS) return null
        lastDiscoveryMs = now
        _search.value = Search(now, "looking for the Mac on this Wi-Fi…")
        val result = runCatching { finder.find(c.fingerprint, DISCOVERY_MS) }.getOrElse { FindResult.none("the search failed: ${it.javaClass.simpleName}") }
        for (f in result.found) {
            val t = probe(c, f.host)
            _routeTries.value = _routeTries.value.filterNot { it.host.id == t.host.id } + t
            if (t.outcome != RouteOutcome.Answered) {
                _search.value = Search(now, "${result.note}, but it ${t.outcome.words}")
                continue
            }
            val cur = _creds.value ?: return null
            val next = cur.copy(hosts = Hosts.refresh(cur.hosts, listOf(f.host.copy(lastOkMs = System.currentTimeMillis())), null))
            store.save(next)
            _creds.value = next
            f.name?.let { if (settings.towerName.isBlank()) _towerName.value = it }
            _search.value = Search(now, "${result.note}: connected, no pairing again")
            Log.i(TAG, "found the tower on this network by Bonjour")
            return f.host
        }
        if (result.found.isEmpty()) _search.value = Search(now, result.note.ifBlank { "found nothing" })
        return null
    }

    /** What the last Bonjour search did, in words, and when: shown in Settings and on the card, so a try that fails says why. */
    data class Search(val atMs: Long, val note: String)

    private val _search = MutableStateFlow<Search?>(null)
    val search: StateFlow<Search?> = _search.asStateFlow()

    /** The tower answered at [h]: noted on the stored address (its "last answered"). */
    private fun answeredAt(h: TowerHost) {
        val c = _creds.value ?: return
        val now = System.currentTimeMillis()
        // A MagicDNS name tried in place of the tailnet entry counts for it.
        val id = c.hosts.firstOrNull { it.id == h.id }?.id ?: c.hosts.firstOrNull { h.tailscale && it.tailscale }?.id ?: return
        val next = c.copy(hosts = c.hosts.map { if (it.id == id) it.copy(lastOkMs = now) else it })
        store.save(next)
        _creds.value = next
    }

    /** The client for [h], kept while the route stays the same. */
    private fun useRoute(c: Credentials, h: TowerHost): TowerClient {
        val current = client
        if (current != null && current.endpoint == c.endpointAt(h)) return current
        return clientAt(c, h).also { client = it }
    }

    private val _pairingSupported = MutableStateFlow(false)
    /** Whether the tower has `pairing`: renaming this phone from here, among the rest. */
    val pairingSupported: StateFlow<Boolean> = _pairingSupported.asStateFlow()

    private val _network = MutableStateFlow<dev.herdertower.phone.api.TowerNetwork?>(null)
    /** The network the Mac is on, as the tower says it (hello, the `hosts` event); null from a tower that doesn't. */
    val network: StateFlow<dev.herdertower.phone.api.TowerNetwork?> = _network.asStateFlow()

    /**
     * The tower's current addresses (hello, the `hosts` event, state
     * `lan_hosts`): merged into the stored ones, so the next connect tries
     * them; the stream stays. Over Tailscale the phone learns the Mac's new
     * LAN address before it needs it, and another network's is remembered.
     */
    private fun learnHosts(fresh: List<TowerHost>, dns: String?, network: dev.herdertower.phone.api.TowerNetwork? = null) {
        if (network != null) _network.value = network
        val c = _creds.value ?: return
        val hosts = Hosts.refresh(c.hosts, fresh, network ?: _network.value)
        val magic = dns?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: hosts.firstNotNullOfOrNull { it.dnsName } ?: c.magicDns
        if (hosts == c.hosts && magic == c.magicDns) return
        val next = c.copy(hosts = hosts, magicDns = magic)
        store.save(next)
        _creds.value = next
    }

    // The stream

    /** Turns a quiet open that takes too long into Connecting; cancelled once it lands or fails. */
    private var graceJob: CoJob? = null

    /**
     * Keeps the stream open until cancelled. [quiet]: the app was live a
     * moment ago (back from the background, or another mode), so it stays
     * live while this opens (see [Link.Live.resuming]).
     */
    private suspend fun stream(voice: Boolean, quiet: Boolean = false) {
        try {
            streamLoop(voice, quiet)
        } finally {
            graceJob?.cancel()
        }
    }

    private suspend fun streamLoop(voice: Boolean, startQuiet: Boolean) {
        var attempt = 0
        var failing: String? = null
        var switching = false
        var quiet = startQuiet
        // When this outage began (its first failed try); null while the tower answers.
        var downSince: Long? = null
        while (true) {
            val creds = _creds.value ?: return
            // Moving to another route: the app stays "live" until it lands (no flash of Not connected).
            // Opening again after being away: live meanwhile too, for a moment (the grace).
            val startedAt = System.currentTimeMillis()
            graceJob?.cancel()
            _readHere.value = false
            if (quiet && !switching) {
                _link.value = Link.Live(voice, resuming = true)
                val at = attempt
                graceJob = scope.launch {
                    delay(RESUME_GRACE_MS)
                    if ((_link.value as? Link.Live)?.resuming == true) _link.value = Link.Connecting(at, null)
                }
            } else if (!switching) {
                _link.value = Link.Connecting(attempt, failing)
            }
            Log.i(TAG, "stream: connecting (try ${attempt + 1}${if (voice) ", voice" else ""}${if (quiet) ", quietly" else ""})")
            switching = false
            kick.tryReceive() // a move asked for before this connect
            var route: TowerHost? = null
            var live = false
            var liveAt = 0L
            val reason = try {
                val c = when (val p = pick(creds)) {
                    is Pick.Found -> useRoute(creds, p.host).also { route = p.host }
                    is Pick.Mismatch -> {
                        block(Link.CertificateChanged(p.got))
                        return
                    }
                    is Pick.Nowhere -> throw UnreachableException(p.message, null)
                }
                // The stream, until it ends or the route is to change (network change, see recheckRoute).
                // A stream the tower ends itself (it stopped, or restarted) ends this too: merged as it is, the
                // route kicks (which never end) would keep the collect open on nothing, and the app "live" on a dead stream.
                val events = kotlinx.coroutines.flow.flow {
                    emitAll(c.events(voice))
                    throw StreamEnded()
                }
                merge(events, kick.receiveAsFlow().map<Unit, TowerEvent> { throw RouteChanged() }).collect { ev ->
                    lastHeardMs = System.currentTimeMillis()
                    _silent.value = false
                    if (_readHere.value && ev !is TowerEvent.Hello) _queueAt.value = lastHeardMs
                    if (ev is TowerEvent.Hello) {
                        streamNo++
                        _readHere.value = false
                        // What this tower has is checked once, on connecting: the Quiet Tower, or the calls from before it.
                        quiet(ev.hello.quiet)
                        ev.hello.hosts?.let { learnHosts(it, ev.hello.magicDns, ev.hello.network) } ?: ev.hello.network?.let { _network.value = it }
                        _actsSupported.value = ev.hello.acts
                        _scoresSupported.value = ev.hello.scores
                        _validationSupported.value = ev.hello.validation
                        _impactSupported.value = ev.hello.impact
                        _releasesSupported.value = ev.hello.releases
                        _mergeChainSupported.value = ev.hello.mergeChain
                        _resolveSupported.value = ev.hello.resolve
                        _progressSupported.value = ev.hello.progress
                        _scoringSupported.value = ev.hello.scoring
                        _pairingSupported.value = ev.hello.pairing
                        live = true
                        liveAt = lastHeardMs
                        graceJob?.cancel()
                        if (quiet) Log.i(TAG, "stream: open again in ${liveAt - startedAt} ms, quietly")
                        quiet = false
                        route?.let {
                            _activeRoute.value = ActiveRoute(it)
                            settings.lastRoute = it.id
                            answeredAt(it)
                        }
                        attempt = 0
                        failing = null
                        downSince = null
                        markOnline()
                        retryNow.tryReceive() // a retry asked for before this connect is done
                        _link.value = Link.Live(voice)
                        refreshAll()
                    }
                    handle(ev)
                }
                "The tower closed the connection."
            } catch (e: CancellationException) {
                throw e
            } catch (e: RouteChanged) {
                switching = true
                ""
            } catch (e: UnauthorizedException) {
                block(Link.Revoked(e.message))
                return
            } catch (e: SSLMismatch) {
                block(Link.CertificateChanged(e.mismatch.got))
                return
            } catch (e: UnreachableException) {
                // A single address (no probes): what it did, for the message and the menu.
                if (!live && route != null && _routeTries.value.none { it.host == route }) {
                    _routeTries.value = listOf(RouteTry(route!!, RouteOutcome.of(e), System.currentTimeMillis()))
                }
                // Its one address didn't answer: the Mac may be on this network under another (Bonjour). Found and
                // stored: straight on to it, no retry card.
                if (!live && route != null && creds.hosts.size <= 1 && discover(creds) != null) {
                    switching = true
                    ""
                }
                // Never got through this time: say what the phone can do about it (Tailscale off, another network).
                else if (live) e.message ?: "Connection lost." else e.message?.takeIf { it.startsWith("Can't reach the Mac") || it.startsWith("Secure connection failed") } ?: unreachable(creds)
            } catch (e: Exception) {
                e.message ?: "Connection lost."
            }
            graceJob?.cancel()
            if (switching) {
                // Straight on to the new route: no backoff, no retry card.
                attempt = 0
                failing = null
                continue
            }
            val after = System.currentTimeMillis()
            when (afterDrop(voice, _foreground.value, _lingering.value || _held.value, if (live) after - liveAt else null, timing.minLiveMs)) {
                Drop.StopInBackground -> {
                    // Only held open because the app just left the screen: no retrying off screen (Doze would make
                    // that look like the Mac being offline). It opens again, quietly, when the app comes back.
                    Log.i(TAG, "stream: dropped in the background ($reason): opening it again when the app comes back")
                    quietNext = live || _link.value is Link.Live
                    _link.value = Link.Idle
                    _kept.value = false // no longer wanted: this is cancelled
                    kotlinx.coroutines.awaitCancellation()
                }
                Drop.AtOnce -> {
                    // It had been live a while: open it again at once, the app live meanwhile.
                    Log.i(TAG, "stream: dropped after ${(after - liveAt) / 1000} s live ($reason): opening it again at once")
                    if (voice) player.hush()
                    quiet = true
                    attempt = 0
                    failing = null
                    downSince = null
                    continue
                }
                Drop.Backoff -> {}
            }
            quiet = false
            // A clip half-played when the voice dropped won't be resumed; the Mac takes over.
            if (voice) player.hush()
            attempt++
            failing = reason
            val now = System.currentTimeMillis()
            val since = downSince ?: now.also { downSince = it }
            if (givesUp(since, attempt, now, giveUpMs, giveUpTries)) {
                // Unreachable for a while: stop trying. Nothing is timed from here on; only the app opening, Connect or a
                // network change wakes this (each a fresh window).
                markOffline(since)
                _link.value = Link.Offline(reason, since)
                Log.i(TAG, "stream: the Mac is offline after $attempt tries in ${(now - since) / 1000} s: stopped trying")
                retryNow.receive()
                Log.i(TAG, "stream: trying again (the app opened, Connect, or the network changed)")
                attempt = 0
                failing = null
                downSince = null
                continue
            }
            val wait = BACKOFF[minOf(attempt - 1, BACKOFF.lastIndex)]
            _link.value = Link.Retrying(wait, reason, attempt)
            withTimeoutOrNull(wait * 1000L) { retryNow.receive() }
        }
    }

    /** Stops the stream for good (until pairing again) and says why. */
    private fun block(l: Link) {
        _link.value = l
        _blocked.value = l
    }

    private fun handle(ev: TowerEvent) {
        when (ev) {
            is TowerEvent.State -> {
                val before = _state.value
                _state.value = ev.state
                if (ev.state.lanHosts.isNotEmpty()) learnHosts(ev.state.lanHosts, ev.state.tailscale?.dnsName?.takeIf { ev.state.tailscale?.running == true })
                // While a mute this phone asked for is on its way (and just after), a state sent before it is stale.
                if (ev.state.muted != _muted.value && !_muting.value && System.currentTimeMillis() >= muteHeldUntil) mutedIs(ev.state.muted)
                if (ev.state.screenshots.isNotEmpty()) _screenshots.value = mergeShots(_screenshots.value, ev.state.screenshots)
                ev.state.questionPolicy?.let {
                    _questionPolicy.value = it
                    _questionsSupported.value = true
                    setQuestions(ev.state.questions)
                }
                // A tower from before the queue: the queue is made from what this brings.
                if (_decisionsSupported.value == false) queueRead()
                _answersWaiting.value = ev.state.answersWaiting.orEmpty().filterNot { it.target to it.atMs in backHere }
                // (The card can be open again before this says that its answer doesn't wait any more.)
                maybeBack.keys.toList().forEach { id -> (queue + heldQueue).firstOrNull { it.id == id }?.let(::wordsBack) }
                ev.state.tellLevel?.let { _tell.value = it }
                ev.state.tellVoice?.let { _tellVoice.value = it }
                ev.state.network?.let { _network.value = it }
                ev.state.brainModel?.let { _model.value = it }
                if (before != null && before.agents.map { it.address to it.status } != ev.state.agents.map { it.address to it.status }) refreshSoon()
            }
            is TowerEvent.History -> {
                _history.value = merge(_history.value, listOf(ev.entry))
                if (ev.entry.kind in setOf("job", "summary", "watch", "alert", "screenshot")) refreshSoon()
            }
            is TowerEvent.Chat -> {
                _threadSupported.value = true
                val m = ev.message
                m.act?.let(::setAct)
                if (ChatApi.inMain(m)) _thread.value = ChatApi.merge(_thread.value, listOf(m))
                m.space?.takeIf { it.isNotBlank() && ChatApi.inSpace(m, it) }?.let { sp ->
                    _spaceChats.value = _spaceChats.value + (sp to ChatApi.merge(_spaceChats.value[sp].orEmpty(), listOf(m)))
                }
                PrsApi.of(m)?.let { setPrs(listOf(it)) }
            }
            is TowerEvent.PrChanged -> {
                _prsSupported.value = true
                setPrs(listOf(ev.change.pr))
            }
            is TowerEvent.Audio -> {
                lastClip = ev.clip.id
                player.enqueue(ev.clip)
            }
            TowerEvent.Hush -> player.hush()
            TowerEvent.Pause -> player.pause()
            TowerEvent.Resume -> player.resume()
            is TowerEvent.BehaviorsChanged -> {
                _behaviorsSupported.value = true
                _lastBehaviorChange.value = ev.change
                scope.launch { loadBehaviors() }
            }
            is TowerEvent.QuestionChanged -> {
                _questionsSupported.value = true
                setQuestions(QuestionsApi.apply(_questions.value, ev.change))
            }
            is TowerEvent.DecisionsChanged -> {
                _decisionsSupported.value = true
                ev.decisions?.let { queueNo++; setDecisions(it); queueRead() } ?: scope.launch { loadDecisions() }
            }
            is TowerEvent.MissionsChanged -> {
                _missionsSupported.value = true
                ev.missions?.let { _missions.value = it } ?: scope.launch { loadMissions() }
            }
            is TowerEvent.ThreadAdded -> {
                val sp = ev.event.space ?: ev.event.message.space
                if (sp != null) _spaceThreads.value[sp]?.let { t -> _spaceThreads.value = _spaceThreads.value + (sp to t.with(listOf(ev.event.message))) }
            }
            is TowerEvent.ActionChanged -> setAction(ev.action)
            is TowerEvent.ActChanged -> setAct(ev.act)
            is TowerEvent.HostsChanged -> learnHosts(ev.update.hosts, ev.update.magicDns, ev.update.network)
            is TowerEvent.Hello, TowerEvent.Ping, is TowerEvent.Unknown -> {}
        }
    }

    // The queue: the decisions only the user can make

    private val _decisions = MutableStateFlow<List<Decision>>(emptyList())
    /** What waits for the user, in the tower's order (muted spaces left out: they are in the space's own view). */
    val decisions: StateFlow<List<Decision>> = _decisions.asStateFlow()

    private val _decisionsSupported = MutableStateFlow<Boolean?>(null)
    /**
     * Whether the tower has the queue (`/v1/decisions`). False: a tower from
     * before it, and the queue is made here from its questions and its
     * waiting PRs. Null: not known yet.
     */
    val decisionsSupported: StateFlow<Boolean?> = _decisionsSupported.asStateFlow()

    private val decisionNotices = DecisionNotices(context)

    /** What this phone did to a decision that the tower doesn't show yet, and until when it may say so. [again]: the card's, when it was done. */
    private class Mark(val state: String, val until: Long, val again: dev.herdertower.phone.api.DecisionBack?)
    private val decisionHold = mutableMapOf<String, Mark>()

    /** (One that goes on keeps what the card said at its start: the card can be open again before the reply is here.) */
    private fun mark(id: String, state: String, until: Long = System.currentTimeMillis() + ANSWERED_HOLD_MS) {
        val from = decisionHold[id]
        decisionHold[id] = Mark(state, until, if (from != null) from.again else (queue + heldQueue).firstOrNull { it.id == id }?.again)
    }
    /** Why the last answer from here didn't go in, by decision. */
    private val decisionErrors = mutableMapOf<String, String>()

    private val _answeredHere = MutableStateFlow<AnsweredHere?>(null)
    /** The last decision answered from this phone, and with what: the tower takes it off its queue at once, so the queue's list can't show that it went in. */
    val answeredHere: StateFlow<AnsweredHere?> = _answeredHere.asStateFlow()

    /** Every open decision as the tower last gave it (muted ones marked), or as it was made here, before this phone's own marks on it. */
    private var queue: List<Decision> = emptyList()

    /** Counts what changed the queue other than reading its list: a list asked for before that is an old one. */
    @Volatile private var queueNo = 0

    /** Every decision the user put on hold, as the tower last gave them (muted spaces' marked): listed apart, never counted or notified. */
    private var heldQueue: List<Decision> = emptyList()

    private val _onHold = MutableStateFlow<List<Decision>>(emptyList())
    /** The main queue's decisions on hold (a muted space's left out, as its decisions are), newest hold first: shown under On hold only. */
    val onHold: StateFlow<List<Decision>> = _onHold.asStateFlow()

    private val _over = MutableStateFlow<List<Decision>>(emptyList())
    /** What closed in the last minute, as the tower says it. Set before the list without them is. */
    val over: StateFlow<List<Decision>> = _over.asStateFlow()

    /** The cards put on hold or away and the PRs merged on this phone (by id and key), and when: from the tap on, for the queue without the card can come before the reply does. */
    private val doneHere = mutableMapOf<String, Long>()

    private fun didHere(vararg keys: String) = keys.forEach { doneHere[it] = System.currentTimeMillis() }

    /** Whether [d] is over by what the user just did on this phone (answered, held, put away, merged), its answer on its way included. */
    fun overHere(d: Decision): Boolean {
        val lately = System.currentTimeMillis() - DID_MS
        return _heldAnswers.value.any { it.decision.id == d.id } || _answeredHere.value?.let { it.decision.id == d.id && it.over == null && !it.asked && !it.lost && it.atMs > lately } == true ||
            (doneHere[d.id] ?: 0) > lately || d.prs.isNotEmpty() && d.prs.all { (doneHere[it.key] ?: 0) > lately }
    }

    /** [id] as the tower has it now, also where no list on the screen shows it: its space is muted, it is on hold. */
    fun stands(id: String): Decision? = queue.firstOrNull { it.id == id } ?: heldQueue.firstOrNull { it.id == id }

    /** What the tower sent: its queue, and what is on hold apart from it. */
    private fun setDecisions(r: dev.herdertower.phone.api.DecisionsResponse) {
        r.over?.let { _over.value = it }
        val (open, held) = DecisionsApi.split(r)
        heldQueue = held
        setDecisions(open)
    }

    private fun setDecisions(list: List<Decision>) {
        // One that carries a hold is on hold, wherever it was listed.
        heldQueue = (heldQueue.filterNot { h -> list.any { it.id == h.id && !it.held } } + list.filter { it.held }).distinctBy { it.id }
        queue = list.filterNot { it.held }
        (queue + heldQueue).forEach(::backAgain)
        // Words that were read, and their card is off every list: they were its answer.
        _answeredHere.value?.takeIf { (it.reading || it.asked || it.lost) && !listed(it.decision.id) }?.let {
            typedAnswers.remove(it.decision.id)
            _answeredHere.value = if (it.reading) it.copy(reading = false) else null
        }
        showDecisions()
        decisionNotices.follow(held(queue), background = !_foreground.value)
        // A notification shows with the app away: keep an eye on it, so it goes soon after the decision is over.
        if (!_foreground.value && noticesShowing()) onNoticeShowing?.invoke()
        deriveMissions()
    }

    /** The questions of the user's this phone has seen on a card (its id, the question's number). */
    private val askedKnown = mutableSetOf<Pair<String, Int>>()

    private fun listed(id: String) = queue.any { it.id == id } || heldQueue.any { it.id == id }

    /**
     * [d] is open again after an answer from here, and says why itself: the
     * words asked something back, the answer was taken back, or it didn't go
     * in. By a change of what it says, not by a later time: that can be when
     * the words were typed. What is noted here of that answer is over then.
     */
    private fun backAgain(d: Decision) {
        // (Only by a question that is new on it: the same words typed once more are theirs until they are sent.)
        val newlyAsked = d.askedBack.filter { askedKnown.add(d.id to it.n) }
        if (!d.open) return
        d.questionId?.let { setBack(it, d, newlyAsked) }
        wordsBack(d)
        // Another card may have been answered since: words of theirs that stand here as a question are used up all the same.
        if (_heldAnswers.value.none { it.decision.id == d.id } && _answeredHere.value?.decision?.id != d.id)
            typedAnswers[d.id]?.let { typed -> if (newlyAsked.any { it.words.trim() == typed.trim() }) typedAnswers.remove(d.id) }
        decisionHold[d.id]?.takeIf { it.state != DecisionsApi.SENDING && it.again != d.again }?.let { decisionHold.remove(d.id) }
        val a = _answeredHere.value?.takeIf { it.decision.id == d.id && it.over == null && it.again != d.again } ?: return
        // Words that were a question are used up, and the line of the answer says that they were one; those that didn't go in are there again to change.
        val asked = d.askedBack.any { it.words.trim() == a.answer.trim() }
        if (asked) typedAnswers.remove(d.id)
        // An answer that came to nothing is said too, unless they took it back themselves.
        _answeredHere.value = when {
            asked -> a.copy(reading = false, asked = true, again = d.again)
            a.reading && d.id !in takingBack -> a.copy(reading = false, lost = true, onHold = d.held, again = d.again)
            else -> null
        }
        doneHere -= d.id
        _ruleOffers.value = _ruleOffers.value.filterNot { it.id == d.id }
    }

    /** What this phone keeps for the question sets, and what became of its answers to them ([SetAnswers]). */
    private val sets = SetAnswers()
    private val _setsKept = MutableStateFlow(SetAnswers.View())
    val setsKept: StateFlow<SetAnswers.View> = _setsKept.asStateFlow()
    private fun <T> inSets(change: SetAnswers.() -> T): T = sets.change().also { _setsKept.value = sets.view() }

    /** What was picked and typed for the set [id] and hasn't gone in: there again when its page is opened again. */
    fun setDraft(id: String): SetDraft? = sets.draft(id)
    fun keepSet(q: Question, draft: SetDraft?) = inSets { keep(q, draft, cardOf(q.id)) }

    private fun cardOf(set: String): Decision? = (queue + heldQueue).firstOrNull { it.questionId == set }

    /** The card [d] of the set [id] is open and says something new ([asked]: questions of the user's among it): it can be answered again. */
    private fun setBack(id: String, d: Decision, asked: List<AskedBack>) {
        if (!inSets { cameBack(id, d.again, asked) }) return
        localStatus.remove(id)
        _questions.value = _questions.value.map { if (it.id == id && it.status == "answered") it.copy(status = "open") else it }
    }

    /** The main queue with this phone's marks: shown again whenever one of them changes. */
    private fun showDecisions() {
        _decisions.value = held(DecisionsApi.main(queue))
        _onHold.value = heldQueue.filterNot { it.muted }
    }

    /** A list read a while ago, with this phone's marks of now: a card answered since then doesn't come back until the list is read anew. */
    fun marked(list: List<Decision>): List<Decision> = held(list)

    /** [list] as this phone shows it: an answer on its way says so, one that went in isn't offered again, a failed one says why. */
    private fun held(list: List<Decision>): List<Decision> {
        val now = System.currentTimeMillis()
        decisionHold.entries.removeAll { it.value.until < now }
        return list.map { d ->
            // (A list read a while ago can have the card from before it, or open again since: only as it was answered it is marked.)
            val state = decisionHold[d.id]?.takeIf { d.state == "open" && (it.state == DecisionsApi.SENDING || it.again == d.again) }?.state
            val error = decisionErrors[d.id]
            when {
                state != null -> d.copy(state = state, error = null)
                error != null && d.error == null && d.open -> d.copy(error = error)
                else -> d
            }
        }
    }

    /** A tower without the queue: the same queue from what it does have. */
    private fun deriveDecisions() {
        if (_decisionsSupported.value != false) return
        setDecisions(DecisionsApi.fromLegacy(_questions.value, _prs.value.values, ::spaceOf, System.currentTimeMillis()))
    }

    /** The space a session is in, as far as the phone knows. */
    private fun spaceOf(address: String): String? =
        _missions.value.spaces.firstOrNull { m -> m.sessions.any { it.address == address } }?.name
            ?: _spaces.value.spaces.firstOrNull { sp -> sp.sessions.any { it.address == address } }?.space

    /**
     * Reads the queue. A read that fails for a moment (the Mac busy, the
     * network hiccuping) is tried again: the queue is what notifies, also
     * with the app in the background, where nothing else would read it again.
     */
    private suspend fun loadDecisions() {
        if (_decisionsSupported.value == false) return
        for (wait in RELOAD_WAITS_MS) {
            val c = client ?: return
            val askedOn = streamNo
            try {
                var no = queueNo
                var r = c.decisions()
                // The queue changed meanwhile (a card put on hold here, an event): this list can be from before that, and a card would
                // jump back into the queue, or out of it, until the tower's next word. Asked again.
                for (again in 1..LIST_AGAIN) {
                    if (queueNo == no) break
                    no = queueNo
                    r = c.decisions()
                }
                _decisionsSupported.value = true
                // The main queue leaves a muted space's out: those the event brought stay (they're seen, never notified).
                setDecisions(withMuted(r))
                queueRead(askedOn)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnauthorizedException) {
                return block(Link.Revoked(e.message))
            } catch (e: TowerApiException) {
                if (e.status == 404) {
                    _decisionsSupported.value = false
                    deriveDecisions()
                    queueRead(askedOn)
                }
                // A tower that is still starting says so (503), and is asked again: nothing can be answered until the queue is read.
                if (e.status < 500) return
                Log.i(TAG, "decisions: ${e.status} ${e.code}")
            } catch (e: Exception) {
                Log.i(TAG, "decisions: ${e.javaClass.simpleName}: ${e.message}")
            }
            if (wait < 0 || _link.value !is Link.Live) break
            delay(wait)
        }
        // Connected, and the queue still not read: asked again until it is.
        if (_link.value is Link.Live && !_readHere.value && rereadJob?.isActive != true) rereadJob = scope.launch {
            delay(REREAD_MS)
            rereadJob = null
            loadDecisions()
        }
    }
    private var rereadJob: kotlinx.coroutines.Job? = null

    /** The main queue as the tower read it, with a muted space's decisions the event brought kept (the call leaves them out). */
    private fun withMuted(r: dev.herdertower.phone.api.DecisionsResponse) = r.copy(
        decisions = r.decisions + queue.filter { it.muted && r.decisions.none { d -> d.id == it.id } },
        onHold = r.onHold + heldQueue.filter { it.muted && r.onHold.none { d -> d.id == it.id } },
    )

    /** One space's own decisions (a muted space's aren't in the queue), in order; none on hold. */
    suspend fun spaceDecisions(space: String): List<Decision> = spaceQueue(space).first

    /** One space's own decisions in order, and those on hold there (newest hold first). */
    suspend fun spaceQueue(space: String): Pair<List<Decision>, List<Decision>> {
        if (_decisionsSupported.value == true) {
            act { it.decisions(space) }.onSuccess { r ->
                val (open, held) = DecisionsApi.split(r)
                return held(open) to held
            }
        }
        return held(queue.filter { it.space == space }) to heldQueue.filter { it.space == space }
    }

    /**
     * Puts [d] on hold with the user's words: it leaves the queue and every
     * count at once (before the tower's event says so), and is listed under
     * On hold until it changes or is let go.
     */
    suspend fun holdDecision(d: Decision, reason: String?): Result<Decision> {
        if (d.legacy) return Result.failure(IllegalStateException("This tower can't hold a decision: answer or dismiss it."))
        didHere(d.id)
        return act { it.holdDecision(d.id, reason) }.map { got ->
            // The tower's copy, with its hold; one that came back without it is held here all the same.
            val now = (if (got.id.isBlank()) d else got).let { if (it.hold == null) it.copy(hold = dev.herdertower.phone.api.DecisionHold(reason?.trim().orEmpty(), "phone", System.currentTimeMillis())) else it }
            decisionNotices.answered(d.id)
            queueNo++
            heldQueue = listOf(now) + heldQueue.filterNot { it.id == d.id }
            queue = queue.filterNot { it.id == d.id }
            showDecisions()
            // Its space's badge drops at once too; the tower's missions event says the same soon after.
            needsIn(d.space, -1)
            deriveMissions()
            now
        }.onFailure { doneHere -= d.id }.recoverCatching { e -> DecisionsApi.closedBy(e)?.let { throw DecisionOver(DecisionsApi.closedWords(it)) } ?: throw e }
    }

    /** Lets [d] go from hold: back in the queue (counted again), its card saying why. */
    suspend fun unholdDecision(d: Decision, why: String? = null): Result<Decision> =
        act { it.unholdDecision(d.id, why) }.map { got ->
            val back = (if (got.id.isBlank()) d else got).copy(hold = null)
            queueNo++
            heldQueue = heldQueue.filterNot { it.id == d.id }
            queue = queue.filterNot { it.id == d.id } + back
            // Let go from here: seen, so it doesn't notify on this phone; and what settles it next isn't this phone's doing any more.
            decisionNotices.seenBack(back)
            doneHere -= d.id
            showDecisions()
            needsIn(d.space, +1)
            deriveMissions()
            back
        }.recoverCatching { e ->
            if (e is TowerApiException && e.code == "not_on_hold") {
                heldQueue = heldQueue.filterNot { it.id == d.id }
                showDecisions()
                scope.launch { loadDecisions() }
                d.copy(hold = null)
            } else DecisionsApi.closedBy(e)?.let { throw DecisionOver(DecisionsApi.closedWords(it)) } ?: throw e
        }

    /**
     * Answers [d] with its option [index]; the tower carries it out. A merge goes through its PR's own two steps instead.
     * [said]: what the card that was read said beside its words, where that was another copy than [d].
     */
    suspend fun answerDecision(d: Decision, index: Int, shownMs: Long? = null, said: DecisionsApi.Said = DecisionsApi.said(d, index)): Result<Unit> {
        val option = d.options.getOrNull(index) ?: return Result.failure(IllegalArgumentException("That answer isn't there any more."))
        if (d.kind == "merge" && !d.legacy) return Result.failure(IllegalStateException("A merge is done from its pull request: open the app to see what merging would do."))
        DecisionsApi.legacyQuestionId(d.id)?.let { qid ->
            val q = _questions.value.firstOrNull { it.id == qid } ?: act { it.question(qid) }.getOrElse { return Result.failure(it) }
            val choice = DecisionsApi.legacyChoice(q, option.label) ?: return Result.failure(IllegalStateException("The question changed: open it to answer."))
            // (The words of a set go in as they are: no tower compares them with what was read.)
            if (DecisionsApi.sentWith(q, option.label) != said.sends.orEmpty()) return Result.failure(AnswersChanged())
            return answerQuestion(qid, listOf(TabAnswer(0, choice)), shownMs)
        }
        // [d] is the card as it was read; the tower may have sorted or named its answers anew since.
        val now = (queue + heldQueue).firstOrNull { it.id == d.id }
        val at = if (now == null) index else DecisionsApi.placeOf(now, option.label, index) ?: return Result.failure(AnswersChanged())
        // (The same words, and another text behind them: nobody read that.)
        if (DecisionsApi.sentWith(now ?: d, at) != said.sends.orEmpty()) return Result.failure(AnswersChanged())
        val label = now?.options?.get(at)?.label ?: option.label
        return sendDecision(d.id, d, option.label) { it.answerDecision(d.id, DecisionsApi.choiceBody(at, label, shownMs, said)) }
    }

    /** Answers [d] in the user's own words. */
    suspend fun answerDecisionOther(d: Decision, text: String, shownMs: Long? = null): Result<Unit> {
        DecisionsApi.legacyQuestionId(d.id)?.let { qid ->
            return answerQuestion(qid, listOf(TabAnswer(0, dev.herdertower.phone.api.Choice.Own(text))), shownMs)
        }
        return sendDecision(d.id, d, text) { it.answerDecision(d.id, DecisionsApi.otherBody(text, shownMs, d.questionId)) }
    }

    /**
     * More for a merge card's PRs, in the user's words (all of them, or [pr]
     * alone): the tower sends it to each PR's session as a change to make.
     * The card stays open for the merge: it is never marked answered, and
     * the note shows on it at once ("You asked: …"), before the tower's
     * `decisions` event carries it.
     */
    suspend fun askMoreOnPrs(d: Decision, text: String, pr: String? = null): Result<DecisionAnswered> {
        val words = text.trim()
        if (words.isEmpty()) return Result.failure(IllegalArgumentException("Type what you want added first."))
        val sentAt = System.currentTimeMillis()
        return act { it.answerDecision(d.id, DecisionsApi.prNoteBody(words, pr)) }.onSuccess { r ->
            decisionErrors.remove(d.id)
            // Whether it is a change or a question is read first: the card says it then.
            if (r.reading) return@onSuccess
            val note = dev.herdertower.phone.api.PrNote(
                text = r.note?.takeIf { it.isNotBlank() } ?: words,
                prs = r.prs.ifEmpty { listOfNotNull(pr) },
                to = r.to, by = "phone", atMs = sentAt,
            )
            // The tower's event may have brought it already: added once.
            fun add(c: Decision) = if (c.id != d.id || c.notes.any { it.text == note.text && it.atMs >= sentAt - NOTE_SAME_MS }) c else c.copy(notes = c.notes + note)
            queue = queue.map(::add)
            heldQueue = heldQueue.map(::add)
            showDecisions()
        }.recoverCatching { e ->
            DecisionsApi.closedBy(e)?.let { over ->
                scope.launch { loadDecisions() }
                throw DecisionOver(DecisionsApi.closedWords(over))
            }
            throw e
        }
    }

    /**
     * An answer to [id] is on its way, or went in a moment ago. A screen that
     * still shows an older copy of the card asks here before it sends another.
     */
    fun taken(id: String): Boolean = decisionHold[id]?.let { it.until > System.currentTimeMillis() } == true

    /** Sent for the session, not for the screen it was tapped on: that one may go (a turned phone, another tab) before the tower has it. */
    private suspend fun sendDecision(id: String, d: Decision? = null, words: String? = null, call: suspend (TowerClient) -> DecisionAnswered): Result<Unit> =
        scope.async { sendDecisionNow(id, d, words, call) }.await()

    private suspend fun sendDecisionNow(id: String, d: Decision?, words: String?, call: suspend (TowerClient) -> DecisionAnswered): Result<Unit> {
        decisionHold.remove(id)
        mark(id, DecisionsApi.SENDING, Long.MAX_VALUE)
        val before = decisionHold[id]?.again
        decisionErrors.remove(id)
        d?.questionId?.let { set -> inSets { answeredAgain(set) } }
        showDecisions()
        return act { wentOut[id] = System.currentTimeMillis(); call(it) }.map { r ->
            if (d != null) _answeredHere.value = AnsweredHere(d, words.orEmpty(), System.currentTimeMillis(), reading = r.reading && (listed(id) || !current()), again = before)
            // A question's answer may still be going in ("answering"): the decisions event says when it's over.
            // Words that are read are neither in nor back: the card says which, however long that takes.
            mark(id, r.state.ifBlank { "answered" }, System.currentTimeMillis() + if (r.reading) READING_MS else ANSWERED_HOLD_MS)
            (queue + heldQueue).firstOrNull { it.id == id }?.let(::backAgain)
            showDecisions()
            decisionNotices.answered(id)
            unsentDone(id)
            d?.questionId?.let { set -> inSets { wentIn(set, System.currentTimeMillis() + READING_MS, d.copy(again = before)) } }
            linger()
            // The answer can become a standing rule: offered once, beside the queue.
            r.rule?.takeIf { !r.reading && it.can && !it.text.isNullOrBlank() }?.let { rule ->
                _ruleOffers.value = _ruleOffers.value.filterNot { it.id == id } + RuleOffer(id, d?.space.orEmpty(), d?.title.orEmpty(), rule.text!!, words)
            }
            Unit
        }.recoverCatching { e ->
            val over = DecisionsApi.closedBy(e) ?: throw e
            // Answered on another screen or in the session meanwhile: the card goes, nothing was sent.
            mark(id, over)
            showDecisions()
            decisionNotices.answered(id)
            scope.launch { loadDecisions() }
            throw DecisionOver(DecisionsApi.closedWords(over))
        }.onFailure { e ->
            if (e is DecisionOver) return@onFailure
            decisionHold.remove(id)
            decisionErrors[id] = notIn(e)
            showDecisions()
        }
    }

    /** Not the user's after all: it leaves the queue (a merge's PRs make no decision again while they wait). */
    suspend fun dismissDecision(d: Decision): Result<Unit> {
        DecisionsApi.legacyQuestionId(d.id)?.let { return dismissQuestion(it) }
        if (d.legacy) return Result.failure(IllegalStateException("Merge or close the pull requests: they wait until then."))
        didHere(d.id)
        return act { it.dismissDecision(d.id) }.onFailure { doneHere -= d.id }.onSuccess {
            decisionNotices.answered(d.id)
            unsentDone(d.id)
            d.questionId?.let { inSets { putAway(it) } }
            queueNo++
            // Dismissed while on hold: it leaves On hold too.
            heldQueue = heldQueue.filterNot { it.id == d.id }
            setDecisions(queue.filterNot { it.id == d.id })
        }
    }

    /**
     * [label], as a notification offered it, for [d] as it is now: only if that is still one of its answers, and none that needs a look first.
     * One that sends more than its words has no button there, so what is behind it by now was read by nobody. [question]: the set it was put up with.
     */
    private suspend fun answerSeen(d: Decision, label: String, shownMs: Long?, question: String?): Result<Unit> {
        if (!d.live) return Result.failure(DecisionOver(DecisionsApi.closedWords(d.state)))
        val i = DecisionsApi.optionNamed(d, label)
        if (i == null || DecisionsApi.needsLook(d) || DecisionsApi.sentWith(d, i).isNotEmpty()) return Result.failure(IllegalStateException("the question changed. Open it to answer."))
        return answerDecision(d, i, shownMs, DecisionsApi.said(d, i).copy(question = question))
    }

    /** Decisions whose notification's answer is on its way: a second tap on it sends nothing. */
    private val fromNotice = mutableSetOf<String>()

    /** An answer tapped on a decision's notification (the app may not be on screen, or even running), [shownMs] after that was put up or last changed. */
    suspend fun answerFromNotice(id: String, label: String, shownMs: Long? = null, withinMs: Long = NOTICE_MS, question: String? = null) {
        if (!fromNotice.add(id)) return
        // From here on it can be in, and goes on also when this has to end.
        var going: kotlinx.coroutines.Job? = null
        var card: Decision? = null
        try {
            val done = withTimeoutOrNull(withinMs) {
                // As it is on the tower now: the phone's own copy can be minutes old with the app away, and the question another one by then.
                (DecisionsApi.legacyQuestionId(id)?.let { qid -> act { it.question(qid) }.map { DecisionsApi.ofQuestion(it, "") } } ?: act { it.decision(id) })
                    .onSuccess { d ->
                        card = d
                        val job = scope.launch { answerNotice(id, d, label, shownMs, question) }
                        going = job
                        job.join()
                    }
                    // (Asked for the card first, and that failed: nothing was sent.)
                    .onFailure { noticeFailed(id, notReached(it)) }
            }
            if (done == null) noticeFailed(id, if (going == null) AWAY else UNSURE, card)
        } finally {
            if (going?.isActive != true) fromNotice -= id
        }
    }

    private suspend fun answerNotice(id: String, d: Decision, label: String, shownMs: Long?, question: String?) {
        try {
            settled(d, label, typed = false, onNotice = true) { answerSeen(d, label, shownMs, question) }
                // Over already (answered elsewhere): nothing left to say on it.
                .onSuccess { decisionNotices.answered(id) }.onFailure { if (it is DecisionOver) decisionNotices.answered(id) else noticeFailed(id, why(it), d) }
        } finally {
            fromNotice -= id
        }
    }

    /**
     * A decision's notification was swiped away: it is dismissed on the tower
     * too, so the Mac stops showing it. One made here from a question set
     * dismisses that set; a merge made here from PRs has nothing to dismiss.
     */
    suspend fun discardFromNotice(id: String): Result<Unit> {
        val d = queue.firstOrNull { it.id == id } ?: Decision(id = id)
        if (d.legacy && DecisionsApi.legacyQuestionId(id) == null) return Result.success(Unit)
        return dismissDecision(d)
            .recoverCatching { e ->
                // Over already on the tower: what was wanted.
                if (e is TowerApiException && (e.status == 404 || e.status == 409)) Unit else throw e
            }
            .onFailure { Log.i(TAG, "not dismissed on the tower: ${it.javaClass.simpleName}") }
    }

    /** Called when a decision's notification shows with the app away: the phone then checks every minute whether it is over. */
    var onNoticeShowing: (() -> Unit)? = null

    /** Whether a decision's notification shows now. */
    fun noticesShowing(): Boolean = runCatching { decisionNotices.showing().isNotEmpty() }.getOrDefault(false)

    /**
     * An answer tapped on a notification didn't go in, or nobody knows. It says so on the card as it is now, else as it was [read] for the
     * answer: with the app away the queue can be old, or empty. On screen with no notification left the card itself says it, if it is listed.
     */
    fun noticeFailed(id: String, why: String, read: Decision? = null) {
        val showing = runCatching { decisionNotices.showing() }.getOrDefault(emptySet())
        val listed = _decisions.value.firstOrNull { it.id == id }
        if (_foreground.value && id !in showing && listed != null) {
            if (listed.error == null) {
                decisionErrors[id] = why
                showDecisions()
            }
            return
        }
        val d = listed?.takeIf { current() } ?: read ?: listed ?: Decision(id = id, title = "A decision waits for you")
        decisionNotices.failed(d, if (DecisionNotices.actions(d).isEmpty()) toOpen(why) else why)
    }

    /**
     * The check the background worker makes (DecisionCheck, every 15
     * minutes while paired): with no stream open (the app closed, the phone
     * not the voice), the queue is read once, so a new decision notifies all
     * the same. With the stream open it has nothing to do: the stream follows
     * the queue. Returns what it did, for the log and the tests.
     */
    suspend fun checkInBackground(force: Boolean = false): String {
        val creds = _creds.value ?: return "not paired"
        if (_blocked.value != null) return "blocked: ${_blocked.value}"
        // A stream kept open off screen may have died while the phone slept: only one heard lately does the check's work.
        if ((_link.value as? Link.Live)?.resuming == false && System.currentTimeMillis() - lastHeardMs <= timing.staleMs) return "the stream is open"
        // The Mac is offline: no tries in the background until the app opens or the network changes ([force]).
        if (_offline.value && !force) return "the Mac is offline: not trying"
        val c = when (val p = pick(creds)) {
            is Pick.Found -> clientAt(creds, p.host)
            is Pick.Mismatch -> {
                block(Link.CertificateChanged(p.got))
                return "another certificate"
            }
            is Pick.Nowhere -> return missedCheck("unreachable: ${p.message}")
        }
        return try {
            val quiet = c.hello().features.orEmpty().contains("quiet")
            // It answered: the background check stays on, and the stream may try again.
            markOnline()
            if (quiet) {
                _decisionsSupported.value = true
                val r = c.decisions()
                setDecisions(withMuted(r))
                _queueAt.value = System.currentTimeMillis()
                "${r.decisions.count { !it.held }} open"
            } else {
                // A tower from before the queue: what needs the user is its escalated questions and its waiting PRs.
                _decisionsSupported.value = false
                setQuestions(c.questions())
                runCatching { setPrs(c.prs()) }
                deriveDecisions()
                "${_decisions.value.size} open (made here)"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnauthorizedException) {
            block(Link.Revoked(e.message))
            "revoked"
        } catch (e: UnreachableException) {
            missedCheck("unreachable: ${e.javaClass.simpleName}")
        } catch (e: Exception) {
            "failed: ${e.javaClass.simpleName}"
        }
    }

    /** A background check that missed the Mac: two in a row (15 min apart) and the phone stops checking until the app opens. */
    private fun missedCheck(what: String): String {
        val missed = settings.missedChecks + 1
        settings.missedChecks = missed
        if (missed < MISSED_CHECKS) return what
        if (!_offline.value) markOffline(System.currentTimeMillis())
        return "$what; the Mac is offline: not checking until the app opens"
    }

    /** What this tower has, from its hello: the Quiet Tower's calls, or the queue and missions made here from the ones before it. */
    private fun quiet(on: Boolean) {
        _decisionsSupported.value = on
        _missionsSupported.value = on
        if (!on) {
            deriveMissions()
            deriveDecisions()
        }
    }

    // Make it a rule: an answer given here, as a standing rule

    /** A decision answered from this phone: what was chosen or typed, and when the tower took it. */
    data class AnsweredHere(
        val decision: Decision, val answer: String, val atMs: Long,
        /** It never went in: the decision was closed first, on another screen or in its session. In words. */
        val over: String? = null,
        /** Typed words that may ask something back: the tower reads them first. */
        val reading: Boolean = false,
        /** They did: the card is open again and gets the answer. */
        val asked: Boolean = false,
        /** They didn't go in, and the card is open again: it says why (it was put on hold meanwhile). */
        val lost: Boolean = false,
        /** Its card is on hold now, not in the queue. */
        val onHold: Boolean = false,
        /** What the card said of how it came back when this was sent. */
        val again: dev.herdertower.phone.api.DecisionBack? = decision.again,
    )

    /**
     * An answer given here that the tower doesn't have yet. For a few seconds
     * it can be taken back; then it is on its way ([going]). [index]: the
     * option's place when it was tapped (its words decide); null: the user's
     * own words, or the answers to a question set ([set]).
     */
    data class HeldAnswer(
        val decision: Decision, val answer: String, val index: Int?, val fromMs: Long, val forMs: Long, val going: Boolean = false,
        val set: SetAnswer? = null,
        /** How long the answer had stood still when it was pressed: kept from then, it is sent seconds later. */
        val shownMs: Long? = null,
    ) {
        /** The user typed it: it is kept for them when it doesn't go in, or is taken back. */
        val typed: Boolean get() = index == null && set == null
    }

    /** What answers the question set [question], as it was when it was tapped. */
    data class SetAnswer(val question: Question, val answers: List<TabAnswer>)

    /** Words typed as an answer that aren't in yet, by decision: taken back or refused, they are there again to change. */
    val typedAnswers = mutableMapOf<String, String>()
    /** The same for a change asked of a merge card's sessions ("ask:" and its id) and for why a card is put on hold ("hold:"). */
    val typedElse = mutableMapOf<String, String>()

    /** The words for the card [id] arrived: used up, unless the tower still reads them (they may be a question) or they came back. */
    fun wordsWentIn(id: String) {
        maybeBack.remove(id)
        if (_answeredHere.value?.let { (it.reading || it.lost) && it.decision.id == id } != true) typedAnswers.remove(id)
        unsentDone(id)
    }

    private val _unsent = MutableStateFlow<List<Unsent>>(emptyList())
    /** Words of the user's with no card or page left to find them on, oldest first: each stays until it is copied or put away. */
    val unsent: StateFlow<List<Unsent>> by lazy { combine(_unsent, _decisions, _setsKept, _onHold) { cards, _, sets, _ ->
        // (While the tower is asked whether they are in, nothing is said of them.)
        (cards.filter { u -> u.fate != Fate.Asking && (u.over || stands(u.id) == null) } + sets.left).sortedBy { it.atMs }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList()) }

    /** Copied, put away, or in after all: those [words] for the card [id], or all of them. */
    fun unsentDone(id: String, words: String? = null) {
        _unsent.value = _unsent.value.filterNot { it.id == id && (words == null || it.isOf(id, words)) }
        inSets { done(DecisionsApi.legacyQuestionId(id) ?: id) }
    }

    /** The words typed for the card [d] are the user's to keep. */
    private fun wordsUnsent(d: Decision, words: String, fate: Fate, over: Boolean) {
        // (One made here from a question set: that has them.)
        if (words.isBlank() || DecisionsApi.legacyQuestionId(d.id) != null) return
        // (Others of theirs for it that nobody knows about stay beside them: each can be in, or lost.)
        _unsent.value = _unsent.value.filterNot { it.isOf(d.id, words) || it.id == d.id && it.fate !in setOf(Fate.Asking, Fate.Unknown) } + Unsent(d.id, d.title, words, fate, System.currentTimeMillis(), d.space, over)
    }

    /** Words typed for [d]: sent, and kept for the user when they don't go in, also when the screen they were typed on is gone by then. */
    suspend fun answerWords(d: Decision, words: String, shownMs: Long? = null): Result<Unit> =
        scope.async { settled(d, words, typed = true) { answerDecisionOther(d, words, shownMs) } }.await()

    /** One of [d]'s answers, tapped and sent at once: what became of it is found out as for typed words. */
    suspend fun answerTapped(d: Decision, index: Int, shownMs: Long? = null): Result<Unit> =
        scope.async { settled(d, d.options.getOrNull(index)?.label.orEmpty(), typed = false) { answerDecision(d, index, shownMs) } }.await()

    /** How many answers went to each card from here: the last one's fate is what the card says. */
    private val tries = mutableMapOf<String, Int>()
    /** Which of them was the last with these words whose reply was lost: that one finds out what became of them. */
    private val doubts = mutableMapOf<Pair<String, String>, Int>()

    /** When the last answer to a card, or to a question set, went out to the tower. */
    private val wentOut = mutableMapOf<String, Long>()

    /**
     * What became of [answer], sent to [d] from here by [send]. "It didn't go in" is said only when that is known. The reply can be lost on
     * the way and the answer be in: then the tower is asked, as soon as it can be reached. [onNotice]: it was tapped on a notification, which
     * says so too while it shows. [named]: the tower puts a name to it before it types; to one that goes to its question set it doesn't.
     */
    private suspend fun settled(d: Decision, answer: String, typed: Boolean, onNotice: Boolean = false, named: Boolean = true, send: suspend () -> Result<Unit>): Result<Unit> {
        // Before it goes: a question from then on is these words, an older one isn't.
        val cards = (queue + heldQueue).filter { it.id == d.id } + d
        val asked = cards.flatMap { c -> c.askedBack.map { it.n } }.toSet()
        val by = cards.first().by.takeIf { named }
        val nth = (tries[d.id] ?: 0) + 1
        tries[d.id] = nth
        val begun = System.currentTimeMillis()
        val r = send()
        // (The card can be read again first, for as long as a connection takes to give up.)
        val sentAt = listOfNotNull(wentOut[d.id], d.questionId?.let(wentOut::get)).filter { it >= begun }.maxOrNull() ?: begun
        val e = r.exceptionOrNull() ?: return r.also { wordsWentIn(d.id) }
        // (A card made here from a question set: [SetAnswers] follows that one's answer.)
        if (DecisionsApi.legacyQuestionId(d.id) != null) return r
        // Over by now: maybe by this very answer, sent before.
        if (e is DecisionOver && act { it.decision(d.id) }.getOrNull()?.let { DecisionsApi.took(it, answer, asked) } == true) {
            tookIt(d, answer)
            return Result.success(Unit)
        }
        val known = neverWentIn(e)
        // (Once in doubt, a later refusal doesn't settle the first try.)
        val before = _unsent.value.firstOrNull { it.isOf(d.id, answer) }?.fate
        if (typed) wordsUnsent(d, answer, if (known) before ?: Fate.Refused else Fate.Asking, over = e is DecisionOver)
        // (A tapped one has its line only when its card is gone by the time this is known. Words of theirs for that card go first.)
        else if (!known && _unsent.value.none { it.id == d.id && !it.isOf(d.id, answer) }) wordsUnsent(d, answer, Fate.Asking, over = false)
        if (!known) doubts[d.id to answer.trim()] = nth
        if (!known) scope.launch {
            var open = false
            var anew = false
            val took = askWhether(d.id, d.questionId, answer, asked, by = by, openFrom = sentAt + timing.typingMs) { c ->
                // (Asked anew since: a task tried again that failed again. The answer was in, and the card says why it is back.)
                anew = c.open && !DecisionsApi.sameAsking(cards.first(), c)
                open = c.open && !anew
                if (anew && tries[d.id] == nth && decisionErrors[d.id].let { it == UNSURE || it == BROKE }) {
                    decisionErrors.remove(d.id)
                    showDecisions()
                }
            }
            if (took == true) tookIt(d, answer)
            // (With another answer sent since, that one's fate is what counts: to tap this one again could undo it.)
            else if (took == false && open && tries[d.id] == nth) {
                if (d.id in decisionErrors) {
                    decisionErrors[d.id] = BROKE
                    showDecisions()
                }
                if (onNotice && d.id in runCatching { decisionNotices.showing() }.getOrDefault(emptySet())) noticeFailed(d.id, BROKE, d)
            }
            if (took != true && doubts[d.id to answer.trim()] == nth) _unsent.value = _unsent.value.mapNotNull {
                when {
                    !it.isOf(d.id, answer) || it.fate != Fate.Asking -> it
                    // (Its card is there, and can be tapped again.)
                    !typed && took == false && (open || anew) -> null
                    else -> it.copy(fate = if (took == false && !anew) Fate.Refused else Fate.Unknown)
                }
            }
        }
        return r
    }

    /** [answer] to [d] is in, though its reply never came. */
    private fun tookIt(d: Decision, answer: String) {
        decisionErrors.remove(d.id)
        _answeredHere.value = AnsweredHere(d, answer, System.currentTimeMillis())
        d.questionId?.let { set -> inSets { wentIn(set, System.currentTimeMillis() + READING_MS, d) } }
        // (Other words, typed for this card while nobody knew, are still the user's.)
        if (typedAnswers[d.id]?.trim() == answer.trim()) typedAnswers.remove(d.id)
        _unsent.value = _unsent.value.filterNot { it.isOf(d.id, answer) }
        (queue + heldQueue).firstOrNull { it.id == d.id }?.let(::backAgain)
        showDecisions()
        decisionNotices.answered(d.id)
    }

    /**
     * Whether [words], sent to the card [id] (null: none is known) or its [set], are in: as the tower says once it can be reached; null when it
     * can't tell. While it types them into the session the card is still open on it, so that says "not in" only from [openFrom] on, or when the
     * tower never had them: it writes down whose answer it is before it types, and that is [by], as when they went, twice in a row (null: it doesn't). (One of a
     * phone's stays there when it came to nothing, and says nothing of the next.) The ones that wait for their session's turn to end are in:
     * they have a line and an Undo of their own, which can come a moment after the queue. [seen]: the card, each time it was read.
     */
    private suspend fun askWhether(
        id: String?, set: String?, words: String, asked: Set<Int>?, names: List<String> = emptyList(), by: String? = null, openFrom: Long, seen: (Decision) -> Unit = {},
    ): Boolean? {
        val tower = _creds.value?.token
        var n = 0
        var untouched = 0
        while (n < ASK_TIMES || System.currentTimeMillis() < openFrom) {
            // (Not much later than an open card says something.)
            val left = openFrom - System.currentTimeMillis()
            delay(if (left > 0) minOf(n * ASK_AGAIN_MS, left) else n * ASK_AGAIN_MS)
            n++
            queueCurrent.first { it }
            if (_creds.value?.token != tower) return null
            if (_answersWaiting.value.any { w -> !w.own && (id != null && w.decision == id || set != null && w.question in setOf(set, sets.now(set))) && DecisionsApi.says(w, words) }) return true
            if (id == null) if (n > 1) return null else continue
            val early = System.currentTimeMillis() < openFrom
            act { it.decision(id) }.onSuccess { c ->
                seen(c)
                untouched = if (c.open && c.by == by && !c.by.startsWith("phone")) untouched + 1 else 0
                // (Words can be read for half a minute: until then its card is neither open nor over.)
                val took = if (c.state == "answering") null else DecisionsApi.took(c, words, asked, names)
                if (c.state != "answering" && (if (c.open) took == true || !early || untouched > 1 else took != null || n > 1)) return took
            // (A tower that is just starting, or a reply that broke off, says nothing: it is asked again.)
            }.onFailure { if (it is SSLMismatch || it is TowerApiException && it.status < 500) return null }
        }
        return null
    }

    private val _heldAnswers = MutableStateFlow<List<HeldAnswer>>(emptyList())
    /** Answers waiting to be sent or on their way, the last one given last: their cards are off the queue already. */
    val heldAnswers: StateFlow<List<HeldAnswer>> = _heldAnswers.asStateFlow()
    private var heldJob: kotlinx.coroutines.Job? = null

    /**
     * Answers [d] in [undoMs], unless it is taken back before. It goes at
     * once when another answer is given or the app leaves the screen: an
     * answer is never lost to a changed screen, and never sent twice. If the
     * app is killed first nothing was sent, and the card is still there.
     */
    fun answerSoon(d: Decision, index: Int?, answer: String, undoMs: Long = UNDO_MS, set: SetAnswer? = null, shownMs: Long? = null) {
        if (_heldAnswers.value.any { it.decision.id == d.id }) return
        sendHeld()
        val h = HeldAnswer(d, answer, index, System.currentTimeMillis(), undoMs, set = set, shownMs = shownMs)
        if (h.typed) typedAnswers[d.id] = answer
        _heldAnswers.value += h
        heldJob = scope.launch {
            delay(undoMs)
            sendHeld()
        }
    }

    /** The answer that waits, taken back: nothing was sent. Null when it is too late. */
    fun takeBack(): HeldAnswer? {
        val h = _heldAnswers.value.lastOrNull { !it.going } ?: return null
        heldJob?.cancel()
        _heldAnswers.value -= h
        return h
    }

    private val _answersWaiting = MutableStateFlow<List<dev.herdertower.phone.api.WaitingAnswer>>(emptyList())
    /** Answers the tower has that wait for their session's turn to end, the tower's own included ([DecisionsApi.waitingAnswers]). */
    val answersWaiting: StateFlow<List<dev.herdertower.phone.api.WaitingAnswer>> = _answersWaiting.asStateFlow()
    /** Those taken back here (what, and when it was given): a state from just before doesn't bring them back. */
    private val backHere = mutableSetOf<Pair<String, Long>>()

    /** [d] is the open card, and says itself what became of the words typed on it: their line has said all it had to. */
    fun backSeen(d: Decision) {
        if (_answeredHere.value?.let { it.decision.id == d.id && (it.lost || it.asked && d.news != null) } == true) _answeredHere.value = null
    }

    /** The cards whose answer is being taken back from here. */
    private val takingBack = mutableSetOf<String>()

    /** What they had typed on a card and took back, when that call's reply was lost: there again should the card come back. */
    private val maybeBack = mutableMapOf<String, String>()

    private fun wordsBack(d: Decision) {
        if (d.open && _answersWaiting.value.none { it.target == d.id }) maybeBack.remove(d.id)?.takeIf { w -> d.options.none { it.label == w } }?.let { typedAnswers.putIfAbsent(d.id, it) }
    }

    /** Too late to take an answer back: it went in, [atMs] when that is known. */
    class WentIn(val atMs: Long?) : Exception("It went in already.")

    /**
     * Takes an answer back that the tower has and that didn't go in yet: it
     * waits for its session's turn to end, or its words are still read. It
     * goes in or it is taken back, never both. Then its card is open again.
     */
    suspend fun takeBack(w: dev.herdertower.phone.api.WaitingAnswer): Result<dev.herdertower.phone.api.TakenBack> =
        // (For the session, not for the screen: that one may go before the reply is there.)
        scope.async { takeBackNow(w) }.await()

    private suspend fun takeBackNow(w: dev.herdertower.phone.api.WaitingAnswer): Result<dev.herdertower.phone.api.TakenBack> {
        takingBack += w.target
        // The list with its question open again can come before the reply does.
        val ids = setOfNotNull(w.question.takeIf { it.isNotEmpty() }, (queue + heldQueue).firstOrNull { it.id == w.target }?.questionId)
        fun notMarked() = (ids + ids.map(sets::now)).forEach(localStatus::remove)
        notMarked()
        inSets { ids.forEach { takingBack(it, true) } }
        return act { it.takeBack(w) }.also { takingBack -= w.target }.onFailure { e ->
            // Its reply can be lost, and the answer be taken back all the same: then their words mustn't be gone with it.
            val known = neverWentIn(e)
            inSets { ids.forEach { if (known) takingBack(it, false) else maybeTakenBack(it) } }
            if (!known && w.answer.isNotBlank()) {
                maybeBack[w.target] = w.answer
                (queue + heldQueue).firstOrNull { it.id == w.target }?.let(::wordsBack)
            }
        }.onSuccess { r ->
            // (Answered again before this reply came: what is marked and kept is that answer's.)
            val again = ids.filter { sets.fateOf(it) != null && !sets.goesBack(it) }.toSet()
            val open = (ids - again).let { it + it.map(sets::now) }
            open.forEach(localStatus::remove)
            _questions.value = _questions.value.map { if (it.id in open && it.status == "answered") it.copy(status = "open") else it }
            backHere += w.target to w.atMs
            _answersWaiting.value = _answersWaiting.value.filterNot { it.target == w.target }
            decisionHold.remove(w.target)
            doneHere -= w.target
            if (_answeredHere.value?.decision?.id == w.target) _answeredHere.value = null
            inSets { (ids + setOfNotNull(r.decision?.questionId)).forEach { if (goesBack(it) || it !in ids && fateOf(it) != Fate.Sending) takenBack(it) } }
            _ruleOffers.value = _ruleOffers.value.filterNot { it.id == w.target }
            r.decision?.takeIf { it.id == w.target && it.open && !it.held }?.let { d ->
                // Their own words are there again to change.
                if (w.answer.isNotBlank() && d.options.none { it.label == w.answer }) typedAnswers[d.id] = w.answer
                queueNo++
                queue = if (queue.any { it.id == d.id }) queue.map { if (it.id == d.id) d else it } else listOf(d) + queue
            } ?: scope.launch { loadDecisions() }
            showDecisions()
            deriveMissions()
        }.recoverCatching { e ->
            if ((e as? TowerApiException)?.code == "went_in") throw WentIn(e.number("at_ms"))
            throw e
        }
    }

    /** [d] as the tower has it now: from the queue when that was read in this connection ([current]), else asked for. It fails when that can't be, or when it is over. */
    private suspend fun asItIsNow(d: Decision): Result<Decision> {
        if (d.legacy) return Result.success(queue.firstOrNull { it.id == d.id } ?: d)
        if (current()) (queue + heldQueue).firstOrNull { it.id == d.id }?.let { return Result.success(it) }
        // Gone from the queue, or a muted space's, or no connection. One the tower doesn't know, it refuses by itself.
        val now = act { it.decision(d.id) }.getOrElse { e -> return if ((e as? TowerApiException)?.status == 404) Result.success(d) else Result.failure(e) }
        if (now.live) return Result.success(now)
        scope.launch { loadDecisions() }
        return Result.failure(DecisionOver(DecisionsApi.closedWords(now.state)))
    }

    /** The answer that was read isn't among the card's any more, or sends something else by now: nothing was sent. */
    private class AnswersChanged : IllegalStateException("its answers changed meanwhile. Look again.")

    /** What waits is sent now. */
    fun sendHeld() {
        val h = _heldAnswers.value.lastOrNull { !it.going } ?: return
        heldJob?.cancel()
        _heldAnswers.value = _heldAnswers.value.map { if (it === h) it.copy(going = true) else it }
        scope.launch {
            fun notSent(why: String, e: Throwable? = null): Result<Unit> {
                decisionErrors[h.decision.id] = why
                showDecisions()
                return Result.failure(e ?: IllegalStateException(why))
            }
            // The card as it is now: what was tapped seconds ago, maybe on an old copy, goes only to the same question.
            val r = settled(h.decision, h.answer, h.typed, named = h.set == null) { asItIsNow(h.decision).fold({ d ->
                // By its words: the tower may have sorted its answers anew since.
                val at = h.index?.let { i -> DecisionsApi.placeOf(d, h.answer, i)?.takeIf { DecisionsApi.sentWith(d, it) == DecisionsApi.sentWith(h.decision, i) } ?: -1 }
                when {
                    // Answered elsewhere and asked anew within the seconds: the same card to the tower, another question to the user, who may have said no on the Mac.
                    !DecisionsApi.sameAsking(h.decision, d) -> notSent("it was answered meanwhile and is asked again. Look again.")
                    h.set == null && !DecisionsApi.sameQuestion(h.decision, d) -> notSent("it changed meanwhile. Look again.")
                    h.set != null -> sendSet(h, h.set, ::notSent)
                    at == null -> answerDecisionOther(h.decision, h.answer, h.shownMs)
                    // (The queue can have moved on from [d] too: then it says so on the card as well, never only here.)
                    at >= 0 -> answerDecision(d, at, h.shownMs, DecisionsApi.said(h.decision, h.index)).onFailure { if (it is AnswersChanged) notSent(it.message.orEmpty()) }
                    else -> notSent(AnswersChanged().message.orEmpty())
                }
            }, { if (it is DecisionOver) Result.failure(it) else notSent(notReached(it)) }) }
            (r.exceptionOrNull() as? DecisionOver)?.let { _answeredHere.value = AnsweredHere(h.decision, h.answer, System.currentTimeMillis(), over = it.message) }
            _heldAnswers.value = _heldAnswers.value.filterNot { it.decision.id == h.decision.id }
        }
    }

    /** The answers to a question set, for the card they were given on: only while it still asks the same. */
    private suspend fun sendSet(h: HeldAnswer, set: SetAnswer, notSent: (String, Throwable?) -> Result<Unit>): Result<Unit> {
        fun asks(q: Question) = q.tabs.map { t -> t.question to t.options.map { it.label } }
        val q = (if (current()) _questions.value.firstOrNull { it.id == set.question.id } else act { it.question(set.question.id) }.getOrElse { return notSent(notReached(it), null) }) ?: return Result.failure(DecisionOver(DecisionsApi.closedWords("answered")))
        if (asks(q) != asks(set.question)) return notSent("its questions changed meanwhile. Look again.", null)
        return answerQuestion(q.id, set.answers, h.shownMs).onSuccess {
            _answeredHere.value = AnsweredHere(h.decision, h.answer, System.currentTimeMillis(), again = (queue + heldQueue).firstOrNull { it.id == h.decision.id }?.again)
            // Its card closes on the tower once the session's dialog is gone.
            decisionHold.remove(h.decision.id)
            mark(h.decision.id, "answered")
            showDecisions()
            decisionNotices.answered(h.decision.id)
        }.onFailure { notSent(notIn(it), it) }
    }

    /** An answer that can become a rule: [text] is what the tower would be asked; [answer] the words given. */
    data class RuleOffer(val id: String, val space: String, val title: String, val text: String, val answer: String?)

    private val _ruleOffers = MutableStateFlow<List<RuleOffer>>(emptyList())
    /** Answers just given that the tower offers to make standing rules, oldest first. */
    val ruleOffers: StateFlow<List<RuleOffer>> = _ruleOffers.asStateFlow()

    /** Asks the tower of the decision's space to add the rule; it arrives as a behavior change. */
    suspend fun makeRule(o: RuleOffer): Result<Unit> = act { it.decisionRule(o.id, o.answer) }.map { }.also { r ->
        // Sent, or not to be offered any more (409 no_rule, not_answered): the offer goes either way but for a network failure.
        if (r.isSuccess || (r.exceptionOrNull() as? TowerApiException)?.status == 409) dropRule(o)
        if (r.isSuccess) linger()
    }

    fun dropRule(o: RuleOffer) {
        _ruleOffers.value = _ruleOffers.value.filterNot { it.id == o.id }
    }

    // Acts: what the tower opened for a command, and taking it back

    private val _actsSupported = MutableStateFlow(false)
    /** Whether the tower keeps acts (receipts with undo), rules from answers and a voice level. */
    val actsSupported: StateFlow<Boolean> = _actsSupported.asStateFlow()

    private val _scoresSupported = MutableStateFlow(false)
    /** Whether the tower scores PRs: a plan's predicted PRs, and whether it merges the low-risk ones itself. */
    val scoresSupported: StateFlow<Boolean> = _scoresSupported.asStateFlow()

    private val _validationSupported = MutableStateFlow(false)
    /** Whether the tower validates planned PRs: their checks and edge cases, on the plan and on each PR. */
    val validationSupported: StateFlow<Boolean> = _validationSupported.asStateFlow()

    private val _impactSupported = MutableStateFlow(false)
    /** Whether the tower looks for who outside depends on what a PR changes (breaking changes). */
    val impactSupported: StateFlow<Boolean> = _impactSupported.asStateFlow()

    private val _releasesSupported = MutableStateFlow(false)
    /** Whether the tower keeps each space's release track (in the state). */
    val releasesSupported: StateFlow<Boolean> = _releasesSupported.asStateFlow()

    private val _mergeChainSupported = MutableStateFlow(false)
    /** Whether the tower takes a merge card's "Merge all" from the phone (else the phone merges each PR itself, in order). */
    val mergeChainSupported: StateFlow<Boolean> = _mergeChainSupported.asStateFlow()

    private val _resolveSupported = MutableStateFlow(false)
    /** Whether the tower has its session resolve a PR's conflicts at the user's word ("Resolve conflicts" on the merge sheet). */
    val resolveSupported: StateFlow<Boolean> = _resolveSupported.asStateFlow()

    /** Hands a merge card's PRs ([keys], in order) to the tower, which merges them one after the other. */
    suspend fun mergeAll(d: Decision, keys: List<String>, shownMs: Long? = null): Result<dev.herdertower.phone.api.MergeChain> = act { it.mergeAll(d.id, keys, shownMs) }

    private val _scoringSupported = MutableStateFlow(false)
    /** Whether the tower scores its recommendations (risk, confidence) and lists what it answered for the user. */
    val scoringSupported: StateFlow<Boolean> = _scoringSupported.asStateFlow()

    /** What the tower answered for the user lately, and the thresholds it answers from. */
    suspend fun answered(): Result<dev.herdertower.phone.api.AnsweredResponse> = act { it.answered() }

    private val _progressSupported = MutableStateFlow(false)
    /** Whether the tower says how working sessions' turns go, and can ask one aside. */
    val progressSupported: StateFlow<Boolean> = _progressSupported.asStateFlow()

    /** Asks a working session how it is going, without stopping it (up to ~90 s). */
    suspend fun askProgress(address: String, question: String?): Result<dev.herdertower.phone.api.ProgressAnswer> = act { it.askProgress(address, question) }

    /** Stops a chain: nothing more of it is merged. */
    suspend fun stopMerges(id: String): Result<dev.herdertower.phone.api.MergeChain> = act { it.stopMerges(id) }

    private val _acts = MutableStateFlow<Map<String, Act>>(emptyMap())
    /** Every act seen (in the chat, from its event, or undone here), as it last stood. */
    val acts: StateFlow<Map<String, Act>> = _acts.asStateFlow()

    private fun setAct(a: Act) {
        if (a.id.isNotBlank()) _acts.value = _acts.value + (a.id to a)
    }

    /**
     * Ends what an act opened. While a session of it would lose work it
     * fails with [ActHeld] (ask, then [force]); undone already, it is read
     * again and shown as it is.
     */
    suspend fun undoAct(id: String, force: Boolean = false): Result<UndoResult> = act { it.undoAct(id, force) }
        .onSuccess { r ->
            setAct(r.act)
            scope.launch {
                loadMissions()
                loadDecisions()
            }
        }
        .recoverCatching { e ->
            val t = e as? TowerApiException ?: throw e
            when {
                t.status == 409 && t.code == "held" ->
                    throw ActHeld(t.list("sessions") { dev.herdertower.phone.api.TowerJson.decodeFromJsonElement(HeldSession.serializer(), it) }, t.message)
                t.status == 409 && t.code == "undone" -> {
                    quietly { c -> c.acts().forEach(::setAct) }
                    throw IllegalStateException("It was undone already.")
                }
                else -> throw e
            }
        }

    // Spaces as missions

    private val _missions = MutableStateFlow(MissionsResponse())
    /** Every open space as a mission, the quiet ones and today's closed ones by name. */
    val missions: StateFlow<MissionsResponse> = _missions.asStateFlow()

    private val _missionsSupported = MutableStateFlow<Boolean?>(null)
    /** Whether the tower has missions (`/v1/missions`); false: they're made here from its spaces and jobs. */
    val missionsSupported: StateFlow<Boolean?> = _missionsSupported.asStateFlow()

    /** A space's count of what waits there, moved by [by] before the tower's own missions event comes. */
    private fun needsIn(space: String, by: Int) {
        if (space.isBlank() || _missionsSupported.value != true) return
        _missions.value = _missions.value.copy(spaces = _missions.value.spaces.map { if (it.name == space) it.copy(needs = (it.needs + by).coerceAtLeast(0)) else it })
    }

    private fun deriveMissions() {
        if (_missionsSupported.value != false) return
        _missions.value = MissionsApi.fromSpaces(_spaces.value, _jobs.value, _decisions.value)
    }

    /**
     * First or Drop on a finding waiting for a bug space: the line as the
     * tower has it after shows at once (the next `missions` event carries it
     * too). One that left the line meanwhile (its space opened): the missions
     * are read again, so the list shows where things are.
     */
    suspend fun moveFinding(id: String, move: dev.herdertower.phone.api.FindingMove): Result<dev.herdertower.phone.api.FindingMoved> =
        act { it.moveFinding(id, move) }
            .onSuccess { r -> if (dev.herdertower.phone.api.FindingsApi.parse(r.line) != null) _missions.value = _missions.value.copy(findings = r.line) }
            .onFailure { e -> if (e is TowerApiException && (e.code == "no_finding" || e.code == "not_in_line")) scope.launch { loadMissions() } }

    /** Pause (`true`) or Play for the bug spaces' line; the line the tower answers with is shown at once. */
    suspend fun pauseQueue(pause: Boolean): Result<dev.herdertower.phone.api.QueuePaused> =
        act { it.pauseQueue(pause) }
            .onSuccess { r -> if (dev.herdertower.phone.api.FindingsApi.parse(r.line) != null) _missions.value = _missions.value.copy(findings = r.line) }

    private suspend fun loadMissions() {
        if (_missionsSupported.value == false) return
        val c = client ?: return
        try {
            _missions.value = c.missions()
            _missionsSupported.value = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnauthorizedException) {
            block(Link.Revoked(e.message))
        } catch (e: TowerApiException) {
            if (e.status == 404) {
                _missionsSupported.value = false
                deriveMissions()
                // The queue names each decision's space from these.
                deriveDecisions()
            }
        } catch (e: Exception) {
            Log.i(TAG, "missions: ${e.javaClass.simpleName}")
        }
    }

    /** Runs a change to one space and shows the mission the tower answers with (or reads them all again). */
    private suspend fun changeMission(call: suspend (TowerClient) -> Mission?): Result<Unit> = act(call).map { m ->
        if (m == null) loadMissions()
        else _missions.value = _missions.value.let { all -> all.copy(spaces = if (all.spaces.any { it.name == m.name }) all.spaces.map { if (it.name == m.name) m else it } else all.spaces + m) }
    }

    suspend fun setGoal(space: String, goal: String, doneWhen: String?, standing: Boolean): Result<Unit> =
        changeMission { it.setGoal(space, goal, doneWhen.orEmpty(), standing) }

    suspend fun followSpace(space: String, on: Boolean): Result<Unit> = changeMission { it.follow(space, on) }

    /** Muted, a space's decisions stay in its own tower: off the queue. The queue is read again. */
    suspend fun muteSpace(space: String, on: Boolean): Result<Unit> = changeMission { it.muteSpace(space, on) }.onSuccess { loadDecisions() }

    /**
     * Closes a space: the tower answers at once with the action that ends its
     * sessions and removes its worktrees, followed in [actions]. While a
     * session there works or waits for the user it fails with [SpaceBusy]
     * (ask, then [force]: their work in progress is cut off).
     */
    suspend fun closeSpace(space: String, force: Boolean = false): Result<TowerAction> = act { it.closeSpace(space, force) }
        .recoverCatching { e ->
            val busy = e as? TowerApiException
            when {
                busy?.status == 409 && busy.code == "busy" ->
                    throw SpaceBusy(busy.list("sessions") { dev.herdertower.phone.api.TowerJson.decodeFromJsonElement(BusySession.serializer(), it) }, busy.message)
                busy?.status == 409 && busy.code == "closing" -> busy.word("action")?.let { id -> act { it.action(id) }.getOrThrow() } ?: throw e
                else -> throw e
            }
        }
        .onSuccess(::follow)

    // A space's thread: what its sessions wrote each other

    /** What a space's sessions wrote each other ([more]: older ones remain), as far as loaded. */
    data class SpaceThread(val messages: List<ThreadMessage> = emptyList(), val more: Boolean = false) {
        fun with(add: List<ThreadMessage>): SpaceThread = copy(messages = (messages + add).distinctBy { it.id.ifBlank { "${it.at}:${it.from}:${it.text.hashCode()}" } }.sortedBy { it.at })
    }

    private val _spaceThreads = MutableStateFlow<Map<String, SpaceThread>>(emptyMap())
    /** The threads of the spaces looked at, kept up to date by the `thread` event. */
    val spaceThreads: StateFlow<Map<String, SpaceThread>> = _spaceThreads.asStateFlow()

    suspend fun loadSpaceThread(space: String, limit: Int = 50): Result<SpaceThread> = act { it.thread(space, limit) }.map { r ->
        val t = SpaceThread(r.messages, r.more).let { fresh -> _spaceThreads.value[space]?.let { fresh.with(it.messages) } ?: fresh }
        _spaceThreads.value = _spaceThreads.value + (space to t)
        t
    }

    /** The messages before the oldest loaded. */
    suspend fun olderSpaceThread(space: String, limit: Int = 50): Result<Int> {
        val t = _spaceThreads.value[space] ?: return loadSpaceThread(space, limit).map { it.messages.size }
        val oldest = t.messages.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: return Result.success(0)
        return act { it.thread(space, limit, before = oldest) }.map { r ->
            _spaceThreads.value = _spaceThreads.value + (space to t.with(r.messages).copy(more = r.more))
            r.messages.size
        }
    }

    // A space's own conversation (its own tower's)

    private val _spaceChats = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    /** Each space's own conversation as far as loaded (requests, answers, receipts), kept up to date by the `chat` event. */
    val spaceChats: StateFlow<Map<String, List<ChatMessage>>> = _spaceChats.asStateFlow()

    private val _spaceChatMore = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    /** Whether a space's conversation has older messages than those loaded. */
    val spaceChatMore: StateFlow<Map<String, Boolean>> = _spaceChatMore.asStateFlow()

    suspend fun loadSpaceChat(space: String, limit: Int = 60) {
        if (_missionsSupported.value != true) return
        quietly { c ->
            val page = c.chat(limit = limit, space = space)
            val msgs = page.messages.filter { ChatApi.inSpace(it, space) }
            msgs.mapNotNull { it.act }.forEach(::setAct)
            val had = _spaceChats.value[space].orEmpty()
            _spaceChats.value = _spaceChats.value + (space to ChatApi.merge(had, msgs))
            if (had.isEmpty()) _spaceChatMore.value = _spaceChatMore.value + (space to (page.more ?: (page.messages.size >= limit)))
        }
    }

    /** Pages a space's conversation back: the messages before the oldest loaded. Returns how many came. */
    suspend fun loadOlderSpaceChat(space: String, limit: Int = 50): Int {
        val oldest = _spaceChats.value[space]?.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: return 0
        var n = 0
        quietly { c ->
            val page = c.chat(before = oldest, limit = limit, space = space)
            val msgs = page.messages.filter { ChatApi.inSpace(it, space) }
            n = msgs.size
            msgs.mapNotNull { it.act }.forEach(::setAct)
            _spaceChats.value = _spaceChats.value + (space to ChatApi.merge(_spaceChats.value[space].orEmpty(), msgs))
            _spaceChatMore.value = _spaceChatMore.value + (space to (page.more ?: (page.messages.size >= limit)))
        }
        return n
    }

    suspend fun setups(): Result<List<Setup>> = act { it.setups() }

    /** What launching [goal] would do (a dry run): the space's name, its sessions, and what the tower assumed. */
    suspend fun launchPlan(goal: String, setup: String?, name: String? = null): Result<LaunchPlan> = act { it.launchPlan(goal, setup, name) }

    /**
     * A space from one sentence: the tower answers at once with the action
     * that opens its sessions, followed in [actions] until it is done. A
     * launch already under way is the one followed.
     */
    suspend fun launch(goal: String, setup: String?, name: String? = null): Result<TowerAction> = act { it.launch(goal, setup, name) }
        .recoverCatching { e ->
            val running = (e as? TowerApiException)?.takeIf { it.status == 409 && it.code == "launching" }?.word("action") ?: throw e
            act { it.action(running) }.getOrThrow()
        }
        .onSuccess {
            follow(it)
            linger()
        }

    // Launches and closes: actions

    private val _actions = MutableStateFlow<Map<String, TowerAction>>(emptyMap())
    /** The launches and closes this phone started, as each last stood, by id. */
    val actions: StateFlow<Map<String, TowerAction>> = _actions.asStateFlow()

    private fun setAction(a: TowerAction) {
        val before = _actions.value[a.id]
        _actions.value = _actions.value + (a.id to a)
        // Over: the spaces and the queue as they are now (the action events come before theirs, or instead of them).
        if (!a.running && before?.running != false) scope.launch {
            loadMissions()
            loadDecisions()
            // A launch became an act: its undo shows in the new space.
            a.launch?.act?.takeIf { _actsSupported.value }?.let { id -> quietly { c -> setAct(c.act(id)) } }
        }
    }

    /**
     * Follows an action: its events move it, and it is asked about every few
     * seconds as well (a stream that dropped, or a tower that sends no action
     * events), until it is over or the tower no longer knows it.
     */
    private fun follow(a: TowerAction) {
        setAction(a)
        if (!a.running) return
        scope.launch {
            val until = System.currentTimeMillis() + ACTION_WATCH_MS
            while (_actions.value[a.id]?.running == true && System.currentTimeMillis() < until) {
                delay(ACTION_POLL_MS)
                if (_actions.value[a.id]?.running != true) break
                val c = client ?: break
                try {
                    setAction(c.action(a.id))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TowerApiException) {
                    // A restarted tower forgets its actions: what it did is in the missions.
                    if (e.status == 404) {
                        loadMissions()
                        break
                    }
                } catch (e: Exception) {
                    Log.i(TAG, "action: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    // The brains' model

    private val _model = MutableStateFlow<BrainModel?>(null)
    /** What the tower's brains run on; null: not known (or a tower from before the setting). */
    val model: StateFlow<BrainModel?> = _model.asStateFlow()

    /** Another model or effort (it applies when a brain starts), and/or [restart] every brain now. */
    suspend fun setModel(model: String? = null, effort: String? = null, restart: Boolean? = null): Result<BrainModel> =
        act { it.setModel(model, effort, restart) }.onSuccess { _model.value = it }

    /** Reads the model again (after a restart, the brains say what they run on). */
    suspend fun loadModel() {
        if (_missionsSupported.value != true) return
        quietly { _model.value = it.model() }
    }

    // How much the tower tells the user

    private val _tell = MutableStateFlow<String?>(null)
    /** `decisions`, `results` or `everything`; null: a tower from before the setting. */
    val tell: StateFlow<String?> = _tell.asStateFlow()

    suspend fun setTell(level: String): Result<Unit> {
        val before = _tell.value
        _tell.value = level
        return act { it.setTell(level = level) }.map { t ->
            _tell.value = t.level
            t.voice?.let { _tellVoice.value = it }
            Unit
        }.onFailure { _tell.value = before }
    }

    private val _tellVoice = MutableStateFlow<String?>(null)
    /** What the tower says out loud: `off`, `decisions` or `replies`; null: a tower from before the setting. */
    val tellVoice: StateFlow<String?> = _tellVoice.asStateFlow()

    suspend fun setTellVoice(voice: String): Result<Unit> {
        val before = _tellVoice.value
        _tellVoice.value = voice
        return act { it.setTell(voice = voice) }.map { t -> _tellVoice.value = t.voice ?: voice }.onFailure { _tellVoice.value = before }
    }

    // Asking

    /** [text] for [space]'s tower; a tower from before spaces had their own gets the space in words. */
    private fun forSpace(text: String, space: String?): String =
        if (space != null && _missionsSupported.value == false) "In the space $space: $text" else text

    /** Sends words (and files) to the main tower, or with [space] to that space's own. */
    suspend fun ask(text: String, files: List<FilePart> = emptyList(), space: String? = null): Result<Unit> =
        act { it.ask(forSpace(text, space), files, space) }.map { }

    /**
     * A take from the talk button: to the main tower as it is; for a space,
     * written down by the Mac first and then sent with that space; into a
     * field (a new space's goal), only written down.
     */
    suspend fun take(wav: ByteArray, target: TalkTarget): Result<VoiceResult> = when (target) {
        TalkTarget.Main -> act { it.voice(wav) }
        // A Quiet Tower takes a space's take itself (POST /v1/voice?space=); one from before it: written down, then asked with the space.
        is TalkTarget.Space -> if (_missionsSupported.value == true) act { it.voice(wav, target.name) } else act { c ->
            val heard = c.transcribe(wav).heard.trim()
            if (heard.isEmpty()) VoiceResult("", false) else {
                c.ask(forSpace(heard, target.name), target.name)
                VoiceResult(heard, true)
            }
        }
        is TalkTarget.Into -> act { c -> VoiceResult(c.transcribe(wav).heard.trim(), false).also { if (it.heard.isNotEmpty()) target.take(it.heard) } }
    }

    // Behaviors

    private val _behaviors = MutableStateFlow<BehaviorsResponse?>(null)
    /** How the tower works: every behavior, the fixed core; null until loaded (or a tower without them). */
    val behaviors: StateFlow<BehaviorsResponse?> = _behaviors.asStateFlow()

    private val _behaviorsSupported = MutableStateFlow(false)
    val behaviorsSupported: StateFlow<Boolean> = _behaviorsSupported.asStateFlow()

    private val _behaviorHistory = MutableStateFlow<List<BehaviorChange>>(emptyList())
    val behaviorHistory: StateFlow<List<BehaviorChange>> = _behaviorHistory.asStateFlow()

    private val _lastBehaviorChange = MutableStateFlow<BehaviorChange?>(null)
    /** The latest change seen live (from here, the Mac or the brain). */
    val lastBehaviorChange: StateFlow<BehaviorChange?> = _lastBehaviorChange.asStateFlow()

    suspend fun loadBehaviors() {
        quietly { c ->
            _behaviors.value = c.behaviors()
            _behaviorsSupported.value = true
            _behaviorHistory.value = c.behaviorHistory(30)
        }
    }

    /** Runs a behavior change and reloads (the `behaviors` event reloads too, for changes made elsewhere). */
    suspend fun changeBehavior(block: suspend (TowerClient) -> BehaviorResult): Result<BehaviorResult> =
        act(block).onSuccess { r ->
            r.change?.let { _lastBehaviorChange.value = it }
            loadBehaviors()
        }

    // Questions

    private val _questions = MutableStateFlow<List<Question>>(emptyList())
    /** The open question sets (all of them: the UI shows those for the user, [Question.forUser]). */
    val questions: StateFlow<List<Question>> = _questions.asStateFlow()

    private val _questionsSupported = MutableStateFlow(false)
    val questionsSupported: StateFlow<Boolean> = _questionsSupported.asStateFlow()

    private val _questionPolicy = MutableStateFlow<String?>(null)
    /** `normal`, `keep-moving` or `ask-everything`; null until the tower says (or it has no questions). */
    val questionPolicy: StateFlow<String?> = _questionPolicy.asStateFlow()

    /**
     * What this phone did to a question the tower doesn't show yet (id to
     * status and until when): a `state` sent before the answer landed would
     * set it back to open, and the screen would offer Submit again.
     */
    private val localStatus = mutableMapOf<String, Pair<String, Long>>()

    /** [read]: the tower listed them so; else this phone took one off its own list. */
    private fun setQuestions(list: List<Question>, read: Boolean = true) {
        val now = System.currentTimeMillis()
        localStatus.entries.removeAll { it.value.second < now }
        if (read) {
            inSets { listed(list, now) }
            // (Typing an answer moves the dialog, and the tower can read it again on the way: the same set, under another id.)
            localStatus.keys.toList().forEach { id -> sets.now(id).takeIf { it != id }?.let { localStatus.putIfAbsent(it, localStatus.getValue(id)) } }
        }
        _questions.value = list.map { q -> localStatus[q.id]?.takeIf { q.status == "open" }?.let { q.copy(status = it.first) } ?: q }
        askAboutSets()
        deriveDecisions()
    }

    /** Sets that are over, and the answer from here may have done it: the tower knows. */
    private fun askAboutSets() = inSets { asks() }.forEach { a ->
        scope.launch {
            val took = askWhether(a.card, a.id, a.words, a.asked, a.names, openFrom = a.atMs + timing.typingMs)
            inSets { told(a.id, took) }
        }
    }

    suspend fun setQuestionPolicy(policy: String): Result<String> =
        act { it.setQuestionPolicy(policy) }.onSuccess { _questionPolicy.value = it }

    /** Answers a question set; the tower types it into the session's dialog. */
    suspend fun answerQuestion(id: String, answers: List<TabAnswer>, shownMs: Long? = null): Result<Unit> = scope.async { answerQuestionNow(id, answers, shownMs) }.await()

    private suspend fun answerQuestionNow(id: String, answers: List<TabAnswer>, shownMs: Long?): Result<Unit> {
        val set = _questions.value.firstOrNull { it.id == id }
        val card = cardOf(id)
        fun status(status: String, error: String? = null, from: String? = null) {
            val at = sets.now(id)
            _questions.value = _questions.value.map { if ((it.id == id || it.id == at) && (from == null || it.status == from)) it.copy(status = status, error = error) else it }
        }
        fun local(it: Pair<String, Long>?) = setOf(id, sets.now(id)).forEach { at -> if (it == null) localStatus.remove(at) else localStatus[at] = it }
        local("answering" to Long.MAX_VALUE)
        inSets { sending(id, wordsOf(answers, set), set, card) }
        status("answering")
        // A tower without the queue: the question's card there follows.
        deriveDecisions()
        return act { wentOut[id] = System.currentTimeMillis(); it.answerQuestion(id, answers, shownMs = shownMs) }.onSuccess {
            val now = System.currentTimeMillis()
            local("answered" to now + ANSWERED_HOLD_MS)
            // (With a card that says so when its words were a question; until then they may still be read.)
            inSets { wentIn(id, now + if (card != null) READING_MS else ANSWERED_HOLD_MS) }
            status("answered", from = "answering")
            // (The card can have come back before the reply did.)
            card?.let { c -> (queue + heldQueue).firstOrNull { it.id == c.id && it.open }?.let { d -> setBack(sets.now(id), d, d.askedBack.filter { a -> c.askedBack.none { it.n == a.n } }) } }
            deriveDecisions()
            linger()
        }.onFailure { e ->
            local(null)
            // The page may have been left meanwhile, and the set may be over: then nothing else has the words.
            inSets { failed(id, neverWentIn(e), over = (e as? TowerApiException)?.code == "answered", System.currentTimeMillis(), why(e)) }
            status("failed", why(e))
            askAboutSets()
            deriveDecisions()
        }
    }

    /** The user's own words among [answers]: one of the tower's answers to [set] isn't. */
    private fun wordsOf(answers: List<TabAnswer>, set: Question?): String = answers.filter { a -> set?.recommendationsFor(a.tab).orEmpty().none { it.parsed == a.choice } }.mapNotNull {
        when (val c = it.choice) {
            is dev.herdertower.phone.api.Choice.Own -> c.text
            is dev.herdertower.phone.api.Choice.Several -> c.other
            else -> null
        }?.trim()?.takeIf(String::isNotEmpty)
    }.joinToString("\n\n")

    suspend fun dismissQuestion(id: String): Result<Unit> =
        act { it.dismissQuestion(id) }.onSuccess {
            inSets { putAway(id) }
            setQuestions(_questions.value.filterNot { q -> q.id == id }, read = false)
        }

    private suspend fun loadQuestions() {
        quietly { c ->
            val list = c.questions()
            _questionsSupported.value = true
            setQuestions(list)
            _questionPolicy.value = c.questionPolicy()
        }
    }

    // PRs the sessions opened

    private val _prs = MutableStateFlow<Map<String, Pr>>(emptyMap())
    /** The PRs the tower's sessions opened, by key (`owner/repo#n`), each as last heard: from the list, the chat and the `pr` events. */
    val prs: StateFlow<Map<String, Pr>> = _prs.asStateFlow()

    private val _prsSupported = MutableStateFlow(false)
    /** Whether the tower tracks PRs (`/v1/prs`). */
    val prsSupported: StateFlow<Boolean> = _prsSupported.asStateFlow()

    private fun setPrs(more: List<Pr>) {
        val next = PrsApi.merge(_prs.value, more)
        if (next == _prs.value) return
        _prs.value = next
        deriveDecisions()
    }

    private suspend fun loadPrs() {
        val c = client ?: return
        try {
            setPrs(c.prs())
            _prsSupported.value = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: TowerApiException) {
            // A tower from before PRs: no chips, no merging.
            if (e.status == 404) _prsSupported.value = false
        } catch (e: UnauthorizedException) {
            block(Link.Revoked(e.message))
        } catch (e: Exception) {
            Log.i(TAG, "prs: ${e.javaClass.simpleName}")
        }
    }

    /** Step one of merging [ref]: what it would do now, and the token for [merge]. The PR's copy here is updated too. */
    suspend fun confirmMerge(ref: PrRef): Result<MergeConfirm> =
        act { it.confirmMerge(ref) }.onSuccess { if (it.pr.id.isNotBlank()) setPrs(listOf(it.pr)) }

    /**
     * "Resolve conflicts" on [ref]: its session is asked to resolve them
     * (never to merge). The PR's copy here carries the fix at once, so its
     * chip and its card say "Being fixed by …" before the next `pr` event.
     * [sends]: what the card it was pressed on said that it sends.
     */
    suspend fun resolveConflicts(ref: PrRef, sends: String? = null): Result<dev.herdertower.phone.api.PrResolved> =
        act { it.resolvePr(ref, sends) }.onSuccess { r ->
            val now = r.pr?.takeIf { it.id.isNotBlank() } ?: _prs.value[ref.key]
            if (now != null) {
                val fixed = if (r.fix != null) now.copy(fix = r.fix) else now
                _prs.value = _prs.value + (fixed.id.ifBlank { ref.key } to fixed)
                deriveDecisions()
            }
        }

    /** Step two: merges with the token from [confirmMerge]; [override] after the user's second yes to failing checks. */
    suspend fun merge(ref: PrRef, token: String, override: Boolean = false, shownMs: Long? = null): Result<MergeResult> {
        didHere(ref.key)
        return act { it.merge(ref, token, override, shownMs) }.onFailure { doneHere -= ref.key }.onSuccess { r -> r.pr?.let { setPrs(listOf(it)) } }
    }

    // Reading

    private fun refreshAll() {
        scope.launch { loadThread() }
        scope.launch { loadPrs() }
        scope.launch { loadQuestions() }
        scope.launch { loadDecisions() }
        scope.launch { loadMissions() }
        scope.launch {
            if (_missionsSupported.value == true) quietly { c ->
                val t = c.tell()
                _tell.value = t.level
                t.voice?.let { _tellVoice.value = it }
            }
        }
        scope.launch { loadModel() }
        scope.launch { loadBehaviors() }
        scope.launch {
            quietly { r -> setRouteLocal(r.audioRoute().route) }
            catchUp()
            quietly { _history.value = merge(_history.value, it.history(limit = 150).entries) }
            refreshLists()
            quietly { _accounts.value = it.accounts() }
        }
    }

    private fun refreshSoon() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            delay(1000)
            refreshLists()
        }
    }

    suspend fun refreshLists() = coroutineScope {
        val a = async { quietly { _spaces.value = it.spaces() } }
        val b = async { quietly { _jobs.value = it.jobs(status = "all", limit = 100).jobs } }
        val c = async { quietly { _screenshots.value = mergeShots(_screenshots.value, it.screenshots(limit = 60).screenshots) } }
        // The queue and the missions are pushed, and read again here all the same: a missed event mustn't leave a
        // decision unseen, and what a failed first look left unknown is asked again.
        val d = async { if (_missionsSupported.value != false) loadMissions() }
        val e = async { if (_decisionsSupported.value != false) loadDecisions() }
        a.await()
        b.await()
        c.await()
        d.await()
        e.await()
        // A tower from before missions: they follow its spaces and jobs.
        deriveMissions()
        deriveDecisions()
    }

    suspend fun refreshAgents(all: Boolean = false) {
        quietly {
            val r = it.agents(all)
            _agents.value = r.agents
            _unreachable.value = r.unreachable
        }
    }

    /** The latest page of the thread (on every connect: what came while away is in it). */
    private suspend fun loadThread() {
        val c = client ?: return
        try {
            val page = c.chat(limit = 60, main = _missionsSupported.value == true)
            _threadSupported.value = true
            setPrs(page.messages.mapNotNull(PrsApi::of))
            page.messages.mapNotNull { it.act }.forEach(::setAct)
            // The newest page joins what's loaded when they overlap; after a gap (or another tower) it replaces it.
            val joins = page.messages.isEmpty() || _thread.value.any { it.id == page.messages.first().id }
            _thread.value = if (joins) ChatApi.merge(_thread.value, page.messages) else ChatApi.merge(emptyList(), page.messages)
            if (_thread.value.size == page.messages.size) _threadMore.value = page.more ?: (page.messages.size >= 60)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TowerApiException) {
            // A tower from before the thread: the chat falls back to the history.
            if (e.status == 404) _threadSupported.value = false
        } catch (e: Exception) {
            Log.i(TAG, "thread: ${e.javaClass.simpleName}")
        }
    }

    /** Pages the thread back: the messages before the oldest loaded. Returns how many came. */
    suspend fun loadOlderThread(limit: Int = 50): Int {
        val oldest = _thread.value.firstOrNull() ?: return 0
        var n = 0
        quietly { c ->
            val page = c.chat(before = oldest.id.ifBlank { oldest.at.toString() }, limit = limit, main = _missionsSupported.value == true)
            n = page.messages.size
            _thread.value = ChatApi.merge(_thread.value, page.messages)
            setPrs(page.messages.mapNotNull(PrsApi::of))
            _threadMore.value = page.more ?: (n >= limit)
        }
        return n
    }

    /** Pages back: the [limit] entries before the oldest one loaded. Returns how many came. */
    suspend fun loadOlder(limit: Int = 100): Int {
        val first = _history.value.firstOrNull()?.at ?: return 0
        var n = 0
        quietly {
            val older = it.history(limit = limit, beforeMs = first).entries
            n = older.size
            _history.value = merge(_history.value, older)
        }
        return n
    }

    private suspend fun quietly(block: suspend (TowerClient) -> Unit) {
        val c = client ?: return
        try {
            block(c)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnauthorizedException) {
            block(Link.Revoked(e.message))
        } catch (e: SSLMismatch) {
            block(Link.CertificateChanged(e.mismatch.got))
        } catch (e: Exception) {
            Log.i(TAG, "refresh failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Clips meant for this phone that came while no stream was open: the
     * recent ones are played (a reply just missed), older ones skipped (their
     * text is in the chat; old speech out of the blue would confuse).
     */
    private suspend fun catchUp() {
        val after = lastClip ?: return
        quietly { c ->
            val missed = c.missedClips(after).clips
            val now = System.currentTimeMillis()
            missed.lastOrNull()?.let { lastClip = it.id }
            missed.filter { it.atMs == 0L || now - it.atMs < RECENT_MS }.forEach { player.enqueue(it) }
        }
    }

    private fun setRouteLocal(route: String) {
        _route.value = route
        settings.audioRoute = route
    }

    /** Hear the replies to what this phone sends on the phone ("phone") or on the Mac ("mac"). */
    suspend fun setAudioRoute(route: String): Result<Unit> {
        val before = _route.value
        setRouteLocal(route) // show it at once; the Mac's answer is the truth
        return act { it.setAudioRoute(route) }.map { setRouteLocal(it.route) }.onFailure { if (before != null) setRouteLocal(before) }
    }

    /** Keep the stream open for a while after asking, even if the app goes to the background. */
    fun linger() {
        player.newTurn()
        _lingering.value = true
        lingerJob?.cancel()
        lingerJob = scope.launch {
            delay(LINGER_MS)
            _lingering.value = false
        }
    }

    /** Runs an action; errors come back as a message for the user. */
    suspend fun <T> act(block: suspend (TowerClient) -> T): Result<T> {
        val c = client ?: return Result.failure(IllegalStateException("Not paired."))
        return try {
            Result.success(block(c))
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnauthorizedException) {
            block(Link.Revoked(e.message))
            Result.failure(e)
        } catch (e: SSLMismatch) {
            block(Link.CertificateChanged(e.mismatch.got))
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Stop: quiet here at once (no waiting for the network), the rest of this
     * turn's clips ignored, and the tower told to stop and drop what's queued,
     * which also silences the Mac if it's the one speaking.
     */
    fun hush() {
        player.stop()
        // Several ways to stop can fire for one press (the button, the volume keys): tell the Mac once.
        val now = System.currentTimeMillis()
        if (now - lastHush < 500) return
        lastHush = now
        scope.launch { act { it.hush() } }
    }
    private var lastHush = 0L

    private val _muted = MutableStateFlow(false)
    /** The tower-wide mute (`tower mute`), as the tower last said: it says nothing on the Mac or any phone. */
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    private val _muting = MutableStateFlow(false)
    /** A mute or unmute this phone asked for is on its way. */
    val muting: StateFlow<Boolean> = _muting.asStateFlow()
    /** Until then, a `state` that disagrees with the mute just set is one sent before it. */
    private var muteHeldUntil = 0L

    private fun mutedIs(on: Boolean) {
        _muted.value = on
        // The tower sends nothing to say while muted; this keeps a clip already on its way quiet too.
        player.silenced = on
        // Quiet now, without arming the "rest of this reply" drop: unmuted, the next reply plays.
        if (on) player.hush() else player.newTurn()
    }

    /** A tap on the orb: mutes the whole tower (it stops talking now), or lets it talk again. Ignored while one is on its way. */
    suspend fun setMuted(on: Boolean): Result<Unit> {
        if (_muting.value) return Result.success(Unit)
        _muting.value = true
        return try {
            act { it.setMuted(on) }.map { r ->
                muteHeldUntil = System.currentTimeMillis() + MUTE_HOLD_MS
                _state.value = _state.value?.copy(muted = r.muted)
                mutedIs(r.muted)
            }
        } finally {
            _muting.value = false
        }
    }

    private val _hushWord = MutableStateFlow(settings.hushWord)
    /** Whether saying "stop" while it talks on the phone stops it. */
    val hushWord: StateFlow<Boolean> = _hushWord.asStateFlow()

    fun setHushWord(on: Boolean) {
        settings.hushWord = on
        _hushWord.value = on
    }

    // Pairing

    /**
     * Pairs with the code shown on the Mac, pinning [endpoint]'s fingerprint.
     * The token is stored encrypted and only here.
     */
    suspend fun pair(endpoint: Endpoint, code: String, name: String): Result<Credentials> =
        pair(listOf(TowerHost(Hosts.kindOf(endpoint.host), endpoint.host, endpoint.port)), null, endpoint.fingerprint, code, name)

    /**
     * Pairs over the first of [hosts] that answers (in order: the LAN, then
     * Tailscale), pinning [fingerprint] on each, and keeps every address and
     * [magicDns] for connecting later.
     */
    suspend fun pair(hosts: List<TowerHost>, magicDns: String?, fingerprint: String, code: String, name: String): Result<Credentials> = try {
        require(hosts.isNotEmpty()) { "No address to pair with." }
        // The same tower (its certificate) seen before: its stored addresses are tried too, after the QR's. A QR
        // shown at the office still pairs when the Mac has gone home since (the code is the same either way).
        val known = _creds.value?.takeIf { Fingerprint.matches(it.fingerprint, fingerprint) }
        val tries = (Hosts.candidates(hosts, magicDns, null, net.localRanges()) +
            known?.let { Hosts.candidates(it.hosts, it.magicDns, settings.lastRoute, net.localRanges()) }.orEmpty()).distinctBy { it.id }
        var answered: Pair<TowerHost, dev.herdertower.phone.api.PairResponse>? = null
        var lastError: Exception? = null
        for ((i, h) in tries.withIndex()) {
            val last = i == tries.lastIndex
            try {
                val pc = TowerClient(Endpoint(h.host, h.port, fingerprint), { null }, connectTimeoutMs = if (last) 5_000 else PROBE_CONNECT_MS, app = { appVersion })
                // This install's id: the Mac re-pairs the same device instead of adding another. A tower that
                // refuses the field (a strict older one) is asked again without it.
                val r = try {
                    pc.pair(code, name, settings.installId)
                } catch (e: TowerApiException) {
                    if (e.status == 400 && e.code != "wrong_code") pc.pair(code, name) else throw e
                }
                answered = h to r
                break
            } catch (e: UnreachableException) {
                lastError = e // not there from here: the next address
            } catch (e: SSLMismatch) {
                lastError = e // another machine at this address
            }
        }
        val (via, r) = answered ?: throw (lastError ?: UnreachableException("Can't reach the tower.", null))
        val fp = Fingerprint.normalize(r.fingerprint)
        if (fp != null && !Fingerprint.matches(fp, fingerprint)) {
            throw SSLMismatch(CertificateMismatchException(fingerprint, fp))
        }
        val before = _creds.value
        // The same tower (the same certificate) paired again, on this network or another: one entry, its addresses
        // from the QR first and the other networks it was seen on kept.
        val sameTower = before != null && Fingerprint.matches(before.fingerprint, fingerprint)
        // Then where the answer says the tower is now (a tower with `pairing`): its addresses, and the network's name.
        r.network?.let { _network.value = it }
        val fromQr = if (sameTower) Hosts.refresh(before!!.hosts, hosts, r.network ?: _network.value) else Hosts.refresh(hosts, hosts, r.network)
        val merged = r.hosts?.let { Hosts.refresh(fromQr, it, r.network) } ?: fromQr
        val first = merged.first()
        val c = Credentials(first.host, first.port, fingerprint, r.token, r.device.id, r.device.name.ifBlank { name }, merged, r.magicDns ?: magicDns ?: before?.magicDns?.takeIf { sameTower })
        store.save(c)
        client = clientAt(c, via)
        // The old pairing's token is revoked on its tower (best effort, it may be off): another tower's always,
        // the same tower's when this pairing is a new device there (pairing again over a revoked token is a no-op).
        if (before != null && before.token != c.token && (!sameTower || before.deviceId != c.deviceId)) {
            scope.launch {
                withTimeoutOrNull(10_000) {
                    runCatching { TowerClient(before.endpoint, { before.token }, app = { appVersion }).unpair() }
                        .onFailure { Log.i(TAG, "old pairing not revoked: ${it.javaClass.simpleName}") }
                }
            }
        }
        // Another tower (or the same one again): nothing from before carries over.
        forgetTower(sameTower = sameTower)
        r.network?.let { _network.value = it }
        settings.lastRoute = via.id
        _creds.value = c
        guessName(c.host)
        Result.success(c)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** This phone's name on the Mac (`PATCH /v1/device`), kept here too. */
    suspend fun renameDevice(name: String): Result<Unit> = act { it.renameDevice(name.trim()) }.map { d ->
        _creds.value?.let { c ->
            val next = c.copy(deviceName = d.name.ifBlank { name.trim() })
            store.save(next)
            _creds.value = next
        }
        Unit
    }

    /** Forgets the tower; with [tellTower] also revokes this phone's token on the Mac first. */
    suspend fun unpair(tellTower: Boolean) {
        if (tellTower) act { it.unpair() }
        setVoice(false)
        player.hush()
        store.clear()
        client = null
        _creds.value = null
        forgetTower(sameTower = false)
    }

    /** Drops everything learnt from the tower (on unpairing, or pairing again); [sameTower] keeps its name. */
    private fun forgetTower(sameTower: Boolean) {
        _blocked.value = null
        _state.value = null
        _history.value = emptyList()
        _spaces.value = SpacesResponse()
        _jobs.value = emptyList()
        _agents.value = emptyList()
        _unreachable.value = emptyList()
        _screenshots.value = emptyList()
        _thread.value = emptyList()
        _threadSupported.value = null
        _threadMore.value = true
        _accounts.value = AccountsResponse()
        _behaviors.value = null
        _behaviorsSupported.value = false
        _behaviorHistory.value = emptyList()
        _lastBehaviorChange.value = null
        localStatus.clear()
        // (The same tower paired again: what they typed is still about its questions.)
        if (!sameTower) {
            inSets { clear() }
            _unsent.value = emptyList()
            typedAnswers.clear()
            typedElse.clear()
        }
        _questions.value = emptyList()
        _questionsSupported.value = false
        _questionPolicy.value = null
        _prs.value = emptyMap()
        _prsSupported.value = false
        decisionHold.clear()
        decisionErrors.clear()
        doneHere.clear()
        _over.value = emptyList()
        heldJob?.cancel()
        _heldAnswers.value = emptyList()
        _answersWaiting.value = emptyList()
        backHere.clear()
        maybeBack.clear()
        tries.clear()
        doubts.clear()
        wentOut.clear()
        queue = emptyList()
        _decisions.value = emptyList()
        _decisionsSupported.value = null
        // The same tower paired again keeps what was seen: its decisions don't all notify a second time.
        if (!sameTower) {
            decisionNotices.forget()
            _network.value = null
        }
        _missions.value = MissionsResponse()
        _missionsSupported.value = null
        _tell.value = null
        _model.value = null
        _actions.value = emptyMap()
        _acts.value = emptyMap()
        _actsSupported.value = false
        _scoresSupported.value = false
        _validationSupported.value = false
        _impactSupported.value = false
        _releasesSupported.value = false
        _mergeChainSupported.value = false
        _resolveSupported.value = false
        _progressSupported.value = false
        _scoringSupported.value = false
        _ruleOffers.value = emptyList()
        _tellVoice.value = null
        _spaceThreads.value = emptyMap()
        _spaceChats.value = emptyMap()
        _spaceChatMore.value = emptyMap()
        images.clear() // another tower's pictures could share an id
        lastClip = null
        _route.value = null
        settings.audioRoute = null
        muteHeldUntil = 0
        mutedIs(false)
        _activeRoute.value = null
        _routeTries.value = emptyList()
        settings.lastRoute = null
        if (!sameTower) renameTower("")
    }

    companion object {
        /** Trying one address of several: a LAN that isn't there gives up in this long, then Tailscale is tried. */
        const val PROBE_CONNECT_MS = 2_500L
        /** And the whole look at one address (connect, TLS, hello). */
        const val PROBE_TOTAL_MS = 4_000L
        /** A network change comes as several callbacks within a moment: act once they've settled. */
        const val NET_SETTLE_MS = 800L
        private const val TAG = "TowerSession"
        /** Seconds between reconnects, as the contract asks: 1, 2, 5, 10, then every 10. */
        val BACKOFF = intArrayOf(1, 2, 5, 10)

        /** How long the tower may stay unreachable before the phone stops trying (a brief drop reconnects well before). */
        const val GIVE_UP_MS = 120_000L
        /** And at least this many tries (a phone asleep through the window gets its tries all the same). */
        const val GIVE_UP_TRIES = 4
        /** Background checks in a row that miss the Mac before it counts as offline (each 15 min apart). */
        const val MISSED_CHECKS = 2

        /**
         * Whether to stop trying: the tower has been unreachable since
         * [downSinceMs] for [giveUpMs] or more, over [attempts] tries, at least
         * [minTries] of them.
         */
        fun givesUp(downSinceMs: Long, attempts: Int, now: Long, giveUpMs: Long = GIVE_UP_MS, minTries: Int = GIVE_UP_TRIES): Boolean =
            attempts >= minTries && now - downSinceMs >= giveUpMs
        /** Missed clips younger than this are played on reconnect. */
        const val RECENT_MS = 60_000L
        /** How long the stream stays open after asking, with the app in the background. */
        const val LINGER_MS = 120_000L
        /** How long a `state` that disagrees with a mute just set is taken as stale. */
        private const val MUTE_HOLD_MS = 3_000L
        /** How often a list that was overtaken by a change is asked for again; with the queue changing all the time, the last one is taken. */
        private const val LIST_AGAIN = 3
        /** After a read of the queue fails: how long before each further try (the last, negative: give up until the next refresh). */
        private val RELOAD_WAITS_MS = longArrayOf(2_000, 5_000, -1)
        /** How long after those the queue is asked for again, while the tower is there and it wasn't read. */
        private const val REREAD_MS = 10_000L
        /** How long an answer sent from here shows as answered while the tower still says open. */
        private const val ANSWERED_HOLD_MS = 5_000L
        /** A notification's button has about ten seconds for all it does. */
        private const val NOTICE_MS = 9_000L
        /** So long after an answer went out its card can still be open with the tower typing it into the session: it waits a minute for a line somebody has begun there. */
        internal const val TYPING_MS = 90_000L
        /** How often the tower is asked what became of an answer whose reply was lost, and how much longer each time: half a minute in all, or until an open card says something. */
        private const val ASK_TIMES = 6
        private const val ASK_AGAIN_MS = 2_000L
        /** Longer than the tower ever reads typed words. */
        private const val READING_MS = 60_000L
        /** So long what this phone did to a card is what became of it: the same card can be asked again later. */
        private const val DID_MS = 60_000L
        /** How long an answer can be taken back before it is sent. */
        const val UNDO_MS = 4_000L
        /** How often an action is asked about while it runs, and for how long at most. */
        private const val ACTION_POLL_MS = 2_000L
        /** A Bonjour search: how long it listens, and how often at most. */
        private const val DISCOVERY_MS = 6_000L
        private const val DISCOVERY_EVERY_MS = 30_000L
        private const val ACTION_WATCH_MS = 15 * 60_000L

        /** How long the panel's feed stays open after the app leaves the screen (switching apps and back doesn't drop it). */
        const val BACKGROUND_KEEP_MS = 5 * 60_000L
        /** How long a quiet open may take before the app says it is connecting. */
        const val RESUME_GRACE_MS = 4_000L
        /** Back on screen: how long the kept stream gets to deliver what it buffered before it is judged. */
        const val RESUME_CHECK_MS = 1_500L
        /** A stream silent this long is dead: the tower pings every 10 s. */
        const val STALE_MS = 15_000L
        /** A note the tower's event already carries: the same words, sent within this of the phone's. */
        const val NOTE_SAME_MS = 60_000L
        /** A stream live at least this long that drops is opened again at once (a shorter one backs off: no tight loop). */
        const val MIN_LIVE_MS = 10_000L

        /**
         * After the stream dropped: [liveForMs] how long it had been live (null:
         * it never got through). The panel's feed off screen (not the voice,
         * no reply awaited, not held by the connection service: [lingering]
         * covers both) stops; a stream live for [MIN_LIVE_MS] or more
         * opens again at once; anything else backs off.
         */
        fun afterDrop(voice: Boolean, foreground: Boolean, lingering: Boolean, liveForMs: Long?, minLiveMs: Long = MIN_LIVE_MS): Drop = when {
            !voice && !foreground && !lingering -> Drop.StopInBackground
            liveForMs != null && liveForMs >= minLiveMs -> Drop.AtOnce
            else -> Drop.Backoff
        }

        /** The stream to keep open: the voice whenever this phone is it (on screen or not), else the feed while on screen or held ([lingering]: a reply awaited, or the app only just in the background). */
        fun streamMode(voice: Boolean, foreground: Boolean, lingering: Boolean): StreamMode = when {
            voice -> StreamMode.Voice
            foreground || lingering -> StreamMode.Panel
            else -> StreamMode.Idle
        }

        fun defaultDeviceName(): String = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android phone"

        /** Merges entries, oldest first, without duplicates (the stream and a reload can both bring one). */
        fun merge(a: List<HistoryEntry>, b: List<HistoryEntry>): List<HistoryEntry> =
            (a + b).distinctBy { listOf(it.at, it.kind, it.session, it.text) }.sortedBy { it.at }.takeLast(2000)

        /** Newest first, each once (the state's recent ones and a fetched page overlap). */
        fun mergeShots(a: List<Screenshot>, b: List<Screenshot>): List<Screenshot> =
            (b + a).distinctBy { it.id }.sortedByDescending { it.at }.take(300)

        /** The answer went out, and no reply came: it can be in. The whole sentence, where one says that it isn't. */
        const val UNSURE = "The connection broke, so it isn't known yet whether your answer went in."
        /** The same of words for a merge card's PRs: the card shows those that got there. */
        const val UNSURE_ASKED = "The connection broke, so it isn't known yet whether your words got there. The card shows them if they did."
        /** The same, and the tower says that the card still waits. */
        private const val BROKE = "the connection broke. Tap your answer again."
        /** [why], where there is no answer to tap. */
        internal fun toOpen(why: String): String = when (why) {
            BROKE -> "the connection broke. Open the app to answer."
            AWAY -> "the Mac was out of reach. Open the app to answer."
            else -> why
        }

        /** Whether an answer that failed with [e] is surely not in: the tower refused it, or it never got there. */
        fun neverWentIn(e: Throwable): Boolean = when (e) {
            is TowerApiException -> e.status < 500
            is UnreachableException -> e.neverSent
            // (A reply that can't be read is one.)
            is kotlinx.serialization.SerializationException -> false
            else -> e !is java.io.IOException || e is SSLMismatch
        }

        /** Why an answer didn't go in, on its card, or that nobody knows. */
        fun notIn(e: Throwable): String = if (neverWentIn(e)) notReached(e) else UNSURE

        /**
         * Why an answer couldn't go out, on its card. With no way to the Mac
         * that's all there is to say (the notice above says what to do); it
         * reads right once the Mac is back too, when it is still to be sent.
         */
        fun notReached(e: Throwable): String = if (e is java.io.IOException && e !is TowerApiException && e !is SSLMismatch) AWAY else describe(e)
        private const val AWAY = "the Mac was out of reach. Tap your answer again when it's back."

        /** Why an answer didn't go in, anywhere else. */
        fun why(e: Throwable): String = if (neverWentIn(e)) describe(e) else UNSURE

        fun describe(e: Throwable): String = when (e) {
            is TowerApiException -> when (e.code) {
                "wrong_code" -> "That isn't the code on the Mac." + (e.triesLeft?.let { " $it tries left." } ?: "")
                "pairing_closed" -> "No pairing code is open on the Mac. Run “tower phone pair” there."
                "too_many_failures" -> "Too many failed tries. Wait a minute."
                "too_many_images" -> "Six pictures at most in one message."
                "image_too_large" -> "A picture is too large (15 MB at most)."
                "not_an_image" -> "The tower takes PNG, JPEG, WebP or GIF pictures."
                else -> e.message
            }
            is SSLMismatch -> "The tower's certificate doesn't match. If the Mac's certificate was remade, pair again; otherwise something is in between."
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}

/** An answer came too late: the decision is over already (answered on another screen or in its session, dismissed, or its sessions gone). */
class DecisionOver(message: String) : Exception(message)

/** A close the tower held back: these sessions work, or wait for the user. Closing anyway cuts their work in progress off. */
class SpaceBusy(val sessions: List<BusySession>, message: String) : Exception(message)

/** An undo the tower held back: these sessions would lose work. Undoing anyway ends them all the same (a worktree with changes is still kept). */
class ActHeld(val sessions: List<HeldSession>, message: String) : Exception(message)

/**
 * The stream's timings off screen: how long the panel's feed stays open
 * after the app leaves the screen ([keepMs]), how long a stream must have
 * been live for a drop to reopen it at once ([minLiveMs]), and how long a
 * kept stream may stay silent before it counts as dead ([staleMs]).
 */
data class StreamTiming(
    val keepMs: Long = TowerSession.BACKGROUND_KEEP_MS,
    val minLiveMs: Long = TowerSession.MIN_LIVE_MS,
    val staleMs: Long = TowerSession.STALE_MS,
    /** How long an answer whose reply was lost can be on its way in while its card is open. */
    val typingMs: Long = TowerSession.TYPING_MS,
)
