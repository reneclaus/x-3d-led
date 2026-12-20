package com.reneclaus.x3dled.app

import android.app.Application
import com.reneclaus.x3dled.app.di.AppContainer

class X3dLedApplication : Application() {
    /** Settable by tests, which swap in a container with a fake controller. */
    lateinit var container: AppContainer
        internal set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(applicationContext)
    }
}
