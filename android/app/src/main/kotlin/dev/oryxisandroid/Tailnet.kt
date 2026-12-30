package dev.oryxisandroid

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.MobileVault
import uniffi.oryxis_mobile.TailnetDevice
import uniffi.oryxis_mobile.TailscaleAccess
import uniffi.oryxis_mobile.isTailscaleAddress

const val TAILSCALE_APP = "com.tailscale.ipn"

/** What Tailscale says is in the tailnet, while its page is open. */
class Tailnet(private val vault: MobileVault) {
    /** Whether the vault holds an access; `null` until it was asked. */
    var connected by mutableStateOf<Boolean?>(null)
        private set
    var devices by mutableStateOf<List<TailnetDevice>?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** The ids of the devices to add. */
    val chosen = mutableStateSetOf<String>()

    /** Read the list, with the access that is kept. */
    suspend fun read() = ask {
        connected = vault.hasTailscale()
        if (connected == true) show(vault.tailnetDevices())
    }

    suspend fun connect(access: TailscaleAccess) = ask {
        show(vault.connectTailscale(access))
        connected = true
    }

    suspend fun forget() = ask {
        vault.disconnectTailscale()
        connected = false
        devices = null
        chosen.clear()
    }

    private fun show(found: List<TailnetDevice>) {
        devices = found
        chosen.retainAll(found.filter { it.hostId == null }.map { it.id }.toSet())
    }

    private suspend fun ask(what: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        try {
            withContext(Dispatchers.IO) { what() }
        } catch (_: MobileException.Locked) {
            // The lock screen says so.
        } catch (e: MobileException) {
            error = e.message
        } finally {
            busy = false
        }
    }
}

/** Whether [host] is dialled at an address of a tailnet: its own, or that of
 *  the first host on the way. */
fun needsTailscale(host: Host, hosts: List<Host>): Boolean {
    val first = host.jumpHosts.firstOrNull()?.let { id -> hosts.find { it.id == id } ?: return false } ?: host
    // The proxy is dialled instead, and may be anywhere.
    if (first.options.proxy != null || first.options.savedProxy != null) return false
    return isTailscaleAddress(first.hostname)
}

fun isVpnOn(context: Context): Boolean {
    val networks = context.getSystemService(ConnectivityManager::class.java)
    @Suppress("DEPRECATION") // What came after it only tells of changes.
    return networks.allNetworks.any {
        networks.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }
}
