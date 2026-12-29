package dev.oryxisandroid

import android.app.Application
import android.content.Context

/** Holds the model, so open shells outlive the activity. */
class OryxisApp : Application() {
    val model by lazy { AppModel(this) }

    override fun onCreate() {
        super.onCreate()
        // The local tests run the engine of the computer they are on.
        if (System.getProperty("java.vm.name") == "Dalvik") Tls.init(this)
    }
}

val Context.model get() = (applicationContext as OryxisApp).model
