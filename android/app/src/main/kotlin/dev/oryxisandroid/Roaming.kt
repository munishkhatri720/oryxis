package dev.oryxisandroid

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/** Calls [onChange], on a thread of the system's, when the phone goes online over another network. */
fun watchNetwork(context: Context, onChange: () -> Unit) =
    context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange()
        },
    )
