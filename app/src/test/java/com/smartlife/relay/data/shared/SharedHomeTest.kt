package com.smartlife.relay.data.shared

import com.smartlife.relay.domain.ShareCode
import com.smartlife.relay.domain.SharedDevice
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedHomeTest {
    @Test fun importing_a_code_lists_renames_and_removes_the_device() = runBlocking {
        val store = MemorySharedDeviceStore()
        val sharing = StoreSharing(store)
        val homes = SharedHomeRepository(store)
        val code = ShareCode.encode(SharedDevice("abc123", "0123456789abcdef", "Boiler"))
        sharing.import(ShareCode.decode(code.lowercase()).getOrThrow())
        assertEquals(listOf("Boiler"), homes.devices("shared").first().map { it.name })
        homes.rename("abc123", "Water heater")
        assertEquals("Water heater", homes.devices("shared").first().single().name)
        assertEquals("0123456789abcdef", sharing.export("abc123").getOrThrow().localKey)
        homes.remove("abc123")
        assertTrue(homes.devices("shared").first().isEmpty())
        assertTrue(sharing.export("abc123").isFailure)
    }
}
