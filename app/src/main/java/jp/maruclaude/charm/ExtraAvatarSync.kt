package jp.maruclaude.charm

import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.NoiseHeader
import jp.nuits.muse.protocol.NoiseServiceType
import jp.nuits.muse.protocol.strictObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * 6.9: 公式アバターの追加状態 (playing_music 等) の取得。
 *
 * SDK (muse-gadget-android v0.4.0) の AvatarSync は still/idle/waking/working
 * しか取得しないため、identity 応答の video_variants に他の種類が含まれて
 * いても無視されていた。ここでは同じ identity を最小限の追加リクエストで
 * 読み、(1) 種類キー一覧を診断用に返し、(2) 未取得の種類があれば
 * AvatarSync と同じ検証 (URL形式・サイズ上限・Range取得・ETag) で
 * ダウンロードして別キャッシュに保存する。
 *
 * 失敗しても例外を外へ出さず、既存のアバター表示には影響させない。
 * キー名以外 (URL・トークン等) は診断に出さない。
 */
object ExtraAvatarSync {
    /** 取得を試みる未取得の種類。playing_music を最優先にする。 */
    val WANTED_KINDS = listOf(
        "playing_music",
        "making_something",
        "milestone_level_up",
        "taking_notes",
        "waiting_for_subagents",
        "flip",
    )

    data class Result(
        /** video_variants のキー一覧 (診断表示用)。取得失敗時は null。 */
        val variantKeys: List<String>?,
        /** 取得済み追加クリップ kind -> file */
        val clips: Map<String, File>,
    )

    private const val IDENTITY_PATH = "/api/gadget/identity"
    private const val AVATAR_PREFIX = "/api/gadget/identity/avatar?"
    private const val RANGE_CHUNK_BYTES = 262_144
    private const val MAX_CLIP_BYTES = 8 * 1024 * 1024
    private val mutex = Mutex()
    private val diskLock = Any()

    private data class Asset(val file: File, val url: String, val etag: String?)
    private data class Cache(
        val owner: String,
        val revision: String = "",
        val files: Map<String, Asset> = emptyMap(),
    )

    private fun extraDir(baseDir: File): File = File(baseDir, "avatar-extra")
    private fun manifestFile(baseDir: File): File = File(extraDir(baseDir), "manifest.json")

    private fun cached(baseDir: File, owner: String): Cache {
        val manifest = manifestFile(baseDir)
        if (!manifest.isFile || owner.isBlank()) return Cache(owner)
        return try {
            val json = strictObject(manifest.readText())
            if (json.opt("owner_key") != owner) return Cache(owner)
            val files = mutableMapOf<String, Asset>()
            for (kind in WANTED_KINDS) {
                val row = json.optJSONObject(kind) ?: continue
                val name = row.getString("file")
                if (!name.matches(Regex("$kind-[a-f0-9-]{36}\\.mp4"))) continue
                val file = File(extraDir(baseDir), name)
                if (!file.isFile || file.length() <= 0L) continue
                files[kind] = Asset(file, row.getString("url"), row.opt("etag") as? String)
            }
            Cache(owner, json.optString("revision", ""), files)
        } catch (_: Exception) {
            Cache(owner)
        }
    }

    /** 接続前でも使えるよう、キャッシュ済み追加クリップだけ読み込む。 */
    fun loadCached(baseDir: File, ownerKey: String): Map<String, File> =
        synchronized(diskLock) {
            if (ownerKey.isBlank()) emptyMap()
            else cached(baseDir, ownerKey).files.mapValues { it.value.file }
        }

