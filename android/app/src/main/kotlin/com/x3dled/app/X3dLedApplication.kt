package com.x3dled.app

import android.app.Application
import com.x3dled.app.di.AppContainer

class X3dLedApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(applicationContext)
    }
}
