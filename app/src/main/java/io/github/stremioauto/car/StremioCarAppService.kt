package io.github.stremioauto.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.connection.CarConnection
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import io.github.stremioauto.CarLink
import io.github.stremioauto.InstallCheck

class StremioCarAppService : CarAppService() {
    private var connectionType: LiveData<Int>? = null
    private var connectionObserver: Observer<Int>? = null

    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreate() {
        super.onCreate()
        val appCtx = applicationContext
        val live = CarConnection(appCtx).type
        val obs = Observer<Int> { type ->
            if (type == CarConnection.CONNECTION_TYPE_NOT_CONNECTED) {
                CarLink.onCarDisconnected(appCtx)
            }
        }
        connectionType = live
        connectionObserver = obs
        live.observeForever(obs)
    }

    override fun onDestroy() {
        connectionObserver?.let { obs -> connectionType?.removeObserver(obs) }
        connectionObserver = null
        connectionType = null
        super.onDestroy()
    }

    override fun onCreateSession(): Session = object : Session() {
        init {
            if (InstallCheck.notifyOnSession(InstallCheck.shouldWarnNow(applicationContext))) {
                InstallCheck.notifyWrongInstall(applicationContext)
            }
        }

        override fun onCreateScreen(intent: Intent): Screen = CarScreen(carContext)
    }
}
