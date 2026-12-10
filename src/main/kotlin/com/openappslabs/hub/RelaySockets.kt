/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Hub
 */

package com.openappslabs.hub

import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap

/**
 * Devices that asked to be woken instead of polled.
 *
 * Every device may keep one open WebSocket for its relay inbox. The queue in
 * the database stays the source of truth: a frame is inserted first and only
 * then offered here, so a socket that dies costs a reconnect, never a command.
 * When the socket is gone the device falls back to the normal pull.
 *
 * The entry is a channel, not the socket itself, so delivery from an HTTP
 * request never has to suspend on a slow client.
 */
class RelaySockets {

    private val live = ConcurrentHashMap<String, Channel<String>>()

    /** Account-scoped key: two people may name a device the same way. */
    fun key(userId: Long, deviceId: String): String = "$userId/$deviceId"

    /**
     * Takes over the slot for [key]. A second connection replaces the first —
     * two readers on the same inbox would split the frames between them — and
     * the old handler sees its channel closed and exits.
     */
    fun register(key: String, channel: Channel<String>) {
        live.put(key, channel)?.close()
    }

    /** Only removes the slot when it is still this connection's. */
    fun unregister(key: String, channel: Channel<String>) {
        live.remove(key, channel)
    }

    fun isLive(key: String): Boolean = live.containsKey(key)

    /**
     * Offers one serialized batch. A full channel means the device stopped
     * reading: the slot is dropped so the client reconnects and drains the
     * backlog from the queue instead of silently missing frames.
     */
    fun deliver(key: String, json: String): Boolean {
        val channel = live[key] ?: return false
        if (channel.trySend(json).isSuccess) return true
        live.remove(key, channel)
        channel.close()
        return false
    }
}
