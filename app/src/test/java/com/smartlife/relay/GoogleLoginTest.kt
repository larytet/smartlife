package com.smartlife.relay

import com.smartlife.relay.data.fake.FakeBackend
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleLoginTest {
    private fun backend() = FakeBackend(latencyMs = 0)

    @Test fun `valid token signs in with the google e-mail`() = runTest {
        val b = backend()
        val r = b.loginWithGoogle("token-123", "me@gmail.com")
        assertTrue(r.isSuccess); assertEquals("me@gmail.com", r.getOrThrow().email); assertEquals("me@gmail.com", b.session.value?.email)
    }

    @Test fun `blank token is rejected and leaves the user signed out`() = runTest {
        val b = backend()
        assertTrue(b.loginWithGoogle("  ", "me@gmail.com").isFailure)
        assertNull(b.session.value)
    }

    @Test fun `google account cannot be used with an empty password`() = runTest {
        val b = backend()
        b.loginWithGoogle("t", "me@gmail.com"); b.logout()
        assertFalse(b.login("me@gmail.com", "").isSuccess)
    }

    @Test fun `missing e-mail falls back to a placeholder account`() = runTest {
        assertEquals("google.user@example.com", backend().loginWithGoogle("t", null).getOrThrow().email)
    }
}
