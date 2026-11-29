package com.smartlife.relay.data

import com.smartlife.relay.domain.Device
import com.smartlife.relay.domain.Home
import com.smartlife.relay.domain.HomeRepository
import com.smartlife.relay.domain.NameStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Shows the user's own device names. Renaming only changes the label in this app (a [NameStore] on the phone);
 * it never writes to the device or to the cloud account.
 */
class NicknameHomeRepository(private val delegate: HomeRepository, private val names: NameStore) : HomeRepository {
    override fun homes(): Flow<List<Home>> = delegate.homes()

    override fun devices(homeId: String): Flow<List<Device>> =
        combine(delegate.devices(homeId), names.names) { devices, nicknames ->
            devices.map { d -> nicknames[d.id]?.let { d.copy(name = it) } ?: d }
        }

    override suspend fun rename(deviceId: String, name: String) = names.set(deviceId, name.trim())

    override suspend fun remove(deviceId: String) = delegate.remove(deviceId)
}
