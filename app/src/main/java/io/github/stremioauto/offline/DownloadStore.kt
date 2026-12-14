package io.github.stremioauto.offline

import android.content.Context
import android.os.StatFs
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.StreamResolver
import io.github.stremioauto.data.SubtitleItem
import io.github.stremioauto.data.stremioJson
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.UUID

data class SpaceCheck(
    val ok: Boolean,
    val availableBytes: Long,
)

/**
 * Atomic file-backed index and bundle storage under `filesDir/offline/`.
 * Stores metadata snapshots, local artwork, external subtitles, and media files on the same
 * partition so download finalization is an O(1) atomic rename.
 */
class DownloadStore(
    val rootDir: File,
    private val spaceProvider: () -> Pair<Long, Long> = { defaultStatFs(rootDir) },
) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, "offline"))

    private val lock = Any()
    private val indexFile = File(rootDir, "index.json")
    private val records = LinkedHashMap<String, DownloadRecord>()

    init {
        rootDir.mkdirs()
        loadAndRecover()
    }

    private fun loadAndRecover() {
        synchronized(lock) {
            records.clear()
            if (indexFile.isFile) {
                val raw = runCatching { indexFile.readText() }.getOrNull()
                val loaded = raw?.let {
                    runCatching { stremioJson.decodeFromString<List<DownloadRecord>>(it) }.getOrNull()
                }.orEmpty()
                for (rec in loaded) {
                    val recovered = when (rec.status) {
                        DownloadStatus.DOWNLOADING, DownloadStatus.PREPARING ->
                            rec.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L)
                        DownloadStatus.COMPLETED -> {
                            val ok = rec.mediaPath != null && File(rec.mediaPath).isFile
                            if (ok) rec.copy(speedBytesPerSec = 0L)
                            else rec.copy(status = DownloadStatus.FAILED, errorMessage = "Offline file missing", speedBytesPerSec = 0L)
                        }
                        else -> rec.copy(speedBytesPerSec = 0L)
                    }
                    records[recovered.id] = recovered
                }
            }
            // Remove orphan directories not referenced in index.json
            val knownIds = records.keys
            rootDir.listFiles()?.forEach { f ->
                if (f.isDirectory && f.name !in knownIds) {
                    runCatching { f.deleteRecursively() }
                }
            }
            persistLocked()
        }
    }

    fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(16)

    fun dirFor(id: String): File = File(rootDir, id).apply { mkdirs() }

    fun all(): List<DownloadRecord> = synchronized(lock) {
        records.values.sortedWith(
            compareBy<DownloadRecord>(
                {
                    when (it.status) {
                        DownloadStatus.DOWNLOADING, DownloadStatus.PREPARING -> 0
                        DownloadStatus.QUEUED, DownloadStatus.WAITING_FOR_WIFI -> 1
                        DownloadStatus.PAUSED, DownloadStatus.STALLED, DownloadStatus.LINK_EXPIRED -> 2
                        DownloadStatus.COMPLETED -> 3
                        DownloadStatus.FAILED -> 4
                    }
                },
                { -(it.completedAt ?: it.createdAt) },
            ),
        )
    }

    fun get(id: String): DownloadRecord? = synchronized(lock) { records[id] }

    fun upsert(record: DownloadRecord) {
        synchronized(lock) {
            records[record.id] = record
            persistLocked()
        }
    }

    fun update(id: String, transform: (DownloadRecord) -> DownloadRecord): DownloadRecord? {
        synchronized(lock) {
            val existing = records[id] ?: return null
            val updated = transform(existing)
            records[id] = updated
            persistLocked()
            return updated
        }
    }

    fun delete(id: String): DownloadRecord? {
        val removed = synchronized(lock) {
            val r = records.remove(id)
            if (r != null) persistLocked()
            r
        }
        runCatching { File(rootDir, id).deleteRecursively() }
        return removed
    }

    fun clearAll() {
        val ids = synchronized(lock) {
            val copy = records.keys.toList()
            records.clear()
            persistLocked()
            copy
        }
        for (id in ids) {
            runCatching { File(rootDir, id).deleteRecursively() }
        }
    }

    fun findCompleted(videoId: String): DownloadRecord? = synchronized(lock) {
        records.values.firstOrNull {
            it.videoId == videoId &&
                it.status == DownloadStatus.COMPLETED &&
                it.mediaPath != null &&
                File(it.mediaPath).isFile
        }
    }

    fun findPlayable(videoId: String, streamJson: String? = null): DownloadRecord? = synchronized(lock) {
        val matching = records.values.filter { it.videoId == videoId }
        val completed = matching.firstOrNull {
            it.status == DownloadStatus.COMPLETED && it.mediaPath != null && File(it.mediaPath).isFile
        }
        if (completed != null) return completed
        if (streamJson != null) {
            matching.firstOrNull { it.isPlayablePartial && it.streamJson == streamJson }?.let { return it }
        }
        matching.firstOrNull { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PREPARING }
            ?: matching.firstOrNull { it.isPlayablePartial }
    }

    fun findByVideoId(videoId: String): List<DownloadRecord> = synchronized(lock) {
        records.values.filter { it.videoId == videoId }
    }

    fun findByMetaId(metaId: String): List<DownloadRecord> = synchronized(lock) {
        records.values.filter { it.metaId == metaId }
    }

    fun findByInfoHash(infoHash: String, fileIdx: Int? = null): DownloadRecord? = synchronized(lock) {
        val ih = infoHash.lowercase()
        records.values.firstOrNull {
            it.infoHash?.equals(ih, ignoreCase = true) == true &&
                (fileIdx == null || it.fileIdx == null || it.fileIdx == fileIdx) &&
                it.status != DownloadStatus.FAILED
        }
    }

    fun loadSavedMeta(metaId: String): MetaDetail? {
        val path = synchronized(lock) {
            records.values.firstOrNull { it.metaId == metaId && !it.metaPath.isNullOrBlank() }?.metaPath
        } ?: return null
        val f = File(path)
        if (!f.isFile) return null
        return runCatching { stremioJson.decodeFromString<MetaDetail>(f.readText()) }.getOrNull()
    }

    fun availableSpaceBytes(): Long = spaceProvider().first.coerceAtLeast(0L)

    fun usedSpaceBytes(): Long = synchronized(lock) {
        var total = 0L
        for (rec in records.values) {
            if (rec.sourceKind == DownloadSourceKind.HLS) {
                val hlsRoot = rec.mediaPath?.let { File(it).parentFile }
                    ?.takeIf { it.isDirectory }
                    ?: File(rootDir, "${rec.id}/hls")
                val diskBytes = HlsOfflineStore.sumDirectoryBytes(hlsRoot)
                total += maxOf(diskBytes, rec.bytesDownloaded.coerceAtLeast(0L))
            } else {
                val mediaFile = rec.mediaPath?.let { File(it) }
                if (mediaFile != null && mediaFile.isFile) {
                    total += mediaFile.length()
                } else {
                    total += rec.bytesDownloaded.coerceAtLeast(0L)
                }
            }
        }
        total
    }

    fun reservedRemainingBytes(excludeId: String? = null): Long = synchronized(lock) {
        var total = 0L
        for (rec in records.values) {
            if (rec.id == excludeId) continue
            if (rec.status == DownloadStatus.COMPLETED || rec.status == DownloadStatus.FAILED) continue
            if (rec.totalBytes > rec.bytesDownloaded) {
                total += (rec.totalBytes - rec.bytesDownloaded)
            }
        }
        total
    }

    fun checkSpaceAvailable(
        neededBytes: Long,
        storageLimitBytes: Long,
        excludeId: String? = null,
    ): SpaceCheck {
        val (avail, totalPart) = spaceProvider()
        val floor = minOf(1024L * 1024L * 1024L, totalPart / 10L).coerceAtLeast(100L * 1024L * 1024L)
        val reserved = reservedRemainingBytes(excludeId)
        val partitionUsable = (avail - reserved - floor).coerceAtLeast(0L)
        val effectiveUsable = if (storageLimitBytes > 0L) {
            val used = usedSpaceBytes()
            val capUsable = (storageLimitBytes - used - reserved).coerceAtLeast(0L)
            minOf(partitionUsable, capUsable)
        } else {
            partitionUsable
        }
        val ok = neededBytes <= 0L || neededBytes <= effectiveUsable
        return SpaceCheck(ok = ok, availableBytes = effectiveUsable)
    }

    fun saveMetaBundle(
        id: String,
        meta: MetaDetail?,
        fallbackPosterUrl: String?,
        http: OkHttpClient,
    ): Triple<String?, String?, String?> {
        val dir = dirFor(id)
        var metaPath: String? = null
        if (meta != null) {
            runCatching {
                val f = File(dir, "meta.json")
                val tmp = File(dir, "meta.json.tmp")
                tmp.writeText(stremioJson.encodeToString(meta))
                if (!tmp.renameTo(f)) {
                    f.writeText(tmp.readText())
                    tmp.delete()
                }
                metaPath = f.absolutePath
            }
        }
        val posterUrl = meta?.poster?.takeIf { it.startsWith("http") } ?: fallbackPosterUrl?.takeIf { it.startsWith("http") }
        val backdropUrl = meta?.background?.takeIf { it.startsWith("http") }
        val posterPath = posterUrl?.let { downloadSmallAsset(it, File(dir, "poster.img"), MAX_IMAGE_BYTES, http) }
        val backdropPath = backdropUrl?.let { downloadSmallAsset(it, File(dir, "backdrop.img"), MAX_IMAGE_BYTES, http) }
        return Triple(metaPath, posterPath, backdropPath)
    }

    fun saveSubtitles(
        id: String,
        candidates: List<SubtitleItem>,
        preferredLang: String,
        activeSubtitle: SubtitleItem?,
        http: OkHttpClient,
    ): List<OfflineSubtitle> {
        if (candidates.isEmpty() && activeSubtitle == null) return emptyList()
        val subsDir = File(dirFor(id), "subs").apply { mkdirs() }
        val chosen = LinkedHashMap<String, SubtitleItem>()
        if (activeSubtitle != null && activeSubtitle.url.startsWith("http")) {
            chosen[activeSubtitle.url] = activeSubtitle
        }
        val pref = preferredLang.trim().lowercase().takeIf { it.isNotBlank() && it != "off" }
        val matchLangs = buildList {
            if (pref != null) add(pref)
            if (pref != "en" && pref != "eng") add("en")
        }
        for (lang in matchLangs) {
            for (s in candidates) {
                if (chosen.size >= MAX_BUNDLED_SUBS) break
                if (!s.url.startsWith("http")) continue
                val sl = s.lang.trim().lowercase()
                if (sl == lang || sl.startsWith(lang) || (lang == "en" && sl == "eng")) {
                    chosen.putIfAbsent(s.url, s)
                }
            }
        }
        if (chosen.isEmpty()) {
            candidates.filter { it.url.startsWith("http") }.take(1).forEach { chosen[it.url] = it }
        }
        val saved = mutableListOf<OfflineSubtitle>()
        var idx = 0
        for (sub in chosen.values) {
            val mime = StreamResolver.subtitleMimeType(sub.url)
            val ext = when {
                sub.url.lowercase().contains(".vtt") -> "vtt"
                sub.url.lowercase().contains(".ass") || sub.url.lowercase().contains(".ssa") -> "ass"
                else -> "srt"
            }
            val dest = File(subsDir, "sub_${idx++}.$ext")
            val path = downloadSmallAsset(sub.url, dest, MAX_SUB_BYTES, http)
            if (path != null) {
                val lang = sub.lang.ifBlank { "und" }
                val label = if (sub.addonName.isNotBlank()) "$lang (${sub.addonName})" else lang
                saved.add(
                    OfflineSubtitle(
                        id = sub.id.ifBlank { "sub_$idx" },
                        lang = lang,
                        label = label,
                        localPath = path,
                        mimeType = mime,
                    ),
                )
            }
        }
        return saved
    }

    private fun downloadSmallAsset(url: String, dest: File, maxBytes: Int, http: OkHttpClient): String? {
        return runCatching {
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val bytes = body.byteStream().use { inp ->
                    val buf = ByteArray(16 * 1024)
                    val out = java.io.ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) return null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
                if (bytes.isEmpty()) return null
                val tmp = File(dest.parentFile, "${dest.name}.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(dest)) {
                    dest.writeBytes(bytes)
                    tmp.delete()
                }
                dest.absolutePath
            }
        }.getOrNull()
    }

    private fun persistLocked() {
        runCatching {
            rootDir.mkdirs()
            val tmp = File(rootDir, "index.json.tmp")
            tmp.writeText(stremioJson.encodeToString(records.values.toList()))
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    companion object {
        private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
        private const val MAX_SUB_BYTES = 2 * 1024 * 1024
        private const val MAX_BUNDLED_SUBS = 3

        private fun defaultStatFs(dir: File): Pair<Long, Long> = runCatching {
            dir.mkdirs()
            val sf = StatFs(dir.absolutePath)
            sf.availableBytes to sf.totalBytes
        }.getOrDefault(0L to 0L)
    }
}
