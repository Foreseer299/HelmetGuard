package com.helmet.guard.core.ble

import java.util.UUID

internal enum class GattAction { READ, WRITE, SUBSCRIBE }

internal data class GattTarget(
    val action: GattAction,
    val characteristic: UUID,
    val instanceId: Int,
    val descriptor: UUID? = null
)

/** Serialized by HelmetBleClient's queue lock, including reset on disconnect. */
internal class GattProgress {
    private var expected: GattTarget? = null
    private var required = emptySet<UUID>()
    private val subscribed = mutableSetOf<UUID>()
    val busy get() = expected != null
    val count get() = subscribed.size
    val ready get() = required.isNotEmpty() && subscribed == required

    fun requireSubscriptions(characteristics: Set<UUID>) {
        required = characteristics.toSet()
        subscribed.clear()
    }

    fun begin(target: GattTarget) {
        check(!busy)
        expected = target
    }

    fun complete(target: GattTarget, success: Boolean): Boolean {
        if (target != expected) return false
        if (target.action == GattAction.SUBSCRIBE) {
            if (target.characteristic !in required || target.characteristic in subscribed) return false
            if (success) subscribed += target.characteristic
        }
        expected = null
        return true
    }

    fun reset() {
        expected = null
        requireSubscriptions(emptySet())
    }
}
