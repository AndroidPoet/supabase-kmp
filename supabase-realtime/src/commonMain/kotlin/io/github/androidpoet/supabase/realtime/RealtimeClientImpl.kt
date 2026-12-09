package io.github.androidpoet.supabase.realtime
import io.github.androidpoet.supabase.client.SupabaseClient
import io.github.androidpoet.supabase.core.result.SupabaseError
import io.github.androidpoet.supabase.core.result.SupabaseResult
import io.github.androidpoet.supabase.core.result.map
import io.github.androidpoet.supabase.core.result.onFailureSuspend
import io.github.androidpoet.supabase.core.result.onSuccessSuspend
import io.github.androidpoet.supabase.core.util.urlEncode
import io.github.androidpoet.supabase.realtime.models.PostgresChangeEvent
import io.github.androidpoet.supabase.realtime.models.PresenceState
import io.github.androidpoet.supabase.realtime.models.RealtimeChannel
import io.github.androidpoet.supabase.realtime.models.RealtimeMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

private const val MAX_OUTBOUND_BUFFER = 100

// Per-subscription inbound event buffer. Kept small (matching the previous
// extraBufferCapacity) and combined with DROP_OLDEST so publishing decoded
// events can never suspend the WebSocket read loop — see ChannelSubscriptionImpl.
private const val INBOUND_EVENT_BUFFER = 64

