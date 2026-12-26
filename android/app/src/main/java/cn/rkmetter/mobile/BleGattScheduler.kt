// Kotlin/JVM + Android, BleGattScheduler.kt: Handler-confined GATT operation policy.
package cn.rkmetter.mobile

import java.util.ArrayDeque

internal class BleGattScheduler(
    private val submit: (Operation) -> Acceptance,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val onFatal: (Operation, String) -> Unit,
    private val onAccepted: (Operation) -> Unit = {},
    private val onCompleted: (Operation) -> Unit = {},
    private val capacity: Int = 32,
    private val timeoutMs: Long = 4000L,
    private val retryDelayMs: Long = 60L,
    private val maxRejectedRetries: Int = 2
) {
    enum class Kind { DESCRIPTOR, WRITE_WITH_RESPONSE, WRITE_NO_RESPONSE }
    enum class Acceptance { ACCEPTED, REJECTED, UNCERTAIN }
    class Request(
        val target: Any,
        val kind: Kind,
        val value: ByteArray,
        val complete: () -> Unit = {}
    )
    class Operation internal constructor(val id: Long, val epoch: Long, val request: Request) {
        internal var accepted = false
        internal var rejectedRetries = 0
    }

    private val pending = ArrayDeque<Operation>()
    private var nextId = 0L
    private var epoch = 0L
    private var open = false
    private var pumping = false
    private var cancelTimer: (() -> Unit)? = null
    var inFlight: Operation? = null
        private set
    val size: Int get() = pending.size + if (inFlight != null) 1 else 0

    fun reset(newEpoch: Long) {
        clear()
        epoch = newEpoch
        open = true
    }

    fun clear() {
        open = false
        cancelTimer?.invoke()
        cancelTimer = null
        inFlight = null
        pending.clear()
    }

    /** Admit the complete command or none of its fragments; never evict older control data. */
    fun enqueueBatch(expectedEpoch: Long, requests: List<Request>): Boolean {
        if (!open || epoch != expectedEpoch || requests.isEmpty() || requests.size > capacity - size) return false
        requests.forEach {
            val immutable = Request(it.target, it.kind, it.value.copyOf(), it.complete)
            pending.addLast(Operation(++nextId, epoch, immutable))
        }
        pump()
        return open
    }

    private fun pump() {
        if (!open || pumping || inFlight != null) return
        val operation = pending.pollFirst() ?: return
        inFlight = operation
        attempt(operation)
    }

    private fun attempt(operation: Operation) {
        if (!isCurrent(operation)) return
        pumping = true
        val result = try { submit(operation) } catch (_: Throwable) { Acceptance.UNCERTAIN }
        pumping = false
        if (!isCurrent(operation)) return
        when (result) {
            Acceptance.ACCEPTED -> {
                operation.accepted = true
                onAccepted(operation)
                // Android reports local completion even for WRITE_TYPE_NO_RESPONSE. It is NOT
                // a peripheral ACK; missing callbacks must not release the next GATT operation.
                cancelTimer = schedule(timeoutMs) {
                    if (isCurrent(operation)) fail(operation, "completion timeout")
                }
            }
            Acceptance.REJECTED -> {
                // false/non-success means Android did not accept THIS fragment: retrying it
                // cannot duplicate a previously accepted command. Never replay earlier fragments.
                if (operation.rejectedRetries++ < maxRejectedRetries) {
                    cancelTimer = schedule(retryDelayMs) {
                        if (isCurrent(operation)) { cancelTimer = null; attempt(operation) }
                    }
                } else fail(operation, "synchronous rejection")
            }
            Acceptance.UNCERTAIN -> fail(operation, "submission exception; acceptance unknown")
        }
    }

    fun complete(expectedEpoch: Long, target: Any, descriptor: Boolean, success: Boolean): Boolean {
        val operation = inFlight ?: return false
        if (!isCurrent(operation) || expectedEpoch != operation.epoch || !operation.accepted ||
            operation.request.target !== target ||
            (operation.request.kind == Kind.DESCRIPTOR) != descriptor) return false
        cancelTimer?.invoke()
        cancelTimer = null
        if (!success) {
            fail(operation, "asynchronous completion failure")
        } else {
            inFlight = null
            onCompleted(operation)
            operation.request.complete()
            pump()
        }
        return true
    }

    private fun isCurrent(operation: Operation): Boolean =
        open && operation.epoch == epoch && inFlight === operation

    private fun fail(operation: Operation, reason: String) {
        // Android callbacks contain no operationId. Retire the connection rather than advancing
        // after an ambiguous failure/timeout: a late callback cannot acknowledge a later write.
        clear()
        onFatal(operation, reason)
    }
}

internal fun bleTransportPackets(payload: ByteArray, mtu: Int, ble: Boolean): List<ByteArray> {
    if (payload.isEmpty()) return emptyList()
    if (!ble) return listOf(payload.copyOf())
    val chunk = (mtu - 3).coerceAtLeast(20)
    return (payload.indices step chunk).map { offset ->
        payload.copyOfRange(offset, minOf(offset + chunk, payload.size))
    }
}
