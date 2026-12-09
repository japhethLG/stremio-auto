package io.github.stremioauto

import android.media.MediaDescription
import android.media.browse.MediaBrowser
import android.os.Bundle
import android.service.media.MediaBrowserService

/**
 * Exposes the shared MediaSession token and a Continue Watching browse tree to Android Auto's
 * media card and steering-wheel controls.
 */
class MediaService : MediaBrowserService() {
    override fun onCreate() {
        super.onCreate()
        sessionToken = CarLink.mediaSession(this).sessionToken
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot {
        if (InstallCheck.notifyInstall(clientPackageName, InstallCheck.shouldWarnNow(this))) {
            InstallCheck.notifyWrongInstall(this)
        }
        return BrowserRoot(ROOT_ID, null)
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) {
        when (parentId) {
            ROOT_ID -> {
                val folder = MediaBrowser.MediaItem(
                    MediaDescription.Builder()
                        .setMediaId(CONTINUE_ID)
                        .setTitle(getString(R.string.continue_watching))
                        .build(),
                    MediaBrowser.MediaItem.FLAG_BROWSABLE,
                )
                result.sendResult(mutableListOf(folder))
            }
            CONTINUE_ID -> {
                val entries = AppGraph.get(this).progress.localEntries()
                val items = entries.map { entry ->
                    MediaBrowser.MediaItem(
                        MediaDescription.Builder()
                            .setMediaId(entry.videoId)
                            .setTitle(entry.name)
                            .setSubtitle(entry.episodeLabel ?: entry.addonName ?: "")
                            .build(),
                        MediaBrowser.MediaItem.FLAG_PLAYABLE,
                    )
                }.toMutableList()
                result.sendResult(items)
            }
            else -> result.sendResult(mutableListOf())
        }
    }

    companion object {
        const val ROOT_ID = "root"
        const val CONTINUE_ID = "continue_watching"
    }
}
