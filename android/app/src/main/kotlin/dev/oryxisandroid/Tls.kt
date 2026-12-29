package dev.oryxisandroid

import android.content.Context

/** Lets the engine check certificates with Android's own trust store. */
object Tls {
    init {
        System.loadLibrary("oryxis_mobile")
    }

    /** Before the engine's first HTTPS request. */
    @JvmStatic
    external fun init(context: Context)
}
