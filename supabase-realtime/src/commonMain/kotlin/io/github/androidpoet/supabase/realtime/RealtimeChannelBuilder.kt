package io.github.androidpoet.supabase.realtime
import io.github.androidpoet.supabase.core.result.SupabaseResult
import io.github.androidpoet.supabase.realtime.models.PostgresChangeEvent
import io.github.androidpoet.supabase.realtime.models.PresenceState
import kotlinx.serialization.json.JsonObject

/**
 * Configures one Realtime channel — its `postgres_changes`, `broadcast` and
 * `presence` callbacks plus channel options — before joining it.
 *
 * Obtained from [RealtimeClient.channel]; the `onXxx`/`configureXxx` methods
 * return `this` so they chain, and nothing is sent until [subscribe] (or
 * [subscribeWithResult]) joins the Phoenix channel. Callbacks registered here
 * fire for matching server events for the life of the subscription. Once
 * subscribed, work with the resulting [RealtimeSubscription].
 */
public class RealtimeChannelBuilder internal constructor(
    internal val channelName: String,
    internal val client: RealtimeClientImpl,
) {
    internal val postgresCallbacks: MutableList<PostgresCallbackConfig> = mutableListOf()
    internal val broadcastCallbacks: MutableMap<String, suspend (JsonObject) -> Unit> = mutableMapOf()
    internal var presenceCallback: (suspend (PresenceState) -> Unit)? = null
    internal var receiveOwnBroadcasts: Boolean = false
    internal var acknowledgeBroadcasts: Boolean = false
    internal var presenceKey: String = ""
    internal var privateChannel: Boolean = false
    internal var replaySinceMs: Long? = null
    internal var replayLimit: Int? = null
    internal var postgresWaitTimeoutMs: Long? = null

    /**
     * Subscribes to database `postgres_changes` and delivers each affected row as
     * a raw [JsonObject] to [callback] (the new row for INSERT/UPDATE, the old row
     * for DELETE).
     *
     * Pass [table] (and [schema], default `public`) to scope the subscription and
     * [event] to one change type. [filter] is a `column=op.value` string (several
     * comma-joined conditions are ANDed) — build it with [realtimeFilter] rather
     * than by hand. [select] limits each delivered row to those columns, which
     * keeps payloads small when a table has large `jsonb`/`bytea` columns; the
     * columns must be readable by the subscribing role. For typed rows use the
     * reified `onPostgresChange` extension; for the change type alongside the row,
     * use the `(PostgresChangeEvent, JsonObject)` overload.
     *
     * @param filter optional server-side filter; see [realtimeFilter].
     * @param select optional columns to receive instead of the full row.
     */
    public fun onPostgresChange(
        schema: String = "public",
        table: String? = null,
        filter: String? = null,
        event: PostgresChangeEvent = PostgresChangeEvent.ALL,
        select: List<String>? = null,
        callback: suspend (JsonObject) -> Unit,
    ): RealtimeChannelBuilder =
        apply {
            postgresCallbacks +=
                PostgresCallbackConfig.Simple(
                    schema = schema,
                    table = table,
                    filter = filter,
                    event = event,
                    select = select,
                    callback = callback,
                )
        }

    /**
     * Like the single-argument [onPostgresChange] but also passes the resolved
     * [PostgresChangeEvent] (INSERT/UPDATE/DELETE) to [callback], so one handler
     * can branch on the change type while still receiving the affected row.
     *
     * @param filter optional server-side filter; see [realtimeFilter].
     * @param select optional columns to receive instead of the full row.
     */
    public fun onPostgresChange(
        schema: String = "public",
        table: String? = null,
        filter: String? = null,
        event: PostgresChangeEvent = PostgresChangeEvent.ALL,
        select: List<String>? = null,
        callback: suspend (PostgresChangeEvent, JsonObject) -> Unit,
    ): RealtimeChannelBuilder =
        apply {
            postgresCallbacks +=
                PostgresCallbackConfig.Typed(
                    schema = schema,
                    table = table,
                    filter = filter,
                    event = event,
                    select = select,
                    callback = callback,
                )
        }

    // Pre-1.1.0 signatures, kept so code compiled against 1.0.x still links.
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun onPostgresChange(
        schema: String = "public",
        table: String? = null,
        filter: String? = null,
        event: PostgresChangeEvent = PostgresChangeEvent.ALL,
        callback: suspend (JsonObject) -> Unit,
    ): RealtimeChannelBuilder = onPostgresChange(schema, table, filter, event, null, callback)

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun onPostgresChange(
        schema: String = "public",
        table: String? = null,
        filter: String? = null,
        event: PostgresChangeEvent = PostgresChangeEvent.ALL,
        callback: suspend (PostgresChangeEvent, JsonObject) -> Unit,
    ): RealtimeChannelBuilder = onPostgresChange(schema, table, filter, event, null, callback)

    /**
     * Registers [callback] for `broadcast` messages whose `event` name equals
     * [event], delivering the message payload as a [JsonObject]. Send broadcasts
     * with [RealtimeSubscription.broadcast] or [RealtimeClient.broadcast].
     */
    public fun onBroadcast(
        event: String,
        callback: suspend (JsonObject) -> Unit,
    ): RealtimeChannelBuilder =
        apply {
            broadcastCallbacks[event] = callback
        }

    /**
     * Registers [callback] for `presence` sync, invoked with the full cumulative
     * [PresenceState] (every tracked member, keyed by presence key) on each
     * `presence_state`/`presence_diff`. Publish your own state with
     * [RealtimeSubscription.track].
     */
    public fun onPresence(
        callback: suspend (PresenceState) -> Unit,
    ): RealtimeChannelBuilder =
        apply {
            presenceCallback = callback
        }

    /**
     * Tunes broadcast behavior for this channel: [receiveOwnBroadcasts] echoes the
     * sender's own messages back to it (off by default), and
     * [acknowledgeBroadcasts] asks the server to ack each broadcast.
     */
    public fun configureBroadcast(
        receiveOwnBroadcasts: Boolean = false,
        acknowledgeBroadcasts: Boolean = false,
    ): RealtimeChannelBuilder =
        apply {
            this.receiveOwnBroadcasts = receiveOwnBroadcasts
            this.acknowledgeBroadcasts = acknowledgeBroadcasts
        }

    /**
     * Requests replay of recent broadcasts on join: messages from the last
     * [sinceMs] milliseconds, capped at [limit] if given. Lets a late joiner catch
     * up on missed broadcasts the server still retains.
     */
    public fun configureBroadcastReplay(
        sinceMs: Long,
        limit: Int? = null,
    ): RealtimeChannelBuilder =
        apply {
            replaySinceMs = sinceMs
            replayLimit = limit
        }

    /**
     * Makes the join wait until the server confirms every `postgres_changes`
     * binding is live, instead of reporting `SUBSCRIBED` as soon as the channel is
     * joined. Without it, a row changed in the moment between the join and the
     * replication slot catching up can be missed. The server gives up after
     * [timeoutMs] (default 15 s, its own default) and fails the join; the client's
     * join watchdog is extended by the same amount plus a 10 s grace.
     */
    public fun configurePostgresChanges(
        waitForSubscription: Boolean = true,
        timeoutMs: Long = DEFAULT_POSTGRES_WAIT_TIMEOUT_MS,
    ): RealtimeChannelBuilder =
        apply {
            require(timeoutMs > 0) { "timeoutMs must be positive" }
            postgresWaitTimeoutMs = if (waitForSubscription) timeoutMs else null
        }

    /**
     * Sets the presence [key] identifying this client among channel members
     * (defaults to a server-assigned key). Use a stable per-user key to dedupe a
     * user across reconnects or devices.
     */
    public fun configurePresence(
        key: String = "",
    ): RealtimeChannelBuilder =
        apply {
            presenceKey = key
        }

    /**
     * Marks the channel as private ([enabled], default `true`), so the server
     * applies Realtime authorization (RLS) using the client's session JWT. Required
     * for RLS-protected `postgres_changes` and private broadcast/presence channels.
     */
    public fun configurePrivate(
        enabled: Boolean = true,
    ): RealtimeChannelBuilder =
        apply {
            privateChannel = enabled
        }

    /**
     * Joins the Phoenix channel with the configured callbacks and returns its
     * [RealtimeSubscription], connecting the socket first if needed. Returns as
     * soon as the join is sent — the subscription may still be `SUBSCRIBING`;
     * use [subscribeWithResult] (or [RealtimeSubscription.status]) to await the
     * server's reply.
     */
    public suspend fun subscribe(): RealtimeSubscription =
        client.subscribe(this)

    /**
     * Like [subscribe], but suspends until the channel join resolves and reports
     * the outcome as a [SupabaseResult] instead of handing back a subscription
     * that may still be joining. Returns [SupabaseResult.Failure] if the join is
     * rejected by the server or times out (after `connectionTimeoutMs`), so a
     * failed subscription no longer has to be detected by polling
     * [RealtimeSubscription.status].
     */
    public suspend fun subscribeWithResult(): SupabaseResult<RealtimeSubscription> =
        client.subscribeWithResult(this)
}

internal sealed class PostgresCallbackConfig {
    abstract val schema: String
    abstract val table: String?
    abstract val filter: String?
    abstract val event: PostgresChangeEvent
    abstract val select: List<String>?

    data class Simple(
        override val schema: String,
        override val table: String?,
        override val filter: String?,
        override val event: PostgresChangeEvent,
        override val select: List<String>?,
        val callback: suspend (JsonObject) -> Unit,
    ) : PostgresCallbackConfig()

    data class Typed(
        override val schema: String,
        override val table: String?,
        override val filter: String?,
        override val event: PostgresChangeEvent,
        override val select: List<String>?,
        val callback: suspend (PostgresChangeEvent, JsonObject) -> Unit,
    ) : PostgresCallbackConfig()
}

/** The Realtime server's default for `postgres_changes_options.timeout`. */
internal const val DEFAULT_POSTGRES_WAIT_TIMEOUT_MS: Long = 15_000

/** Extra time the client allows past the server's wait timeout before failing the join. */
internal const val POSTGRES_WAIT_ERROR_GRACE_MS: Long = 10_000
