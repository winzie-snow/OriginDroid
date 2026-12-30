// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.OutputStream

internal fun allowedWifi(wifi: Boolean, cellular: Boolean, vpn: Boolean, internet: Boolean) =
    wifi && !cellular && !vpn && internet

/** One tap uses one Wi-Fi network. No requestNetwork or process-wide binding. */
internal class WifiDownload(private val manager: ConnectivityManager) {
    private fun activeWifi(): Network {
        fun unavailable(): Nothing = throw RepairFailure("Connect to Wi-Fi without a VPN to resume. Mobile data is blocked.")
        val current = manager.activeNetwork ?: unavailable()
        val caps = manager.getNetworkCapabilities(current) ?: unavailable()
        if (!allowedWifi(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))) unavailable()
        return current
    }

    // The caller can finish verification offline when every chunk is present.
    private val network by lazy { activeWifi() }

    fun fetch(chunk: Proposal, output: OutputStream, progress: (String) -> Unit) {
        val selected = network
        if (activeWifi() != selected) throw RepairFailure("Wi-Fi changed. Check progress before resuming.")
        VivoRepair.fetch(selected, chunk, output, progress)
    }
}
