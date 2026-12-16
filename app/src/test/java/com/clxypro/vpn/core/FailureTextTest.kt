package com.clxypro.vpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FailureText classification: a real token rejection (401 errno 110) must
 * be told apart from a stalled account-server check, because the first
 * kills the session and the second must never touch it. Pure strings, so
 * this runs on the JVM.
 */
class FailureTextTest {

    /** The engine's rejection line from the 2026-12-16 outage log. */
    private val rejection =
        "15:01:51 clxy: session token rejected by auth server: clxy: " +
        "HTTP 401 errno 110: Invalid authentication token: Missing authentication"

    @Test
    fun isTokenRejected_realRejection() {
        assertTrue(FailureText.isTokenRejected(rejection))
        assertTrue(
            FailureText.isTokenRejected(
                "engine exited (1) 15:01:54 clxy: session token rejected by auth server: " +
                "clxy: HTTP 401 errno 110: Invalid authentication token: Missing authentication"
            )
        )
        assertTrue(FailureText.isTokenRejected("Invalid authentication token: Missing authentication"))
    }

    @Test
    fun isTokenRejected_stallIsNotRejection() {
        // The engine says "rejected" for stalls too; timeout words veto it.
        assertFalse(
            FailureText.isTokenRejected(
                "session token rejected by auth server: Post https://api.accounts.firefox.com" +
                "/v1/session/status: context deadline exceeded"
            )
        )
        assertFalse(FailureText.isTokenRejected(FailureText.SESSION_TIMEOUT))
        assertFalse(FailureText.isTokenRejected(FailureText.OAUTH_TIMEOUT))
        assertFalse(
            FailureText.isTokenRejected(
                "account server did not answer the sign-in token"
            )
        )
    }

    @Test
    fun isTokenRejected_otherFailures() {
        assertFalse(FailureText.isTokenRejected(""))
        assertFalse(FailureText.isTokenRejected("engine exited (1) dial tcp: i/o timeout"))
        assertFalse(FailureText.isTokenRejected("tunnel is up but carries nothing"))
    }

    @Test
    fun stallsStillClassifyAsStalls() {
        assertTrue(
            FailureText.isSessionTimeout(
                "Post https://api.accounts.firefox.com/v1/session/status: context deadline exceeded"
            )
        )
        assertEquals(
            FailureText.SESSION_TIMEOUT,
            FailureText.translate(
                "Post https://api.accounts.firefox.com/v1/session/status: context deadline exceeded"
            )
        )
        // A real rejection passes translate() untouched; the caller clears
        // the session instead of retrying it.
        assertEquals(rejection, FailureText.translate(rejection))
    }
}
