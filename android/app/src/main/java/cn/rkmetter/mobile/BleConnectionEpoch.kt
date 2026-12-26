// Kotlin/JVM + Android, BleConnectionEpoch.kt: connection identity policy.
package cn.rkmetter.mobile

/** Mutations belong to the BLE Handler; readers may snapshot the generation. */
internal class BleConnectionEpoch<T : Any> {
    @Volatile var current: Long = 0L
        private set
    private var target: T? = null

    fun begin(): Long {
        target = null
        current += 1L
        return current
    }

    fun bind(epoch: Long, instance: T): Boolean {
        if (epoch != current || target != null) return false
        target = instance
        return true
    }

    fun matches(epoch: Long, instance: T): Boolean = epoch == current && target === instance

    fun invalidate() { begin() }
}
