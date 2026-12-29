package dev.oryxisandroid

import android.app.Application
import android.content.Context

/** Holds the model, so open shells outlive the activity. */
class OryxisApp : Application() {
    val model by lazy { AppModel(this) }
}

val Context.model get() = (applicationContext as OryxisApp).model
