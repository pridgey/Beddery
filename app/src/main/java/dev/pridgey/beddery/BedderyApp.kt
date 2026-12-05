package dev.pridgey.beddery

import android.app.Application
import dev.pridgey.beddery.system.Notifications

class BedderyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        // If Beddery was stopped mid tent glow, don't leave the phone with both screens on.
        dev.pridgey.beddery.system.BothScreens.resetIfLeftOn(this)
    }
}
