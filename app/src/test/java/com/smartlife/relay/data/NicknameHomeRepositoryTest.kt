package com.smartlife.relay.data

import com.smartlife.relay.data.fake.FakeBackend
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class NicknameHomeRepositoryTest {
    private val backend = FakeBackend.demo(latencyMs = 0)
    private fun repo(names: MemoryNameStore = MemoryNameStore()) = NicknameHomeRepository(backend, names) to names
    private fun nameOf(r: NicknameHomeRepository, id: String) = runBlocking { r.devices(FakeBackend.HOME_ID).first().first { it.id == id }.name }

    @Test fun `original names are shown until a nickname is set`() {
        val (r, _) = repo()
        assertEquals("WiFi relay", nameOf(r, "dev-relay"))
    }

    @Test fun `renaming stores a local nickname and leaves the backend untouched`() = runBlocking {
        val (r, names) = repo()
        r.rename("dev-relay", "  Boiler  ")
        assertEquals("Boiler", nameOf(r, "dev-relay"))
        assertEquals(mapOf("dev-relay" to "Boiler"), names.names.value)
        assertEquals("WiFi relay", backend.devices(FakeBackend.HOME_ID).first().first { it.id == "dev-relay" }.name)
    }

    @Test fun `a blank name restores the original`() = runBlocking {
        val (r, _) = repo(MemoryNameStore(mapOf("dev-lamp" to "Desk")))
        assertEquals("Desk", nameOf(r, "dev-lamp"))
        r.rename("dev-lamp", "   ")
        assertEquals("Desk lamp", nameOf(r, "dev-lamp"))
    }

    @Test fun `other devices are not affected`() = runBlocking {
        val (r, _) = repo()
        r.rename("dev-relay", "Boiler")
        assertEquals("Desk lamp", nameOf(r, "dev-lamp"))
    }
}
