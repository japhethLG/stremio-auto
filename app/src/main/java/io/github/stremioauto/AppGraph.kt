package io.github.stremioauto

import android.content.Context
import coil.ImageLoader
import io.github.stremioauto.data.Account
import io.github.stremioauto.data.ProgressStore
import io.github.stremioauto.data.Repository
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.SkipIntroClient
import io.github.stremioauto.data.StremioApi
import io.github.stremioauto.offline.OfflineDownloadManager
import io.github.stremioauto.server.BuiltInServerController
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared process-wide dependencies (single OkHttpClient, Coil ImageLoader, Repository).
 * Coil inside a Car Presentation uses this ImageLoader directly without tying to an Activity lifecycle.
 */
object AppGraph {
    const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    @Volatile private var instance: Container? = null

    fun createApiHttpClient(
        connectTimeoutSec: Long = 15L,
        readTimeoutSec: Long = 20L,
    ): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 12
        }
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor { chain ->
                val orig = chain.request()
                val builder = orig.newBuilder()
                if (orig.header("User-Agent") == null) {
                    builder.header("User-Agent", BROWSER_USER_AGENT)
                }
                if (orig.header("Accept") == null) {
                    builder.header("Accept", "application/json, text/plain, */*")
                }
                if (orig.header("Accept-Language") == null) {
                    builder.header("Accept-Language", "en-US,en;q=0.9")
                }
                chain.proceed(builder.build())
            }
            .build()
    }

    class Container(appContext: Context) {
        val context: Context = appContext.applicationContext
        val http: OkHttpClient = createApiHttpClient()
        private val imageHttp: OkHttpClient = http.newBuilder()
            .dispatcher(Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 6
            })
            .build()
        val imageLoader: ImageLoader = ImageLoader.Builder(context)
            .okHttpClient(imageHttp)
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
        val skipIntro: SkipIntroClient = SkipIntroClient(http)
        val downloads: OfflineDownloadManager = OfflineDownloadManager(
            context = context,
            http = http,
            settings = settings,
            progress = progress,
            repositoryProvider = { repository },
        )
    }

    fun get(context: Context): Container {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: Container(context.applicationContext).also { instance = it }
        }
    }

    fun resetForTest() {
        synchronized(this) {
            instance?.downloads?.closeForTest()
            BuiltInServerController.stop()
            instance?.repository?.invalidateAll()
            instance = null
        }
    }
}