    private fun save(baseDir: File, cache: Cache) {
        val manifest = JSONObject().put("owner_key", cache.owner)
            .put("revision", cache.revision)
        for ((kind, asset) in cache.files) {
            manifest.put(
                kind,
                JSONObject().put("file", asset.file.name).put("url", asset.url)
                    .put("etag", asset.etag),
            )
        }
        val dir = extraDir(baseDir).apply { mkdirs() }
        val temp = File.createTempFile("manifest-", ".tmp", dir)
        try {
            temp.writeText(manifest.toString())
            Files.move(
                temp.toPath(), manifestFile(baseDir).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            temp.delete()
        }
    }

    private fun url(variants: JSONObject): String {
        // 丸画面は明るい背景前提で light 優先 (AvatarSync preferLight=true と同じ)
        for (key in listOf("light", "dark")) {
            val path = variants.opt(key) as? String ?: continue
            if (path.startsWith(AVATAR_PREFIX) &&
                path.length in (AVATAR_PREFIX.length + 1)..1023 &&
                path.all { it in '!'..'~' && it != '#' && it != '\\' }
            ) return path
        }
        throw IOException("Invalid avatar URL")
    }

    private fun gadgetHeaders(extra: List<NoiseHeader> = emptyList()) = extra + listOf(
        NoiseHeader("x-request-id", UUID.randomUUID().toString()),
        NoiseHeader("x-app-id", "musegadget"),
    )

    private val rangeHeader = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
    private fun strongTag(value: String?) = value?.takeIf { tag ->
        tag.length in 2..95 && tag.first() == '"' && tag.last() == '"' &&
            tag.substring(1, tag.lastIndex).all { it in '!'..'~' && it != '"' && it != '\\' }
    }

    /** AvatarSync.download と同じ検証で1クリップ取得する。 */
    private suspend fun download(
        session: LinkSession, path: String, target: File, previous: Asset?,
    ): Asset {
        val max = MAX_CLIP_BYTES
        val known = if (previous?.url == path) strongTag(previous.etag) else null
        var total: Int? = null
        var etag: String? = null
        var retries = 0
        var offset = 0
        target.outputStream().use { out ->
            while (offset < max) {
                val end = minOf(offset + RANGE_CHUNK_BYTES, total ?: max) - 1
                val headers = mutableListOf(NoiseHeader("Range", "bytes=$offset-$end"))
                if (offset == 0 && known != null) {
                    headers.add(NoiseHeader("If-None-Match", known))
                }
                var retryAfter = 0L
                val status = withTimeoutOrNull(20_000) {
                    val stream = session.openStreamRequest(
                        "GET", path, gadgetHeaders(headers),
                        NoiseServiceType.GADGET, max, coalesce = true,
                    )
                    try {
                        stream.halfClose()
                        val code = stream.awaitStatus()
                        fun header(key: String): String? {
                            val fields = stream.responseHeaders
                                .filter { it.key.equals(key, true) }
                            if (fields.size > 1) throw IOException("Repeated avatar header")
                            return fields.firstOrNull()?.value?.trim()
                        }
                        val tag = header("ETag")
                        if (code == 304 && offset == 0 && known != null &&
                            (tag == null || tag == known)
                        ) return@withTimeoutOrNull code
                        if (code == 202 && offset == 0) {
                            retryAfter = (header("Retry-After")?.toLongOrNull()
                                ?.takeIf { it > 0 } ?: 5).coerceIn(2, 60)
                            return@withTimeoutOrNull code
                        }
                        if (offset == 0) etag = tag
                        else if (etag != tag) throw IOException("Avatar ETag changed")
                        val range = header("Content-Range")
                        val expected = when {
                            code == 206 -> {
                                val parts = rangeHeader.matchEntire(range.orEmpty())
                                    ?.groupValues
                                    ?: throw IOException("Missing avatar range")
                                val size = parts[3].toIntOrNull()
                                    ?: throw IOException("Invalid avatar size")
                                val last = minOf(end, size - 1)
                                if (size !in (offset + 1)..max ||
                                    (total != null && total != size) ||
                                    parts[1].toIntOrNull() != offset ||
                                    parts[2].toIntOrNull() != last
                                ) throw IOException("Inconsistent avatar range")
                                total = size
                                last - offset + 1
                            }
                            code == 200 && offset == 0 && range == null -> null
                            else -> throw IOException("Unexpected avatar status $code")
                        }
                        val length = header("Content-Length")
                        var received = 0
                        while (true) {
                            val piece = stream.readChunk() ?: break
                            if (piece.size > (expected ?: max) - received) {
                                throw IOException("Avatar too large")
                            }
                            out.write(piece)
                            received += piece.size
                        }
                        if (received == 0 ||
                            (expected != null && received != expected) ||
                            (length != null && length.toIntOrNull() != received)
                        ) throw IOException("Incomplete avatar")
                        offset += received
                        code
                    } finally {
                        stream.close()
                    }
                } ?: throw IOException("Timed out fetching avatar")
                if (status == 304) return checkNotNull(previous)
                if (status == 202) {
                    if (++retries > 3) throw IOException("Avatar still pending")
                    delay(retryAfter * 1000)
                } else if (status == 200 || offset == total) break
            }
            out.fd.sync()
        }
        return Asset(target, path, strongTag(etag))
    }

    /**
     * identity を1回読んで種類一覧と追加クリップを同期する。
     * 失敗時はキー一覧 null + キャッシュ済みクリップを返す。
     */
    suspend fun sync(
        session: LinkSession,
        baseDir: File,
        ownerKey: String,
    ): Result = mutex.withLock {
        val previous = synchronized(diskLock) { cached(baseDir, ownerKey) }
        val fallback = Result(null, previous.files.mapValues { it.value.file })
        if (ownerKey.isBlank() || !session.isOwned()) return@withLock fallback
        val staged = mutableListOf<File>()
        try {
            val (status, body) = session.request(
                "GET", IDENTITY_PATH, headers = gadgetHeaders(),
                service = NoiseServiceType.GADGET, timeoutMs = 15_000,
            )
            if (status !in 200..299) return@withLock fallback
            val root = strictObject(body.decodeToString(throwOnInvalidSequence = true))
            if (root.opt("ok") != true) return@withLock fallback
            val result = root.getJSONObject("result")
            val avatar = result.optJSONObject("avatar") ?: return@withLock fallback
            val revision = if (!result.has("updated_ms")) "" else {
                val ms = (result.opt("updated_ms") as? Number)?.toDouble()
                    ?: return@withLock fallback
                if (ms < 0 || ms >= 9007199254740992.0 ||
                    ms != ms.toLong().toDouble()
                ) return@withLock fallback
                ms.toLong().toString()
            }
            val variants = if (avatar.isNull("video_variants")) null
                else avatar.optJSONObject("video_variants")
            val keys = variants?.keys()?.asSequence()
                ?.filter { it.matches(Regex("[a-z0-9_]{1,64}")) }
                ?.sorted()?.toList() ?: emptyList()
            val files = previous.files.toMutableMap()
            if (variants != null) {
                for (kind in WANTED_KINDS) {
                    if (variants.isNull(kind)) {
                        files.remove(kind)
                        continue
                    }
                    val urls = variants.optJSONObject(kind) ?: continue
                    val path = try {
                        url(urls)
                    } catch (_: Exception) {
                        continue
                    }
                    val old = previous.files[kind]
                    val needsFetch = old == null || !old.file.isFile ||
                        old.file.length() <= 0L ||
                        revision.isEmpty() || revision != previous.revision ||
                        path != old.url
                    if (!needsFetch) continue
                    if (!session.isOwned()) return@withLock fallback
                    val dir = extraDir(baseDir).apply { mkdirs() }
                    val target = File(dir, "$kind-${UUID.randomUUID()}.mp4")
                    staged.add(target)
                    try {
                        files[kind] = download(session, path, target, old)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // 1種類の失敗で他を巻き込まない。古いキャッシュがあれば残す。
                        target.delete()
                        staged.remove(target)
                    }
                }
            }
            val updated = Cache(ownerKey, revision, files)
            synchronized(diskLock) {
                if (session.isOwned()) {
                    save(baseDir, updated)
                    val keep = files.values.map { it.file }.toSet()
                    staged.removeAll(keep)
                    previous.files.values.filter { it.file !in keep }
                        .forEach { it.file.delete() }
                }
            }
            Result(keys, files.mapValues { it.value.file })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fallback
        } finally {
            staged.forEach { it.delete() }
        }
    }
}
