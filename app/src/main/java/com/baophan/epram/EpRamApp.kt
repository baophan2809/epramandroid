package com.baophan.epram

import android.app.Application

class EpRamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        FillEngine.init(this)
    }
}
