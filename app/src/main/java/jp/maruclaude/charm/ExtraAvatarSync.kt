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
 * 6.9/6.10: 公式アバター動画・静止画の汎用取得。
 *
 * SDK (muse-gadget-android v0.4.0) の AvatarSync は still/idle/waking/working
 * しか取得しないため、identity 応答の video_variants に他の種類
 * (playing_music 等) が含まれていても無視されていた。6.9 では未取得の
 * 種類を決め打ちで取得し、6.10 では video_variants に含まれるキーを
 * 既知・未知を問わず安全な範囲で全部取得・キャッシュする形に汎用化した。
 * avatar 直下の image 以外の静止画系 (AOD 等) も、light/dark の URL を
 * 持つ形で含まれていれば同様に取得を試みる。
 *
 * 取得したものは種類名 -> ファイルの対応で保持し、表示への割当は
 * 後から足せるようにしておく (現行の表示割当は playing_music のみ)。
 * 失敗しても例外を外へ出さず、既存のアバター表示には影響させない。
 * キー名以外 (URL・トークン等) は診断に出さない。
 */
object ExtraAvatarSync {
    /** 取得の優先順位 (上限を超えた場合に先に取る種類)。 */
    val PRIORITY_KINDS = listOf(
        "playing_music",
        "making_something",
        "milestone_level_up",
        "taking_notes",
        "waiting_for_subagents",
        "flip",
        "idle",
        "waking",
        "working",
    )

    /** 安全な種類名: 英小文字・数字・アンダースコア・ハイフン・ドット区切り。 */
    private val SAFE_KIND = Regex("[a-z0-9][a-z0-9_-]{0,62}(\\.[a-z0-9][a-z0-9_-]{0,30})*")

    fun isSafeKind(kind: String): Boolean =
        kind.length in 1..64 && SAFE_KIND.matches(kind) && !kind.contains("..")

    data class Result(
        /** video_variants のキー一覧 (診断表示用)。取得失敗時は null。 */
        val variantKeys: List<String>?,
        /** 取得済み動画 kind -> file (SDK取得分と重なる種類も含む) */
        val clips: Map<String, File>,
        /** 静止画系のキー一覧 (診断表示用)。取得失敗時は null。 */
        val stillKeys: List<String>? = null,
        /** 取得済み静止画 kind -> file (形式は未検証、表示には使わない) */
        val stills: Map<String, File> = emptyMap(),
        /** 含まれていたが取得できなかった種類 (上限超過・形式不明・失敗) */
        val unavailable: List<String> = emptyList(),
    )

    private const val IDENTITY_PATH = "/api/gadget/identity"
    private const val AVATAR_PREFIX = "/api/gadget/identity/avatar?"
    private const val RANGE_CHUNK_BYTES = 262_144
    private const val MAX_CLIP_BYTES = 8 * 1024 * 1024
    private const val MAX_STILL_BYTES = 4 * 1024 * 1024
    private const val MAX_VIDEO_KINDS = 24
    private const val MAX_STILL_KINDS = 12
    private val mutex = Mutex()
    private val diskLock = Any()

    private data class Asset(val file: File, val url: String, val etag: String?)
    private data class Cache(
        val owner: String,
        val revision: String = "",
        val videos: Map<String, Asset> = emptyMap(),
        val stills: Map<String, Asset> = emptyMap(),
    )

    private fun extraDir(baseDir: File): File = File(baseDir, "avatar-extra")
    private fun manifestFile(baseDir: File): File = File(extraDir(baseDir), "manifest.json")

    private fun readSection(
        baseDir: File, section: JSONObject?, extension: String,
    ): Map<String, Asset> {
        if (section == null) return emptyMap()
        val files = mutableMapOf<String, Asset>()
        for (kind in section.keys()) {
            if (!isSafeKind(kind)) continue
            val row = section.optJSONObject(kind) ?: continue
            val name = runCatching { row.getString("file") }.getOrNull() ?: continue
            val prefix = kind.replace('.', '_') + "-"
            if (!name.startsWith(prefix) ||
                !name.removePrefix(prefix)
                    .matches(Regex("[a-f0-9-]{36}\\.$extension"))
            ) continue
            val file = File(extraDir(baseDir), name)
            if (!file.isFile || file.length() <= 0L) continue
            val url = runCatching { row.getString("url") }.getOrNull() ?: continue
            files[kind] = Asset(file, url, row.opt("etag") as? String)
        }
        return files
    }

