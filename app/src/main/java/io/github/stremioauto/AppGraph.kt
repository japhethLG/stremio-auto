package io.github.stremioauto

import android.content.Context
import coil.ImageLoader
import io.github.stremioauto.data.Account
import io.github.stremioauto.data.ProgressStore
import io.github.stremioauto.data.Repository
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.StremioApi
import io.github.stremioauto.server.BuiltInServerController
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared process-wide dependencies (single OkHttpClient, Coil ImageLoader, Repository).
 * Coil inside a Car Presentation uses this ImageLoader directly without tying to an Activity lifecycle.
 */
object AppGraph {
    @Volatile private var instance: Container? = null

    class Container(appContext: Context) {
        val context: Context = appContext.applicationContext
        val http: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val imageLoader: ImageLoader = ImageLoader.Builder(context)
            .okHttpClient(http)
            .allowHardware(false)
            .crossfade(false)
            .build()
        val settings: Settings = Settings(context)
        val account: Account = Account(context)
        val progress: ProgressStore = ProgressStore(context)
        val api: StremioApi = StremioApi(http) { settings.apiBase }
        val repository: Repository = Repository(http, api, settings, account, progress) {
            settings.effectiveServerUrl(context)
        }
    }

    fun get(context: Context): Container {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: Container(context.applicationContext).also { instance = it }
        }
    }

    fun resetForTest() {
        synchronized(this) {
            BuiltInServerController.stop()
            instance?.repository?.invalidateAll()
            instance = null
        }
    }
}
