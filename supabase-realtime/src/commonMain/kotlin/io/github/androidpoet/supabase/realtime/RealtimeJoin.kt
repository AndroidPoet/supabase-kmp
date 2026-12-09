package io.github.androidpoet.supabase.realtime

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The `config` object of a channel's phx_join: broadcast/presence options, the
// postgres_changes bindings and, when requested, the wait-for-confirmation options.
internal fun ChannelSubscriptionImpl.joinConfig(): JsonObject {
    val waitTimeoutMs = effectiveWaitTimeoutMs()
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
                put("enabled", JsonPrimitive(presenceKey.isNotEmpty() || hasPresenceTracking))
                put("key", JsonPrimitive(presenceKey))
            },
        )
        if (postgresConfigs.isNotEmpty()) {
            put("postgres_changes", JsonArray(postgresConfigs))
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
internal fun ChannelSubscriptionImpl.joinTimeoutMs(connectionTimeoutMs: Long): Long =
    effectiveWaitTimeoutMs()?.let { maxOf(connectionTimeoutMs, it + POSTGRES_WAIT_ERROR_GRACE_MS) }
        ?: connectionTimeoutMs

// Waiting only means something when there are bindings to confirm.
private fun ChannelSubscriptionImpl.effectiveWaitTimeoutMs(): Long? =
    postgresWaitTimeoutMs?.takeIf { postgresCallbacks.isNotEmpty() }