    private fun cached(baseDir: File, owner: String): Cache {
        val manifest = manifestFile(baseDir)
        if (!manifest.isFile || owner.isBlank()) return Cache(owner)
        return try {
            val json = strictObject(manifest.readText())
            if (json.opt("owner_key") != owner) return Cache(owner)
            val videos = readSection(baseDir, json.optJSONObject("videos"), "mp4")
                .ifEmpty {
                    // 6.9 形式 (種類が直下に並ぶ) からの移行
                    readSection(baseDir, json, "mp4")
                        .filterKeys { it != "owner_key" && it != "revision" }
                }
            val stills = readSection(baseDir, json.optJSONObject("stills"), "bin")
            Cache(owner, json.optString("revision", ""), videos, stills)
        } catch (_: Exception) {
            Cache(owner)
        }
    }

    /** 接続前でも使えるよう、キャッシュ済みだけ読み込む。 */
    fun loadCached(baseDir: File, ownerKey: String): Result =
        synchronized(diskLock) {
            if (ownerKey.isBlank()) Result(null, emptyMap())
            else cached(baseDir, ownerKey).let {
                Result(
                    null,
                    it.videos.mapValues { e -> e.value.file },
                    null,
                    it.stills.mapValues { e -> e.value.file },
                )
            }
        }

