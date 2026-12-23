package com.clxypro.vpn.core

/**
 * Compile-time feature switches. Flip one back to true and rebuild to
 * restore the feature exactly as it was — nothing is deleted.
 */
object Features {

    /**
     * CLXY Quantum (Aether/MASQUE). Hidden 2026-12-23 at the owner's
     * order while the carrier paths are down: the home engine switcher
     * and the protocol list drop Quantum, every Quantum-only surface
     * (Psiphon exit, relay list) follows the selected core away, and a
     * stored "aether" selection falls back to Hyper at startup. All
     * Quantum code — AetherCore, QuantumSub, the Psiphon exit, the
     * panel relay machinery — stays in the build, registered and
     * compiled, so bringing it back is this one flag.
     */
    const val QUANTUM_ENABLED = false

    /** The core id the app may actually select right now. */
    fun selectableCoreId(coreId: String): String =
        if (!QUANTUM_ENABLED && coreId == "aether") "firefox" else coreId
}
