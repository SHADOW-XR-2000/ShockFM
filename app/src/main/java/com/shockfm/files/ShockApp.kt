package com.shockfm.files

import android.app.Application
import android.content.Context

class ShockApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ctx = applicationContext
    }

    companion object {
        lateinit var ctx: Context
    }
}
