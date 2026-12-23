package com.clxypro.vpn.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FeaturesTest {

    @Test
    fun hiddenQuantumFallsBackToHyper() {
        // While QUANTUM_ENABLED is false, a stored Quantum selection
        // must never reach the UI or a service.
        if (!Features.QUANTUM_ENABLED) {
            assertEquals("firefox", Features.selectableCoreId("aether"))
        }
        assertEquals("firefox", Features.selectableCoreId("firefox"))
        assertEquals("", Features.selectableCoreId(""))
    }
}
