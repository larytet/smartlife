package com.smartlife.relay.data.fake

import com.smartlife.relay.domain.WifiNetwork
import com.smartlife.relay.domain.WifiScanner

/** Returns a fixed list of networks; empty by default, so the shipped demo shows no invented networks. */
class FakeWifiScanner(private val networks: List<WifiNetwork> = emptyList(), private val current: String? = null) : WifiScanner {
    override suspend fun scan(): Result<List<WifiNetwork>> = Result.success(networks)

    override suspend fun currentSsid(): String? = current
}
