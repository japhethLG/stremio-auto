package io.github.stremioauto.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.connection.CarConnection
import androidx.car.app.validation.HostValidator
import io.github.stremioauto.CarLink
import io.github.stremioauto.InstallCheck

class StremioCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreate() {
        super.onCreate()
        if (!watchingConnection) {
            watchingConnection = true
            CarConnection(applicationContext).type.observeForever { type ->
                if (type == CarConnection.CONNECTION_TYPE_NOT_CONNECTED) {
                    CarLink.onCarDisconnected(applicationContext)
                }
            }
        }
    }

    override fun onCreateSession(): Session = object : Session() {
        init {
            if (InstallCheck.notifyOnSession(InstallCheck.shouldWarnNow(applicationContext))) {
                InstallCheck.notifyWrongInstall(applicationContext)
            }
        }

        override fun onCreateScreen(intent: Intent): Screen = CarScreen(carContext)
    }

    companion object {
        private var watchingConnection = false
    }
}
