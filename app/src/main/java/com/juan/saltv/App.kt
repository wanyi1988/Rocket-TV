package com.juan.saltv

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Repo.init(this)
        Cloud.init(this)
    }
}
