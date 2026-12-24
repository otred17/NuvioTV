package com.nuvio.tv.core.plugin.cloudstream

/** Publish early links immediately, then bounded cumulative snapshots. */
internal fun shouldPublishCloudStreamPartial(count: Int): Boolean =
    count in 1..3 || (count > 3 && count % 8 == 0)

/** One cumulative snapshot for each active DEX request; no playback URL cache. */
internal class CloudStreamPartialReplay<T : Any> {
    private var latest: T? = null
    private val observers = linkedMapOf<Long, (T) -> Unit>()
    private var nextId = 0L

    @Synchronized
    fun publish(value: T) {
        latest = value
        // The callbacks are non-blocking channel offers. Snapshot the list to
        // permit a subscription to be removed without invalidating iteration.
        observers.values.toList().forEach { notify(it, value) }
    }

    @Synchronized
    fun subscribe(observer: (T) -> Unit): () -> Unit {
        val id = nextId++
        observers[id] = observer
        latest?.let { notify(observer, it) }
        return { synchronized(this) { observers.remove(id); Unit } }
    }

    private fun notify(observer: (T) -> Unit, value: T) {
        // A cancelled/closed UI collector must not interrupt another collector.
        try { observer(value) } catch (_: Exception) { }
    }
}

/** Choose a conservative DEX cap once per process; the global pool remains ten. */
internal fun cloudStreamParallelism(lowMemory: Boolean, totalRamMb: Long, memoryClassMb: Int, cores: Int): Int = when {
    lowMemory || totalRamMb <= 0 || memoryClassMb <= 0 || cores <= 2 -> 4
    totalRamMb < 1500 || memoryClassMb <= 128 -> 4
    totalRamMb < 2500 || memoryClassMb < 192 || cores < 4 -> 6
    totalRamMb < 3500 || memoryClassMb < 256 -> 8
    else -> 10
}
