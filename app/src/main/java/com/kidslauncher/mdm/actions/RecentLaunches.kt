package com.kidslauncher.mdm.actions

/** Session history, not a running-process list. Never store task screenshots or usage logs. */
internal object RecentLaunches {
    private val recent = linkedSetOf<String>()

    @Synchronized fun opened(pkg: String) {
        recent.remove(pkg)
        recent.add(pkg)
        if (recent.size > 12) recent.remove(recent.first())
    }

    @Synchronized fun closed(pkg: String) { recent.remove(pkg) }
    @Synchronized fun newestFirst() = recent.toList().asReversed()
}