    private fun save(baseDir: File, cache: Cache) {
        fun section(files: Map<String, Asset>): JSONObject {
            val obj = JSONObject()
            for ((kind, asset) in files) {
                obj.put(
                    kind,
                    JSONObject().put("file", asset.file.name).put("url", asset.url)
                        .put("etag", asset.etag),
                )
            }
            return obj
        }
        val manifest = JSONObject().put("owner_key", cache.owner)
            .put("revision", cache.revision)
            .put("videos", section(cache.videos))
            .put("stills", section(cache.stills))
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

    private fun hasUrl(obj: JSONObject?): Boolean =
        obj != null && runCatching { url(obj) }.isSuccess

    /**
     * avatar 直下の image / video_variants / still_renditions 以外で、
     * light/dark の URL を持つ静止画系候補を集める。
     * 直下がその形ならキー名そのまま、1段下にその形があれば「親.子」。
     */
    private fun stillCandidates(avatar: JSONObject): Map<String, JSONObject> {
        val found = linkedMapOf<String, JSONObject>()
        for (key in avatar.keys()) {
            if (key == "image" || key == "video_variants" ||
                key == "still_renditions" || !isSafeKind(key)
            ) continue
            val value = avatar.optJSONObject(key) ?: continue
            if (hasUrl(value)) {
                found[key] = value
                continue
            }
            for (sub in value.keys()) {
                if (!isSafeKind(sub)) continue
                val child = value.optJSONObject(sub) ?: continue
                if (hasUrl(child)) found["$key.$sub"] = child
            }
        }
        return found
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

    /** AvatarSync.download と同じ検証で1ファイル取得する。 */
    private suspend fun download(
        session: LinkSession, path: String, target: File, previous: Asset?,
        max: Int,
    ): Asset {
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
     * identity を1回読んで、種類一覧と全種類の取得を同期する。
     * 失敗時はキー一覧 null + キャッシュ済みを返す。
     */
    suspend fun sync(
        session: LinkSession,
        baseDir: File,
        ownerKey: String,
    ): Result = mutex.withLock {
        val previous = synchronized(diskLock) { cached(baseDir, ownerKey) }
        val fallback = Result(
            null,
            previous.videos.mapValues { it.value.file },
            null,
            previous.stills.mapValues { it.value.file },
        )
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
            val unavailable = mutableListOf<String>()

            // --- 動画: video_variants のキーを全部対象にする ---
            val variants = if (avatar.isNull("video_variants")) null
                else avatar.optJSONObject("video_variants")
            val allKeys = variants?.keys()?.asSequence()?.toList() ?: emptyList()
            val safeKeys = allKeys.filter { isSafeKind(it) && it != "still" }
            if (allKeys.size != safeKeys.size) {
                unavailable += "動画:形式外キー${allKeys.size - safeKeys.size}件"
            }
            val ordered = safeKeys.sortedWith(
                compareBy(
                    { PRIORITY_KINDS.indexOf(it).let { i -> if (i < 0) Int.MAX_VALUE else i } },
                    { it },
                )
            )
            val fetchKinds = ordered.take(MAX_VIDEO_KINDS)
            if (ordered.size > fetchKinds.size) {
                unavailable += ordered.drop(MAX_VIDEO_KINDS).map { "動画:$it(上限)" }
            }
            val videos = previous.videos.toMutableMap()
            if (variants != null) {
                // サーバーから消えた種類は掃除する (variants 自体が無い回は残す)
                videos.keys.retainAll(safeKeys.toSet())
                for (kind in fetchKinds) {
                    if (variants.isNull(kind)) {
                        videos.remove(kind)
                        continue
                    }
                    val urls = variants.optJSONObject(kind)
                    val path = urls?.let { runCatching { url(it) }.getOrNull() }
                    if (path == null) {
                        unavailable += "動画:$kind"
                        continue
                    }
                    val old = previous.videos[kind]
                    val needsFetch = old == null || !old.file.isFile ||
                        old.file.length() <= 0L ||
                        revision.isEmpty() || revision != previous.revision ||
                        path != old.url
                    if (!needsFetch) continue
                    if (!session.isOwned()) return@withLock fallback
                    val dir = extraDir(baseDir).apply { mkdirs() }
                    val target = File(
                        dir,
                        "${kind.replace('.', '_')}-${UUID.randomUUID()}.mp4",
                    )
                    staged.add(target)
                    try {
                        videos[kind] = download(session, path, target, old, MAX_CLIP_BYTES)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // 1種類の失敗で他を巻き込まない。古いキャッシュがあれば残す。
                        target.delete()
                        staged.remove(target)
                        unavailable += "動画:$kind"
                    }
                }
            }

            // --- 静止画系: image 以外の候補を全部対象にする ---
            val candidates = stillCandidates(avatar)
            val stillOrdered = candidates.keys.sortedWith(
                compareBy({ if (it.contains("aod")) 0 else 1 }, { it })
            )
            val fetchStills = stillOrdered.take(MAX_STILL_KINDS)
            if (stillOrdered.size > fetchStills.size) {
                unavailable += stillOrdered.drop(MAX_STILL_KINDS)
                    .map { "静止画:$it(上限)" }
            }
            val stills = previous.stills.toMutableMap()
            // avatar が通常形 (image あり) のときだけ、消えた静止画を掃除する
            if (avatar.optJSONObject("image") != null) {
                stills.keys.retainAll(candidates.keys)
            }
            for (kind in fetchStills) {
                val path = runCatching { url(candidates.getValue(kind)) }.getOrNull()
                if (path == null) {
                    unavailable += "静止画:$kind"
                    continue
                }
                val old = previous.stills[kind]
                val needsFetch = old == null || !old.file.isFile ||
                    old.file.length() <= 0L ||
                    revision.isEmpty() || revision != previous.revision ||
                    path != old.url
                if (!needsFetch) continue
                if (!session.isOwned()) return@withLock fallback
                val dir = extraDir(baseDir).apply { mkdirs() }
                val target = File(
                    dir,
                    "${kind.replace('.', '_')}-${UUID.randomUUID()}.bin",
                )
                staged.add(target)
                try {
                    stills[kind] = download(session, path, target, old, MAX_STILL_BYTES)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    target.delete()
                    staged.remove(target)
                    unavailable += "静止画:$kind"
                }
            }

            val updated = Cache(ownerKey, revision, videos, stills)
            synchronized(diskLock) {
                if (session.isOwned()) {
                    save(baseDir, updated)
                    val keep = (videos.values + stills.values).map { it.file }.toSet()
                    staged.removeAll(keep)
                    (previous.videos.values + previous.stills.values)
                        .filter { it.file !in keep }
                        .forEach { it.file.delete() }
                }
            }
            Result(
                safeKeys.sorted(),
                videos.mapValues { it.value.file },
                candidates.keys.sorted(),
                stills.mapValues { it.value.file },
                unavailable,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fallback
        } finally {
            staged.forEach { it.delete() }
        }
    }
}
