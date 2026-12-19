package com.example.core

import java.util.concurrent.atomic.AtomicReference

/**
 * Prevents loading two incompatible Go `c-shared` runtimes (`libgojni.so` from gomobile
 * sing-box/Xray/MASQUE AND `libam-go.so` from amneziawg-android) into the same Android Linux
 * process simultaneously, which otherwise triggers an immediate native SIGSEGV/SIGABRT due to
 * colliding Go runtime signal handlers and TLS state.
 */
object GoNativeRuntimeGuard {

    enum class GoRuntimeFamily(val label: String) {
        NONE("none"),
        GOMOBILE_LIBGOJNI("sing-box / Xray / masque.aar (libgojni.so)"),
        AMNEZIA_LIBAMGO("AmneziaWG (libam-go.so)")
    }

    private val loaded = AtomicReference(GoRuntimeFamily.NONE)

    fun current(): GoRuntimeFamily = loaded.get()

    /**
     * Attempts to reserve the process Go runtime slot for [requested].
     * Returns `null` if safe to proceed, or a human-readable error message if another
     * incompatible Go runtime is already initialized in this process.
     */
    fun tryAcquire(requested: GoRuntimeFamily): String? {
        if (requested == GoRuntimeFamily.NONE) return null
        while (true) {
            val cur = loaded.get()
            if (cur == requested) return null
            if (cur == GoRuntimeFamily.NONE) {
                if (loaded.compareAndSet(GoRuntimeFamily.NONE, requested)) {
                    return null
                }
                continue
            }
            return "В текущем процессе уже загружено другое Go-ядро (${cur.label}). " +
                "Чтобы переключиться на ${requested.label} без аварийного сбоя, закройте VbPN из списка недавних приложений и откройте снова."
        }
    }
}
