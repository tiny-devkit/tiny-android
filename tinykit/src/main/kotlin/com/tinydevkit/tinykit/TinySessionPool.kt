package com.tinydevkit.tinykit

/**
 * 3-session LRU pool for keeping recently visited mini-program runtimes alive
 * while returning to the host Launcher (mirrors iOS Launcher session pool).
 */
class TinySessionPool<T>(
    val maxCapacity: Int = 3,
    private val onEvict: (T) -> Unit,
) {
    private val entries = LinkedHashMap<String, T>(maxCapacity, 0.75f, true)

    val size: Int get() = entries.size
    val liveIds: List<String> get() = entries.keys.toList()

    fun contains(appId: String): Boolean = entries.containsKey(appId)

    fun acquire(appId: String, factory: () -> T): Pair<T, Boolean> {
        val existing = entries[appId]
        if (existing != null) {
            return existing to true
        }
        val created = factory()
        entries[appId] = created
        trimToCapacity(protectedId = appId)
        return created to false
    }

    fun remove(appId: String): Boolean {
        val removed = entries.remove(appId) ?: return false
        onEvict(removed)
        return true
    }

    fun evictAllExcept(keepAppId: String?) {
        val toRemove = entries.keys.filter { it != keepAppId }.toList()
        for (id in toRemove) {
            entries.remove(id)?.let(onEvict)
        }
    }

    fun clear() {
        val all = entries.values.toList()
        entries.clear()
        for (item in all) onEvict(item)
    }

    private fun trimToCapacity(protectedId: String) {
        while (entries.size > maxCapacity) {
            val eldestKey = entries.keys.firstOrNull { it != protectedId } ?: break
            entries.remove(eldestKey)?.let(onEvict)
        }
    }
}