internal class RealtimeClientImpl(
    private val supabaseClient: SupabaseClient,
    private val config: RealtimeConfig = RealtimeConfig(),
    engineFactory: HttpClientEngineFactory<*> = platformEngine(),
) : RealtimeClient {
    private val json =
        Json {
            // Match the rest of the SDK: tolerate fields newer servers add, be lenient on
            // wire quirks, and never serialize explicit nulls into outbound Phoenix frames.
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
        }
    private val httpClient =
        HttpClient(engineFactory) {
            install(WebSockets)
        }

    @Volatile
    private var session: WebSocketSession? = null

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var heartbeatJob: Job? = null

    @Volatile
    private var reconnectJob: Job? = null

    // One long-lived scope for the reconnect timer, created once instead of per
    // attempt — a fresh SupervisorJob scope on every scheduleReconnect() was never
    // cancelled and leaked. Its only child is reconnectJob (cancelled on disconnect);
    // the scope itself is cancelled in close().
    private val reconnectScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Phoenix refs must be unique; nextRef() can run from concurrent suspend
    // calls, so use an atomic counter (kotlinx-atomicfu — the stdlib
    // kotlin.concurrent.atomics is only available from Kotlin 2.1.20).
    private val refCounter = atomic(0L)

    // Reset from connect()/disconnect() (caller coroutine) AND incremented in the reconnect loop,
    // so a plain @Volatile var would race on the ++ (a read-modify-write). Use an atomic counter,
    // like refCounter above.
    private val reconnectAttempt = atomic(0)

    @Volatile
    private var authTokenOverride: String? = null

    @Volatile
    private var intentionalDisconnect = false

    // Set when a heartbeat is sent, cleared when its reply arrives. If it is still
    // set at the next heartbeat tick, the server went silent: tear the socket down
    // so the normal reconnect path runs (otherwise the connection is a zombie).
    // The heartbeat tick (one coroutine) and the inbound reply handler (another)
    // race on this, so it is atomic: the tick takes the value with a single
    // getAndSet, which can't observe a half-applied reply and false-positive.
    private val pendingHeartbeatRef = atomic<String?>(null)

    // Outbound messages issued while the socket is down (e.g. a broadcast sent
    // mid-reconnect) would otherwise be silently dropped by `session?.send`.
    // Buffer non-heartbeat application messages and replay them once rejoined.
    private val outboundBuffer = mutableListOf<RealtimeMessage>()
    private val outboundBufferLock = Mutex()

    // Serializes connect() so concurrent callers can't each open a socket. The
    // reconnect loop calls establishConnection() directly (not connect()), so it
    // never contends on this; only the public connect() entry point takes it.
    private val connectMutex = Mutex()
    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()
    private val _debugState = MutableStateFlow(RealtimeDebugState())
    override val debugState: StateFlow<RealtimeDebugState> = _debugState.asStateFlow()
    private val _debugEvents = MutableSharedFlow<RealtimeDebugEvent>(extraBufferCapacity = 64)
    override val debugEvents: Flow<RealtimeDebugEvent> = _debugEvents
    override val isConnected: Boolean get() = _connectionState.value is ConnectionState.Connected
    override val isConnecting: Boolean get() = _connectionState.value is ConnectionState.Connecting
    override val isDisconnecting: Boolean get() = _connectionState.value is ConnectionState.Disconnecting

    // activeSubscriptions is read from non-suspend getters on arbitrary threads
    // and mutated from coroutines; guard every access with this lock. Callers must
    // snapshot under the lock and release it before invoking suspend functions.
    private val subscriptionsLock = SynchronizedObject()
    private val activeSubscriptions = mutableMapOf<String, ChannelSubscriptionImpl>()

    internal fun nextRef(): String = refCounter.incrementAndGet().toString()

    override fun channel(name: String): RealtimeChannelBuilder =
        RealtimeChannelBuilder(channelName = name, client = this)

    override fun getSubscription(name: String): RealtimeSubscription? =
        synchronized(subscriptionsLock) { activeSubscriptions["realtime:$name"] }

    override fun getSubscriptionByTopic(topic: String): RealtimeSubscription? =
        synchronized(subscriptionsLock) { activeSubscriptions[topic] }

    override fun getSubscriptions(): Set<RealtimeSubscription> =
        synchronized(subscriptionsLock) { activeSubscriptions.values.toSet() }

    override fun getActiveChannelNames(): Set<String> =
        synchronized(subscriptionsLock) { activeSubscriptions.values.mapTo(mutableSetOf()) { it.channelName } }

    override fun getActiveChannels(): Set<RealtimeChannel> =
        synchronized(subscriptionsLock) {
            activeSubscriptions.values.mapTo(mutableSetOf()) { RealtimeChannel(name = it.channelName, topic = it.topic) }
        }

    override suspend fun removeSubscription(subscription: RealtimeSubscription) {
        subscription.unsubscribe()
    }

    override suspend fun removeSubscriptions(subscriptions: List<RealtimeSubscription>) {
        subscriptions.forEach { subscription ->
            subscription.unsubscribe()
        }
    }

    override suspend fun removeSubscriptionByTopic(topic: String) {
        synchronized(subscriptionsLock) { activeSubscriptions[topic] }?.unsubscribe()
    }

    override suspend fun removeSubscriptionsByTopic(topics: List<String>) {
        topics.forEach { topic ->
            synchronized(subscriptionsLock) { activeSubscriptions[topic] }?.unsubscribe()
        }
    }

    override suspend fun removeSubscription(name: String) {
        val topic = "realtime:$name"
        synchronized(subscriptionsLock) { activeSubscriptions[topic] }?.unsubscribe()
    }

    override suspend fun removeAllSubscriptions() {
        synchronized(subscriptionsLock) { activeSubscriptions.values.toList() }
            .forEach { it.unsubscribe() }
    }

    override suspend fun setAuth(token: String?) {
        authTokenOverride = token
        val subscriptions = synchronized(subscriptionsLock) { activeSubscriptions.values.toList() }
        if (subscriptions.isEmpty()) return
        val accessToken = currentAccessToken()
        subscriptions.forEach { subscription ->
            sendMessage(
                RealtimeMessage(
                    topic = subscription.topic,
                    event = "access_token",
                    payload = buildJsonObject { put("access_token", JsonPrimitive(accessToken)) },
                    joinRef = subscription.joinRef,
                    ref = nextRef(),
                ),
            )
        }
    }

    override suspend fun sendHeartbeat() {
        sendHeartbeatMessage()
    }

    override suspend fun connect() {
        // Single-flight: two concurrent connect() calls both saw `session == null`
        // and each opened a socket, leaking one. Serialize through a mutex and
        // re-check inside the lock so the second caller no-ops on the first's
        // freshly-established session (or its in-progress Connecting state).
        connectMutex.withLock {
            if (session != null || _connectionState.value is ConnectionState.Connecting) return
            intentionalDisconnect = false
            _connectionState.value = ConnectionState.Connecting
            try {
                establishConnection()
                // A disconnect() that landed while we were mid-handshake set
                // intentionalDisconnect; honor it instead of publishing Connected over
                // a socket the caller already asked to tear down (it waits on
                // connectMutex to finish the teardown after we release).
                if (intentionalDisconnect) {
                    closeSocketAndScope()
                    return
                }
                reconnectAttempt.value = 0
                _connectionState.value = ConnectionState.Connected
            } catch (e: Throwable) {
                // A handshake timeout arrives as a TimeoutCancellationException (a
                // CancellationException), but it is a connection failure — route it
                // through the reconnect/Failed path. Only genuine structured
                // cancellation (not a timeout) is rethrown.
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                session = null
                if (config.autoReconnect && !intentionalDisconnect) {
                    scheduleReconnect()
                } else {
                    _connectionState.value =
                        ConnectionState.Failed(
                            reason = e.message ?: "Connection failed",
                            attempts = reconnectAttempt.value,
                        )
                }
            }
        }
    }

    override suspend fun broadcast(
        channelName: String,
        event: String,
        payload: JsonObject,
        private: Boolean,
    ): SupabaseResult<Unit> {
        val body =
            buildJsonObject {
                put(
                    "messages",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("topic", JsonPrimitive(channelName))
                                put("event", JsonPrimitive(event))
                                put("payload", payload)
                                put("private", JsonPrimitive(private))
                            },
                        ),
                    ),
                )
            }
        return supabaseClient
            .post(
                endpoint = "/realtime/v1/api/broadcast",
                body = json.encodeToString(body),
                headers = mapOf("Content-Type" to "application/json"),
            ).map { }
    }

    override suspend fun disconnect() {
        // Set the intent and stop any pending reconnect immediately (cheap, outside the
        // lock) so a backoff timer can't fire while we tear down.
        intentionalDisconnect = true
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt.value = 0
        // Serialize the teardown with connect()/attemptReconnect() through connectMutex:
        // otherwise a disconnect could interleave mid-handshake and either leave the
        // freshly-established socket/scope alive (a zombie connection) or race the
        // session/scope writes. Both connect paths re-check intentionalDisconnect after
        // their handshake, so once we hold the lock the connection is fully settled.
        connectMutex.withLock {
            _connectionState.value = ConnectionState.Disconnecting
            val toUnsubscribe =
                synchronized(subscriptionsLock) {
                    val snapshot = activeSubscriptions.values.toList()
                    activeSubscriptions.clear()
                    snapshot
                }
            toUnsubscribe.forEach { it.unsubscribe() }
            heartbeatJob?.cancel()
            heartbeatJob = null
            closeSocketAndScope()
            _connectionState.value = ConnectionState.Disconnected
        }
    }

    override suspend fun close() {
        disconnect()
        // The client is single-use after close(): tear down the reconnect scope and
        // release the Ktor engine (connection pool / background threads).
        reconnectScope.cancel()
        httpClient.close()
    }

    internal suspend fun subscribe(builder: RealtimeChannelBuilder): RealtimeSubscription {
        val topic = "realtime:${builder.channelName}"
        val subscription =
            ChannelSubscriptionImpl(
                channelName = builder.channelName,
                topic = topic,
                client = this,
                postgresCallbacks = builder.postgresCallbacks.toList(),
                broadcastCallbacks = builder.broadcastCallbacks.toMap(),
                presenceCallback = builder.presenceCallback,
                receiveOwnBroadcasts = builder.receiveOwnBroadcasts,
                acknowledgeBroadcasts = builder.acknowledgeBroadcasts,
                presenceKey = builder.presenceKey,
                privateChannel = builder.privateChannel,
                replaySinceMs = builder.replaySinceMs,
                replayLimit = builder.replayLimit,
                postgresWaitTimeoutMs = builder.postgresWaitTimeoutMs,
            )
        synchronized(subscriptionsLock) { activeSubscriptions[topic] = subscription }
        // Honor the documented lazy-connect ("the socket connects on the first
        // subscribe"): without a live socket the phx_join is a NON_BUFFERED_EVENTS
        // control frame and sendMessage drops it, leaving the channel stuck in
        // SUBSCRIBING until it times out to ERROR. connect() is single-flight and a
        // no-op once connected; on failure it schedules a reconnect whose
        // rejoinActiveChannels() replays this now-registered join.
        if (session == null && !intentionalDisconnect) connect()
        sendJoinMessage(subscription)
        return subscription
    }

    internal suspend fun subscribeWithResult(
        builder: RealtimeChannelBuilder,
    ): SupabaseResult<RealtimeSubscription> {
        val subscription = subscribe(builder)
        // Wait for the join to resolve instead of handing back a still-SUBSCRIBING
        // subscription. Bound it ourselves: if the socket is down the internal
        // join watchdog never launches, so the status would otherwise hang here.
        val terminal =
            withTimeoutOrNull(config.connectionTimeoutMs) {
                subscription.status.first { it != RealtimeSubscription.Status.SUBSCRIBING }
            }
        return if (terminal == RealtimeSubscription.Status.SUBSCRIBED) {
            SupabaseResult.Success(subscription)
        } else {
            // Timed out (null) or reached a non-subscribed terminal state (ERROR).
            // Ensure a timed-out join is marked failed for any status observers.
            (subscription as? ChannelSubscriptionImpl)?.markJoinTimedOut()
            SupabaseResult.Failure(
                SupabaseError(
                    message = "Channel '${builder.channelName}' failed to subscribe: ${terminal ?: "join timed out"}",
                ),
            )
        }
    }

    internal suspend fun leaveChannel(topic: String) {
        val subscription = synchronized(subscriptionsLock) { activeSubscriptions.remove(topic) }
        sendMessage(
            RealtimeMessage(
                topic = topic,
                event = "phx_leave",
                payload = buildJsonObject {},
                joinRef = subscription?.joinRef,
                ref = nextRef(),
            ),
        )
    }

    internal suspend fun sendMessage(message: RealtimeMessage) {
        recordOutboundMessage(message)
        val current = session
        if (current != null) {
            current.send(Frame.Text(json.encodeToString(message)))
            return
        }
        // Disconnected. Heartbeats and channel join/leave control frames are
        // regenerated on reconnect, so only buffer application messages.
        if (message.event in NON_BUFFERED_EVENTS) return
        outboundBufferLock.withLock {
            if (outboundBuffer.size >= MAX_OUTBOUND_BUFFER) {
                // The buffer is full: drop the oldest message to make room. Signal
                // the loss so fire-and-forget senders aren't silently truncated.
                val dropped = outboundBuffer.removeAt(0)
                _debugEvents.tryEmit(RealtimeDebugEvent.OutboundMessageDropped(dropped, MAX_OUTBOUND_BUFFER))
            }
            outboundBuffer.add(message)
        }
    }

    // Sends a pre-encoded binary frame (a kind-3 broadcast push). Unlike
    // [sendMessage], binary broadcasts are not buffered when disconnected: they are
    // transient (sensor frames, image tiles, ...) so a stale replay on reconnect is
    // worse than a drop. Fire-and-forget by design.
    internal suspend fun sendBinaryFrame(bytes: ByteArray) {
        val current = session ?: return
        current.send(Frame.Binary(true, bytes))
    }

    private suspend fun flushOutboundBuffer() {
        // Don't drain the buffer until we actually have a socket to send on —
        // clearing first and then bailing on a null session would silently lose
        // every buffered message.
        val current = session ?: return
        val pending =
            outboundBufferLock.withLock {
                val copy = outboundBuffer.toList()
                outboundBuffer.clear()
                copy
            }
        for ((index, message) in pending.withIndex()) {
            try {
                current.send(Frame.Text(json.encodeToString(restampJoinRef(message))))
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                // The socket died mid-flush. Re-buffer everything we haven't sent yet
                // (this message included) at the front so it replays in order on the
                // next reconnect instead of being dropped.
                outboundBufferLock.withLock {
                    outboundBuffer.addAll(0, pending.subList(index, pending.size))
                }
                return
            }
        }
    }

    // A buffered broadcast/presence push captured its channel's joinRef when it was
    // enqueued (while disconnected). The reconnect rejoins each channel with a FRESH
    // joinRef before this flush runs, so replaying the push with the stale joinRef
    // makes the server drop it as a stale-channel message. Re-stamp it with the
    // channel's current joinRef (looked up by topic). Messages for a channel that's
    // since been removed, or already carrying the current ref, pass through unchanged.
    private fun restampJoinRef(message: RealtimeMessage): RealtimeMessage {
        val current = synchronized(subscriptionsLock) { activeSubscriptions[message.topic]?.joinRef }
        return if (current != null && current != message.joinRef) message.copy(joinRef = current) else message
    }

    // Single teardown path for the live socket and its read-loop/heartbeat scope, so
    // every lifecycle branch (disconnect, mid-handshake bail, reconnect failure) tears
    // down identically. Null-safe and safe to call when already torn down.
    private suspend fun closeSocketAndScope() {
        session?.close()
        session = null
        scope?.cancel()
        scope = null
    }

    private suspend fun establishConnection() {
        val isHttps = supabaseClient.projectUrl.startsWith("https://")
        val host =
            supabaseClient.projectUrl
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('/')
        val wsScheme = if (isHttps) "wss" else "ws"
        // Append &log_level=<level> only when configured; null leaves the param off
        // so the server keeps its default verbosity.
        val logLevelParam = config.logLevel?.let { "&log_level=${urlEncode(it)}" } ?: ""
        // vsn=2.0.0 selects the server's V2 serializer: text frames as arrays
        // ([join_ref, ref, topic, event, payload], see RealtimeMessageSerializer) and the
        // binary frames that carry binary broadcast. vsn=1.0.0 routes to the stock V1 JSON
        // serializer, which has no binary-broadcast support.
        val url = "$wsScheme://$host/realtime/v1/websocket?apikey=${urlEncode(supabaseClient.apiKey)}&vsn=2.0.0$logLevelParam"
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // Bound the handshake so a stalled connect surfaces as a timeout (and
        // triggers reconnect/Failed) instead of hanging on the platform default.
        // The scope is left unassigned until the session is obtained: a handshake
        // timeout must cancel newScope here, otherwise it would be orphaned (the
        // TimeoutCancellationException propagates past connect()'s catch).
        val ws =
            try {
                withTimeout(config.connectionTimeoutMs) { httpClient.webSocketSession(url) }
            } catch (e: Throwable) {
                newScope.cancel()
                throw e
            }
        scope = newScope
        pendingHeartbeatRef.value = null
        session = ws
        newScope.launch {
            try {
                for (frame in ws.incoming) {
                    when (frame) {
                        is Frame.Text -> handleTextFrame(frame)
                        is Frame.Binary -> handleBinaryFrame(frame)
                        else -> {} // ping/pong/close are handled by the engine
                    }
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
            } finally {
                if (!intentionalDisconnect) {
                    session = null
                    handleUnexpectedDisconnect()
                }
            }
        }
        heartbeatJob =
            newScope.launch {
                while (isActive) {
                    delay(config.heartbeatIntervalMs)
                    if (pendingHeartbeatRef.getAndSet(null) != null) {
                        // Previous heartbeat was never acknowledged → server is gone.
                        // Closing the socket wakes the incoming loop, whose finally
                        // block runs the reconnect path. getAndSet clears and reads
                        // atomically, so a reply landing concurrently can't be missed.
                        session?.close()
                        break
                    }
                    sendHeartbeatMessage()
                }
            }
    }

    private suspend fun sendHeartbeatMessage() {
        val ref = nextRef()
        pendingHeartbeatRef.value = ref
        sendMessage(
            RealtimeMessage(
                topic = "phoenix",
                event = "heartbeat",
                payload = buildJsonObject {},
                ref = ref,
            ),
        )
    }

    private fun recordOutboundMessage(message: RealtimeMessage) {
        // Senders run from arbitrary coroutines, so read-modify-write the counter
        // atomically to avoid lost updates.
        _debugState.update {
            it.copy(
                outboundMessageCount = it.outboundMessageCount + 1,
                heartbeatSentCount = it.heartbeatSentCount + if (message.isHeartbeatRequest()) 1 else 0,
                lastOutboundRef = message.ref,
            )
        }
        _debugEvents.tryEmit(RealtimeDebugEvent.OutboundMessage(message))
        if (message.isHeartbeatRequest()) {
            _debugEvents.tryEmit(RealtimeDebugEvent.HeartbeatSent(message.ref ?: ""))
        }
    }

    private fun recordInboundMessage(message: RealtimeMessage) {
        _debugState.update {
            it.copy(
                inboundMessageCount = it.inboundMessageCount + 1,
                heartbeatReceivedCount = it.heartbeatReceivedCount + if (message.isHeartbeatReply()) 1 else 0,
                lastInboundRef = message.ref,
            )
        }
        _debugEvents.tryEmit(RealtimeDebugEvent.InboundMessage(message))
        if (message.isHeartbeatReply() && message.ref != null) {
            pendingHeartbeatRef.compareAndSet(message.ref, null)
            _debugEvents.tryEmit(RealtimeDebugEvent.HeartbeatReceived(message.ref))
        }
    }

    // Called by a subscription when an inbound event is dropped under backpressure
    // (its bounded DROP_OLDEST buffer was full). Surfaced on the same best-effort
    // debug channel as OutboundMessageDropped so observers can detect the loss;
    // tryEmit keeps this non-suspending so it can never re-introduce blocking on
    // the read loop.
    internal fun reportInboundEventDropped(topic: String, event: RealtimeEvent) {
        _debugEvents.tryEmit(RealtimeDebugEvent.InboundEventDropped(topic, event, INBOUND_EVENT_BUFFER))
    }

    private fun handleUnexpectedDisconnect() {
        if (!config.autoReconnect || intentionalDisconnect) return
        // The socket dropped: any acked broadcast still awaiting its phx_reply will
        // never be answered (a rejoin mints a fresh joinRef and the push is not
        // replayed), so fail those callers instead of letting them hang to timeout.
        // Run on the long-lived reconnectScope since the read-loop scope is being
        // cancelled right below.
        failAllPendingAcksOnReconnectScope("Connection lost before broadcast was acknowledged")
        heartbeatJob?.cancel()
        heartbeatJob = null
        scope?.cancel()
        scope = null
        scheduleReconnect()
    }

    // Fails the pending acked broadcasts of every active subscription off the
    // long-lived reconnectScope. Used from non-suspend teardown paths (the read-loop
    // finally) where the per-connection scope is being cancelled.
    private fun failAllPendingAcksOnReconnectScope(reason: String) {
        val subscriptions = synchronized(subscriptionsLock) { activeSubscriptions.values.toList() }
        if (subscriptions.isEmpty()) return
        reconnectScope.launch {
            subscriptions.forEach { it.failPendingAcks(reason) }
        }
    }

    private fun scheduleReconnect() {
        // A disconnect() may have raced in (e.g. via the attemptReconnect catch path,
        // which isn't otherwise guarded). Never resurrect the socket the user asked to
        // tear down.
        if (intentionalDisconnect) return
        // Cancel any in-flight reconnect so overlapping triggers (e.g. a connect
        // failure racing an unexpected disconnect) don't spawn parallel loops.
        reconnectJob?.cancel()
        reconnectJob = null
        val maxAttempts = config.maxReconnectAttempts
        if (maxAttempts > 0 && reconnectAttempt.value >= maxAttempts) {
            _connectionState.value =
                ConnectionState.Failed(
                    reason = "Maximum reconnect attempts ($maxAttempts) exhausted",
                    attempts = reconnectAttempt.value,
                )
            return
        }
        val delayMs = calculateBackoffDelay(reconnectAttempt.value)
        _connectionState.value =
            ConnectionState.Reconnecting(
                attempt = reconnectAttempt.value + 1,
                nextRetryMs = delayMs,
            )
        reconnectJob =
            reconnectScope.launch {
                delay(delayMs)
                // disconnect() during the backoff delay cancels this job, but if it
                // landed just after this job was scheduled, re-check before reconnecting.
                if (intentionalDisconnect) return@launch
                reconnectAttempt.incrementAndGet()
                attemptReconnect()
            }
    }

    // Rejoin a single channel that received a phx_error (server-side channel crash on
    // a live socket). Bounded by the same backoff/attempt cap as the socket reconnect.
    internal fun rejoinErroredChannel(subscription: ChannelSubscriptionImpl) {
        val currentScope = scope ?: return
        val attempt = subscription.nextRejoinAttempt()
        val maxAttempts = config.maxReconnectAttempts
        if (maxAttempts > 0 && attempt >= maxAttempts) return
        currentScope.launch {
            delay(calculateBackoffDelay(attempt))
            val stillActive =
                synchronized(subscriptionsLock) { activeSubscriptions[subscription.topic] === subscription }
            // Only rejoin if still wanted, still errored (a socket-level reconnect may
            // have already rejoined it), and the socket is up.
            if (stillActive && subscription.status.value == RealtimeSubscription.Status.ERROR && session != null) {
                subscription.prepareRejoin()
                sendJoinMessage(subscription)
            }
        }
    }

    private suspend fun attemptReconnect() {
        // Share connectMutex with connect()/disconnect() so a reconnect handshake and a
        // disconnect teardown can't interleave on session/scope. attemptReconnect only
        // ever runs on reconnectScope (never inside connect()'s lock), so there is no
        // reentrant acquisition.
        connectMutex.withLock {
            if (intentionalDisconnect) return
            _connectionState.value = ConnectionState.Connecting
            // suspendCatching rethrows CancellationException (so a teardown-driven
            // cancellation propagates) and routes any other failure to the reconnect
            // path — no hand-rolled `if (e is CancellationException) throw e`.
            SupabaseResult
                .suspendCatching { establishConnection() }
                .onSuccessSuspend {
                    if (intentionalDisconnect) {
                        // A disconnect landed mid-handshake; honor it, don't go Connected.
                        closeSocketAndScope()
                    } else {
                        reconnectAttempt.value = 0
                        _connectionState.value = ConnectionState.Connected
                        rejoinActiveChannels()
                        flushOutboundBuffer()
                    }
                }.onFailureSuspend {
                    closeSocketAndScope()
                    scheduleReconnect()
                }
        }
    }

    private suspend fun rejoinActiveChannels() {
        val subscriptions = synchronized(subscriptionsLock) { activeSubscriptions.values.toList() }
        for (subscription in subscriptions) {
            sendJoinMessage(subscription)
        }
    }

    private suspend fun sendJoinMessage(
        subscription: ChannelSubscriptionImpl,
    ) {
        val topic = subscription.topic
        val joinPayload =
            buildJsonObject {
                put("config", joinConfig(subscription))
                put("access_token", JsonPrimitive(currentAccessToken()))
            }
        val joinRef = nextRef()
        subscription.joinRef = joinRef
        sendMessage(
            RealtimeMessage(
                topic = topic,
                event = "phx_join",
                payload = joinPayload,
                joinRef = joinRef,
                ref = joinRef,
            ),
        )
        // phx_join is fire-and-forget; without a watchdog a missing phx_reply
        // leaves the subscription stuck in SUBSCRIBING forever. Fail it on timeout.
        val joinTimeoutMs = joinTimeoutMs(subscription)
        scope?.launch {
            val resolved =
                withTimeoutOrNull(joinTimeoutMs) {
                    subscription.status.first { it != RealtimeSubscription.Status.SUBSCRIBING }
                }
            if (resolved == null) subscription.markJoinTimedOut()
        }
    }

    // The `config` object of a channel's phx_join: broadcast/presence options, the
    // postgres_changes bindings and, when requested, the wait-for-confirmation options.
    internal fun joinConfig(subscription: ChannelSubscriptionImpl): JsonObject {
        val postgresCallbacks = subscription.postgresCallbacks
        val receiveOwnBroadcasts = subscription.receiveOwnBroadcasts
        val acknowledgeBroadcasts = subscription.acknowledgeBroadcasts
        val presenceKey = subscription.presenceKey
        val privateChannel = subscription.privateChannel
        val replaySinceMs = subscription.replaySinceMs
        val replayLimit = subscription.replayLimit
        // Waiting only means something when there are bindings to confirm.
        val waitTimeoutMs = subscription.postgresWaitTimeoutMs?.takeIf { postgresCallbacks.isNotEmpty() }
        val postgresConfigs =
            postgresCallbacks.map { config ->
                buildJsonObject {
                    put("event", config.event.toWireValue())
                    put("schema", config.schema)
                    config.table?.let { put("table", it) }
                    config.filter?.let { put("filter", it) }
                    config.select?.let { columns -> put("select", JsonArray(columns.map { JsonPrimitive(it) })) }
                }
            }
        return buildJsonObject {
            put(
                "broadcast",
                buildJsonObject {
                    put("self", JsonPrimitive(receiveOwnBroadcasts))
                    put("ack", JsonPrimitive(acknowledgeBroadcasts))
                    if (replaySinceMs != null) {
                        put(
                            "replay",
                            buildJsonObject {
                                put("since", JsonPrimitive(replaySinceMs))
                                replayLimit?.let { put("limit", JsonPrimitive(it)) }
                            },
                        )
                    }
                },
            )
            put(
                "presence",
                buildJsonObject {
                    put("enabled", JsonPrimitive(presenceKey.isNotEmpty() || subscription.hasPresenceTracking))
                    put("key", JsonPrimitive(presenceKey))
                },
            )
            if (postgresConfigs.isNotEmpty()) {
                put("postgres_changes", kotlinx.serialization.json.JsonArray(postgresConfigs))
            }
            waitTimeoutMs?.let { timeout ->
                put(
                    "postgres_changes_options",
                    buildJsonObject {
                        put("wait", JsonPrimitive(true))
                        put("timeout", JsonPrimitive(timeout))
                    },
                )
            }
            put("private", JsonPrimitive(privateChannel))
        }
    }

    // How long the join watchdog waits for the phx_reply. A waiting join is held by
    // the server for up to its wait timeout, so the watchdog must outlast that (plus
    // a grace) to see the server's own error instead of reporting a bare timeout.
    internal fun joinTimeoutMs(subscription: ChannelSubscriptionImpl): Long {
        val waitTimeoutMs = subscription.postgresWaitTimeoutMs?.takeIf { subscription.postgresCallbacks.isNotEmpty() }
        return waitTimeoutMs?.let { maxOf(config.connectionTimeoutMs, it + POSTGRES_WAIT_ERROR_GRACE_MS) }
            ?: config.connectionTimeoutMs
    }

    private fun calculateBackoffDelay(attempt: Int): Long {
        val delay =
            config.initialReconnectDelayMs *
                config.backoffMultiplier.pow(attempt.toDouble())
        val capped = min(delay.toLong(), config.maxReconnectDelayMs)
        if (!config.reconnectJitter) return capped
        // Equal jitter: keep half the delay deterministic (so we never stampede
        // immediately) and randomize the other half across [half, capped].
        val half = capped / 2
        return half + Random.nextLong(capped - half + 1)
    }

    // Decodes a JSON text frame into a RealtimeMessage and dispatches it; a frame
    // that fails to parse is skipped (a single bad frame must not kill the loop).
    private suspend fun handleTextFrame(frame: Frame.Text) {
        val message =
            try {
                json.decodeFromString<RealtimeMessage>(frame.readText())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return
            }
        recordInboundMessage(message)
        dispatchToSubscription(message)
    }

    // Decodes a binary frame as a kind-4 broadcast and routes it to its channel.
    // Non-broadcast or malformed binary frames decode to null and are ignored.
    private suspend fun handleBinaryFrame(frame: Frame.Binary) {
        val decoded =
            try {
                BinaryBroadcastCodec.decode(frame.readBytes())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return
            }
        if (decoded != null) dispatchBinaryToSubscription(decoded)
    }

    private suspend fun dispatchBinaryToSubscription(decoded: DecodedBinaryBroadcast) {
        val subscription = synchronized(subscriptionsLock) { activeSubscriptions[decoded.topic] } ?: return
        try {
            subscription.handleBinaryBroadcast(decoded.event, decoded.payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Isolate per-subscription failures from the shared read loop, as in
            // dispatchToSubscription.
        }
    }

    private suspend fun dispatchToSubscription(message: RealtimeMessage) {
        val subscription = synchronized(subscriptionsLock) { activeSubscriptions[message.topic] } ?: return
        try {
            subscription.handleMessage(message)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Isolate failures to prevent one subscription from killing the
            // entire WebSocket connection. The subscription is left in its
            // current state so it can be cleaned up by the caller.
        }
    }

    private fun currentAccessToken(): String =
        authTokenOverride ?: supabaseClient.accessTokenOrNull ?: supabaseClient.apiKey
}

internal class ChannelSubscriptionImpl(
    override val channelName: String,
    internal val topic: String,
    private val client: RealtimeClientImpl,
    internal val postgresCallbacks: List<PostgresCallbackConfig>,
    private val broadcastCallbacks: Map<String, suspend (JsonObject) -> Unit>,
    private val presenceCallback: (suspend (PresenceState) -> Unit)?,
    internal val receiveOwnBroadcasts: Boolean,
    internal val acknowledgeBroadcasts: Boolean,
    internal val presenceKey: String,
    internal val privateChannel: Boolean,
    internal val replaySinceMs: Long?,
    internal val replayLimit: Int?,
    internal val postgresWaitTimeoutMs: Long? = null,
) : RealtimeSubscription {
    // Inbound delivery is best-effort under backpressure. The WebSocket read loop
    // publishes decoded events here from a single coroutine; if it used a suspending
    // emit(), a stalled collector would suspend the read loop and wedge the whole
    // socket (heartbeats stop, every other subscription stalls). Instead we pair a
    // bounded buffer with DROP_OLDEST so tryEmit() always succeeds and never
    // suspends: a slow collector drops the oldest inbound events rather than
    // stalling the connection. Mirrors the outbound _debugEvents drop semantics.
    private val eventFlow =
        MutableSharedFlow<RealtimeEvent>(
            extraBufferCapacity = INBOUND_EVENT_BUFFER,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    private val _status = MutableStateFlow(RealtimeSubscription.Status.SUBSCRIBING)

    // Cumulative presence state, mutated only on the single inbound dispatch loop.
    // Phoenix presence keeps an ARRAY of metas per key (the same key can be tracked
    // from several connections), so a leave must drop only the metas that left and
    // remove the key only once no metas remain. We hold the full metas list as the
    // source of truth and derive the public single-meta snapshot from its first entry.
    private val presenceMetas = mutableMapOf<String, MutableList<JsonObject>>()

    // Immutable snapshot derived from [presenceMetas] (first meta per key, phx_ref
    // stripped), republished on every change so presenceState() can be read safely
    // from any thread.
    @Volatile
    private var presenceSnapshot: PresenceState = emptyMap()

    // Server-assigned postgres_changes ids -> the local callback config that
    // produced them. Populated from the join phx_reply (`response.postgres_changes`),
    // which echoes the bindings in the order we sent them. Used to route inbound
    // change events by their `ids` so two filters on the same table that differ
    // only by `filter` don't both fire. Mutated only on the single inbound loop.
    private val serverBindingsById = mutableMapOf<Long, PostgresCallbackConfig>()

    // Outstanding acked-broadcast pushes, keyed by the Phoenix message ref we minted
    // for each. broadcastWithAck() registers a deferred here, the inbound phx_reply
    // handler completes it, and a disconnect/close fails the survivors so callers
    // don't hang. Both sides (caller coroutine, single inbound loop, teardown) mutate
    // the map, so it is a compound operation guarded by a Mutex per the project's
    // concurrency rules (a bare @Volatile would not make put/remove atomic).
    private val pendingAcks = mutableMapOf<String, CompletableDeferred<SupabaseResult<Unit>>>()
    private val pendingAcksLock = Mutex()

    // The Phoenix join_ref for the current connection. Written on (re)join from the
    // caller/reconnect coroutine and read from the inbound read-loop (reply matching,
    // send/broadcast stamping, buffer re-stamping). A single-reference read/write, not
    // a compound op, so it needs visibility — not a lock — like the other cross-thread
    // single-value fields (@Volatile, per the project's concurrency rules).
    @Volatile
    internal var joinRef: String? = null
    internal val hasPresenceTracking: Boolean = presenceCallback != null
    override val status: StateFlow<RealtimeSubscription.Status> = _status.asStateFlow()

    // Estimated number of events sitting in eventFlow's extra buffer that the
    // collector has not yet consumed. Incremented on publish() (the single inbound
    // loop) and decremented by the onEach below as the collector drains them, so it
    // races across those two coroutines: use an atomic. Under DROP_OLDEST the buffer
    // silently evicts the oldest event when full, so tryEmit() never returns false
    // (see publish); this backlog estimate is how we still detect that an eviction
    // happened and surface it on the debug channel. It models a single collector
    // (the common one-flow-per-subscription case); with multiple collectors it is a
    // conservative upper bound, which is fine for a best-effort debug signal.
    private val inboundBacklog = atomic(0)

    // Decrement the backlog as the collector consumes each event. Exposed flow is
    // otherwise unchanged, so this stays an internal delivery-semantics detail and
    // the public Flow<RealtimeEvent> signature is preserved.
    override fun asFlow(): Flow<RealtimeEvent> =
        eventFlow.onEach {
            inboundBacklog.update { current -> if (current > 0) current - 1 else 0 }
        }

    // Non-suspending publish for the inbound read loop. With DROP_OLDEST, tryEmit()
    // always succeeds and never suspends, so a stalled collector can never block the
    // socket (heartbeats and sibling subscriptions keep flowing). The trade-off is
    // best-effort delivery: a slow collector drops the oldest buffered events. We
    // detect that eviction via the backlog estimate (the buffer was already full)
    // and report it on the debug channel, mirroring OutboundMessageDropped.
    private fun publish(event: RealtimeEvent) {
        // With no active collector the SharedFlow retains nothing (replay = 0): the
        // event is simply not delivered and never buffered, so there is no eviction
        // to report and we must not grow the backlog estimate (nothing would ever
        // drain it). Reset it to 0 so a collector that detaches and re-attaches
        // starts clean.
        if (eventFlow.subscriptionCount.value == 0) {
            inboundBacklog.value = 0
            eventFlow.tryEmit(event)
            return
        }
        val backlog = inboundBacklog.incrementAndGet()
        eventFlow.tryEmit(event)
        if (backlog > INBOUND_EVENT_BUFFER) {
            // The extra buffer was already full, so DROP_OLDEST evicted an event.
            // Account for the evicted slot and surface the loss.
            inboundBacklog.update { current -> if (current > 0) current - 1 else 0 }
            client.reportInboundEventDropped(topic, event)
        }
    }

    override fun presenceState(): PresenceState = presenceSnapshot

    // Per-channel rejoin backoff counter for phx_error recovery. Reset whenever the
    // channel successfully (re)subscribes, so a later error starts fresh.
    private val rejoinAttempts = atomic(0)

    internal fun nextRejoinAttempt(): Int = rejoinAttempts.getAndIncrement()

    private fun resetRejoinAttempts() {
        rejoinAttempts.value = 0
    }

    // Reset status to SUBSCRIBING ahead of a rejoin so the join watchdog and the
    // join phx_reply handling behave as on a first subscribe.
    internal fun prepareRejoin() {
        _status.value = RealtimeSubscription.Status.SUBSCRIBING
    }

    internal fun markJoinTimedOut() {
        // CAS, not check-then-set: the join phx_reply handler may flip SUBSCRIBING
        // -> SUBSCRIBED concurrently, and a plain read-then-write here could clobber
        // that success with ERROR, reporting a working subscription as failed.
        _status.update { if (it == RealtimeSubscription.Status.SUBSCRIBING) RealtimeSubscription.Status.ERROR else it }
    }

    override suspend fun unsubscribe() {
        _status.value = RealtimeSubscription.Status.UNSUBSCRIBING
        failPendingAcks("Channel '$channelName' left before broadcast was acknowledged")
        client.leaveChannel(topic)
        _status.value = RealtimeSubscription.Status.UNSUBSCRIBED
    }

    override suspend fun send(type: RealtimeSubscription.SendType, event: String, payload: JsonObject?) {
        send(type, event, payload, ref = client.nextRef())
    }

    // Internal overload that sends a push carrying an explicit [ref] instead of
    // minting a fresh one. Used by broadcastWithAck so it can register a pending-ack
    // deferred under the same ref it puts on the wire and correlate the reply. The
    // public send()/broadcast() path is unchanged (fire-and-forget with a fresh ref).
    private suspend fun send(type: RealtimeSubscription.SendType, event: String, payload: JsonObject?, ref: String) {
        client.sendMessage(
            RealtimeMessage(
                topic = topic,
                event = type.wireValue,
                payload =
                    buildJsonObject {
                        put("type", type.wireValue)
                        put("event", event)
                        if (payload != null) {
                            put("payload", payload)
                        }
                    },
                joinRef = joinRef,
                ref = ref,
            ),
        )
    }

    override suspend fun broadcast(event: String, payload: JsonObject) {
        send(RealtimeSubscription.SendType.BROADCAST, event, payload)
    }

    override suspend fun broadcastPersisted(
        event: String,
        payload: JsonObject,
        ttlSeconds: Long?,
    ): SupabaseResult<Unit> {
        require(ttlSeconds == null || ttlSeconds > 0) { "ttlSeconds must be positive" }
        val refusal =
            when {
                !privateChannel -> "Realtime only stores broadcasts on private channels; call configurePrivate()"
                _status.value != RealtimeSubscription.Status.SUBSCRIBED ->
                    "Channel '$channelName' is not subscribed; cannot store a broadcast"
                else -> null
            }
        if (refusal != null) return SupabaseResult.Failure(SupabaseError(message = refusal))
        val persist: JsonElement =
            if (ttlSeconds == null) JsonPrimitive(true) else buildJsonObject { put("ttl", JsonPrimitive(ttlSeconds)) }
        client.sendBinaryFrame(
            BinaryBroadcastCodec.encodePush(
                joinRef = joinRef,
                ref = client.nextRef(),
                topic = topic,
                event = event,
                payload = payload.toString().encodeToByteArray(),
                metadata = buildJsonObject { put("persist", persist) }.toString(),
                jsonPayload = true,
            ),
        )
        return SupabaseResult.Success(Unit)
    }

    override suspend fun broadcastBinary(event: String, payload: ByteArray) {
        client.sendBinaryFrame(
            BinaryBroadcastCodec.encodePush(
                joinRef = joinRef,
                ref = client.nextRef(),
                topic = topic,
                event = event,
                payload = payload,
            ),
        )
    }

    override suspend fun broadcastWithAck(
        event: String,
        payload: JsonObject,
        timeoutMillis: Long,
    ): SupabaseResult<Unit> {
        if (_status.value != RealtimeSubscription.Status.SUBSCRIBED) {
            return SupabaseResult.Failure(
                SupabaseError(message = "Channel '$channelName' is not subscribed; cannot await broadcast ack"),
            )
        }
        val ref = client.nextRef()
        val deferred = CompletableDeferred<SupabaseResult<Unit>>()
        pendingAcksLock.withLock { pendingAcks[ref] = deferred }
        return try {
            send(RealtimeSubscription.SendType.BROADCAST, event, payload, ref = ref)
            // Await the server's phx_reply (resolved by completePendingAck) or a
            // teardown-driven failure. withTimeoutOrNull only cancels the await, not
            // the caller, so genuine caller cancellation still propagates as usual.
            withTimeoutOrNull(timeoutMillis) { deferred.await() }
                ?: SupabaseResult.Failure(
                    SupabaseError(message = "Broadcast not acknowledged within ${timeoutMillis}ms"),
                )
        } finally {
            pendingAcksLock.withLock { pendingAcks.remove(ref) }
        }
    }

    // Completes the pending-ack deferred (if any) registered under [ref] when the
    // matching phx_reply arrives, mapping the server status to a SupabaseResult.
    // Called from the single inbound dispatch loop. A no-op if [ref] is not ours
    // (e.g. a join/leave/presence reply).
    private suspend fun completePendingAck(ref: String, status: String, response: JsonElement?) {
        val deferred = pendingAcksLock.withLock { pendingAcks[ref] } ?: return
        val result =
            if (status == "ok") {
                SupabaseResult.Success(Unit)
            } else {
                SupabaseResult.Failure(
                    SupabaseError(message = "Broadcast rejected by server: ${response?.toString() ?: status}"),
                )
            }
        deferred.complete(result)
    }

    // Fails every still-outstanding acked broadcast with [reason] so callers blocked
    // in broadcastWithAck unblock instead of hanging past a disconnect/close/leave.
    // Completing (not cancelling) makes broadcastWithAck return Failure without
    // touching the caller's own coroutine cancellation. Each caller still removes its
    // own ref in its finally block.
    internal suspend fun failPendingAcks(reason: String) {
        val outstanding = pendingAcksLock.withLock { pendingAcks.values.toList() }
        if (outstanding.isEmpty()) return
        val failure = SupabaseResult.Failure(SupabaseError(message = reason))
        outstanding.forEach { it.complete(failure) }
    }

    override suspend fun track(state: JsonObject) {
        send(RealtimeSubscription.SendType.PRESENCE, "track", state)
    }

    override suspend fun untrack() {
        send(RealtimeSubscription.SendType.PRESENCE, "untrack")
    }

    internal suspend fun handleMessage(message: RealtimeMessage) {
        when (message.event) {
            "postgres_changes" -> handlePostgresChange(message.payload)
            "broadcast" -> handleBroadcast(message.payload)
            "presence_diff" -> handlePresenceDiff(message.payload)
            "presence_state" -> handlePresenceState(message.payload)
            "phx_reply" -> handleSystemReply(message.payload, message.ref)
            "phx_error" -> {
                _status.value = RealtimeSubscription.Status.ERROR
                failPendingAcks("Channel '$channelName' errored before broadcast was acknowledged")
                val event =
                    RealtimeEvent.SystemEvent(
                        status = "error",
                        message = message.payload.toString(),
                    )
                publish(event)
                // A phx_error is a channel-level crash on a still-live socket: the
                // socket reconnect won't fire, so rejoin just this channel or it stays
                // dead. Bounded backoff lives on the client.
                client.rejoinErroredChannel(this)
            }
            "phx_close" -> handleChannelClose(message.payload)
            "system" -> handleSystemEvent(message.payload)
            else -> { }
        }
    }

    // A channel-level `phx_close`: the server closed this channel (e.g. after a
    // leave or a server-side teardown). Move to UNSUBSCRIBED and surface it; this
    // is the channel closing, not the socket, so the socket teardown/reconnect
    // path is left untouched.
    private suspend fun handleChannelClose(payload: JsonObject) {
        _status.value = RealtimeSubscription.Status.UNSUBSCRIBED
        failPendingAcks("Channel '$channelName' closed before broadcast was acknowledged")
        publish(
            RealtimeEvent.SystemEvent(
                status = "closed",
                message = payload.toString(),
            ),
        )
    }

    // A channel-level `system` message. Phoenix uses these for extension status
    // (e.g. postgres bindings) but also to report channel errors such as an
    // expired token. Treat an "error" status or an error-flavored message as a
    // failure (status -> ERROR); otherwise surface it informationally without
    // disturbing the subscription status.
    private suspend fun handleSystemEvent(payload: JsonObject) {
        val status = payload["status"]?.jsonPrimitive?.content
        val systemMessage = payload["message"]?.jsonPrimitive?.content
        val isError = status == "error" || systemMessage?.contains("Token has expired") == true
        if (isError) {
            _status.value = RealtimeSubscription.Status.ERROR
            failPendingAcks("Channel '$channelName' errored before broadcast was acknowledged")
        }
        publish(
            RealtimeEvent.SystemEvent(
                status = if (isError) "error" else (status ?: "system"),
                message = systemMessage ?: payload.toString(),
            ),
        )
    }

    private suspend fun handlePostgresChange(payload: JsonObject) {
        val data = payload["data"]?.jsonObject ?: return
        val type = data["type"]?.jsonPrimitive?.content ?: return
        val record = data["record"]?.jsonObject
        val oldRecord = data["old_record"]?.jsonObject
        val commitTimestamp = data["commit_timestamp"]?.jsonPrimitive?.content
        val schema = data["schema"]?.jsonPrimitive?.content
        val table = data["table"]?.jsonPrimitive?.content
        val event = buildPostgresEvent(type, record, oldRecord, commitTimestamp, schema, table) ?: return
        publish(event)
        val callbackPayload = record ?: oldRecord ?: return
        for (config in resolvePostgresConfigs(payload, type)) {
            dispatchPostgresChange(config, type, callbackPayload)
        }
    }

    private fun buildPostgresEvent(
        type: String,
        record: JsonObject?,
        oldRecord: JsonObject?,
        commitTimestamp: String?,
        schema: String?,
        table: String?,
    ): RealtimeEvent? =
        when (type) {
            "INSERT" ->
                record?.let {
                    RealtimeEvent.PostgresInsert(
                        record = it,
                        oldRecord = oldRecord,
                        commitTimestamp = commitTimestamp,
                        schema = schema,
                        table = table,
                    )
                }
            "UPDATE" ->
                record?.let {
                    RealtimeEvent.PostgresUpdate(
                        record = it,
                        oldRecord = oldRecord,
                        commitTimestamp = commitTimestamp,
                        schema = schema,
                        table = table,
                    )
                }
            "DELETE" ->
                oldRecord?.let {
                    RealtimeEvent.PostgresDelete(
                        oldRecord = it,
                        commitTimestamp = commitTimestamp,
                        schema = schema,
                        table = table,
                    )
                }
            else -> null
        }

    // Prefer routing by the server-assigned binding ids carried on the event: this correctly
    // distinguishes two subscriptions on the same table that differ only by `filter`. Fall back to
    // event-type matching when the server omits `ids` or we never captured bindings (older servers).
    private fun resolvePostgresConfigs(payload: JsonObject, type: String): List<PostgresCallbackConfig> {
        val ids = payload["ids"] as? JsonArray
        return if (ids != null && serverBindingsById.isNotEmpty()) {
            ids.mapNotNull {
                it.jsonPrimitive.content
                    .toLongOrNull()
                    ?.let(serverBindingsById::get)
            }
        } else {
            postgresCallbacks.filter { it.event == PostgresChangeEvent.ALL || it.event.toWireValue() == type }
        }
    }

    private suspend fun dispatchPostgresChange(config: PostgresCallbackConfig, type: String, callbackPayload: JsonObject) {
        when (config) {
            is PostgresCallbackConfig.Simple -> config.callback(callbackPayload)
            is PostgresCallbackConfig.Typed -> {
                val changeEvent =
                    try {
                        PostgresChangeEvent.valueOf(type)
                    } catch (_: IllegalArgumentException) {
                        PostgresChangeEvent.ALL
                    }
                config.callback(changeEvent, callbackPayload)
            }
        }
    }

    private suspend fun handleBroadcast(payload: JsonObject) {
        val eventName = payload["event"]?.jsonPrimitive?.content ?: return
        val broadcastPayload = payload["payload"]?.jsonObject ?: buildJsonObject {}
        // Replayed broadcasts (delivered to a late joiner that requested replay)
        // carry a `meta.replayed` flag; live messages omit it, so default to false.
        val replayed =
            payload["meta"]
                ?.jsonObject
                ?.get("replayed")
                ?.jsonPrimitive
                ?.content
                ?.toBoolean() ?: false
        val event = RealtimeEvent.Broadcast(event = eventName, payload = broadcastPayload, replayed = replayed)
        publish(event)
        broadcastCallbacks[eventName]?.invoke(broadcastPayload)
    }

    // Surfaces a decoded binary broadcast as a RealtimeEvent. Metadata is skipped on
    // the wire (the reference clients send none), so replayed defaults to false.
    internal fun handleBinaryBroadcast(event: String, payload: ByteArray) {
        publish(RealtimeEvent.BinaryBroadcast(event = event, payload = payload))
    }

    private suspend fun handlePresenceDiff(payload: JsonObject) {
        val joins = payload["joins"]?.jsonObject
        val leaves = payload["leaves"]?.jsonObject
        joins?.forEach { (key, value) ->
            // Append the joining metas; the same key may already hold metas from
            // another connection, so we must not overwrite them.
            val joining = metasOf(value.jsonObject)
            presenceMetas.getOrPut(key) { mutableListOf() }.addAll(joining)
            publish(RealtimeEvent.PresenceJoin(key = key, newPresence = firstMeta(joining)))
        }
        leaves?.forEach { (key, value) ->
            // Remove only the metas that actually left (matched by phx_ref) and drop
            // the key only once no metas remain — a member tracked from several
            // connections stays present until its last connection leaves.
            val leaving = metasOf(value.jsonObject)
            val leavingRefs = leaving.mapNotNull(::phxRef).toSet()
            val remaining = presenceMetas[key]?.apply { removeAll { phxRef(it) in leavingRefs } }
            if (remaining == null || remaining.isEmpty()) presenceMetas.remove(key)
            publish(RealtimeEvent.PresenceLeave(key = key, leftPresence = firstMeta(leaving)))
        }
        publishPresenceState()
    }

    private suspend fun handlePresenceState(payload: JsonObject) {
        presenceMetas.clear()
        payload.forEach { (key, value) -> presenceMetas[key] = metasOf(value.jsonObject).toMutableList() }
        val state = publishPresenceState()
        publish(RealtimeEvent.PresenceSync(state = state))
    }

    // Rebuilds the public single-meta snapshot from [presenceMetas] (first meta per
    // key, phx_ref stripped), stores it, and hands the callback the full cumulative
    // state — not just the members in this diff — so callers always see who is present.
    private suspend fun publishPresenceState(): PresenceState {
        val state: PresenceState =
            presenceMetas
                .mapNotNull { (key, metas) -> metas.firstOrNull()?.let { key to stripPhxRef(it) } }
                .toMap()
        presenceSnapshot = state
        presenceCallback?.invoke(state)
        return state
    }

    private suspend fun handleSystemReply(payload: JsonObject, ref: String?) {
        val status = payload["status"]?.jsonPrimitive?.content ?: "ok"
        val response = payload["response"]
        // Only the reply to our own phx_join (ref == joinRef) drives subscription
        // status and binding capture. A later `ok` reply to phx_leave (which uses a
        // different ref) must not resurrect a channel we've already left, and a stray
        // ack for a broadcast/presence push must not flip status either.
        if (ref != null && ref == joinRef) {
            _status.value =
                if (status == "ok") {
                    RealtimeSubscription.Status.SUBSCRIBED
                } else {
                    RealtimeSubscription.Status.ERROR
                }
            if (status == "ok") {
                // Fresh (re)subscribe succeeded: clear the phx_error rejoin backoff so a
                // later error retries from the start of the schedule.
                resetRejoinAttempts()
                if (response is JsonObject) {
                    captureServerBindings(response)
                }
            }
        } else if (ref != null) {
            // Not the join reply: it may be the ack for a broadcastWithAck push we
            // sent under this ref. Complete that pending deferred (success on "ok",
            // failure otherwise). A no-op if the ref isn't a tracked broadcast ack,
            // so this never disturbs the joinRef/leave/presence reply handling above.
            completePendingAck(ref, status, response)
        }
        val event =
            RealtimeEvent.SystemEvent(
                status = status,
                message = response?.toString(),
            )
        publish(event)
    }

    // The join reply echoes `postgres_changes: [{id, event, schema, table, filter}]`
    // in the same order we registered them, so we pair each server id with the local
    // callback at the same index. But we verify the echoed attributes match that
    // callback's config before trusting the pairing: a reordered, normalised, or
    // rejected binding would otherwise silently route changes to the wrong callback
    // (mirrors realtime-js's subscribe() 'ok' attribute check). Rebuilt on every
    // (re)join.
    private fun captureServerBindings(response: JsonObject) {
        val bindings = (response["postgres_changes"] as? JsonArray) ?: return
        serverBindingsById.clear()
        bindings.forEachIndexed { index, element ->
            val echoed = element as? JsonObject ?: return@forEachIndexed
            val id = echoed["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@forEachIndexed
            val config = postgresCallbacks.getOrNull(index) ?: return@forEachIndexed
            if (serverBindingMatches(echoed, config)) serverBindingsById[id] = config
        }
    }

    // Whether a server-echoed postgres binding matches the local config at its index,
    // comparing all four attributes (event as its wire value, schema, table, filter)
    // exactly as realtime-js does. Absent and JSON-null fields both read as null, so
    // an omitted table/filter matches a null config field.
    private fun serverBindingMatches(echoed: JsonObject, config: PostgresCallbackConfig): Boolean {
        fun attr(key: String): String? = echoed[key]?.jsonPrimitive?.contentOrNull
        return attr("event") == config.event.toWireValue() &&
            attr("schema") == config.schema &&
            attr("table") == config.table &&
            attr("filter") == config.filter
    }
}

internal fun PostgresChangeEvent.toWireValue(): String =
    when (this) {
        PostgresChangeEvent.INSERT -> "INSERT"
        PostgresChangeEvent.UPDATE -> "UPDATE"
        PostgresChangeEvent.DELETE -> "DELETE"
        PostgresChangeEvent.ALL -> "*"
    }

// The realtime wire wraps each presence entry as `{"metas":[{phx_ref, ...state}]}`.
// A single key can carry several metas (the same key tracked from multiple
// connections), so we keep the whole list. Returns a single-element list of the
// object itself if there is no `metas` array (e.g. an already-flattened payload),
// so this is safe to apply unconditionally.
private fun metasOf(entry: JsonObject): List<JsonObject> =
    (entry["metas"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: listOf(entry)

// The server-internal presence ref used to correlate joins and leaves for a key.
private fun phxRef(meta: JsonObject): String? = meta["phx_ref"]?.jsonPrimitive?.contentOrNull

// Drops the server-internal `phx_ref` so callers see only the user state.
private fun stripPhxRef(meta: JsonObject): JsonObject =
    buildJsonObject { meta.forEach { (k, v) -> if (k != "phx_ref") put(k, v) } }

// The representative (first) meta of a join/leave set, phx_ref stripped, for events.
private fun firstMeta(metas: List<JsonObject>): JsonObject =
    metas.firstOrNull()?.let(::stripPhxRef) ?: buildJsonObject {}

// Control frames that are regenerated on reconnect and must not be replayed
// from the outbound buffer (they would carry stale refs / duplicate joins).
private val NON_BUFFERED_EVENTS = setOf("heartbeat", "phx_join", "phx_leave")

private fun RealtimeMessage.isHeartbeatRequest(): Boolean =
    topic == "phoenix" && event == "heartbeat"

private fun RealtimeMessage.isHeartbeatReply(): Boolean =
    topic == "phoenix" && event == "phx_reply"
