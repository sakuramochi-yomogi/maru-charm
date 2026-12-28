package jp.maruclaude.charm

import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.SavedPairing
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 同一端末サインインでデバイストークンを発行する経路。
 * android-muse-launcher (MIT) の hatch_login.py を Kotlin へ適応したもの。
 * 元の hatch-login は Apache License 2.0。連絡先とコードは保存・ログ出力しない。
 */
class SignInClient(
    private val store: GadgetStateStore,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
) {
    private val nodeId: String = store.loadOrCreateIdentity().setupNodeId
    private val waterfallId: String = UUID.randomUUID().toString()
    private var tempToken: String? = null
    private var authState: String? = null
    private var twoFactorState: String? = null
    private var methods: List<JSONObject> = emptyList()
    private var methodId: String? = null
    private var credentials: JSONObject? = null

    class SignInException(message: String) : IOException(message)

    private fun post(path: String, body: JSONObject, token: String? = null): JSONObject {
        val builder = Request.Builder()
            .url(API_BASE + path)
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", "maru-charm/0.1")
            .post(body.toString().toRequestBody(JSON))
        if (token != null) builder.header("Authorization", "Bearer $token")
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                // 応答本文には秘密情報が含まれうるため、状態コードだけを伝える
                throw SignInException("サーバーがエラーを返しました (HTTP ${response.code})")
            }
            return try {
                JSONObject(text)
            } catch (_: Exception) {
                throw SignInException("サーバーの応答を読み取れませんでした")
            }
        }
    }

    private fun body(vararg pairs: Pair<String, Any>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in pairs) obj.put(k, v)
        obj.put("device_id", nodeId)
        obj.put("waterfall_id", waterfallId)
        return obj
    }

    /** コードを送る。戻り値は flow 名(表示用、空の場合あり)。 */
    fun sendCode(contact: String): String {
        val trimmed = contact.trim()
        if (trimmed.isEmpty()) throw SignInException("メールアドレスか電話番号を入れてね")
        val start = post("/auth/start", body())
        tempToken = start.optString("access_token").ifEmpty {
            throw SignInException("サインインを開始できませんでした")
        }
        val data = post("/auth/send_otp", body("contact_point" to trimmed), tempToken)
        authState = data.optString("auth_state").ifEmpty {
            throw SignInException("コードを送れませんでした")
        }
        return data.optString("flow", "")
    }

    sealed class ConfirmResult {
        data object Paired : ConfirmResult()
        data class TwoFactor(val labels: List<String>) : ConfirmResult()
    }

    fun confirmCode(code: String): ConfirmResult {
        val state = authState ?: throw SignInException("先にコードを送ってね")
        val data = post(
            "/auth/confirm_otp",
            body("auth_state" to state, "otp_code" to code.trim()),
            tempToken,
        )
        if (data.optBoolean("two_factor_required")) {
            val arr = data.optJSONArray("two_factor_methods")
            twoFactorState = data.optString("two_factor_state").ifEmpty {
                throw SignInException("2要素認証を開始できませんでした")
            }
            methods = buildList {
                if (arr != null) for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(it) }
                }
            }
            if (methods.isEmpty()) throw SignInException("2要素認証の方法がありませんでした")
            return ConfirmResult.TwoFactor(methods.map {
                it.optString("name").ifEmpty { it.optString("method_id", "?") }
            })
        }
        capture(data)
        mintAndSave()
        return ConfirmResult.Paired
    }

    fun sendTwoFactor(index: Int) {
        val method = methods.getOrNull(index)
            ?: throw SignInException("2要素認証の方法を選んでね")
        methodId = method.optString("method_id").ifEmpty {
            throw SignInException("2要素認証の方法が不正です")
        }
        post(
            "/auth/two_factor/send_code",
            body(
                "method_id" to methodId!!,
                "two_factor_state" to (twoFactorState ?: ""),
            ),
            tempToken,
        )
    }

    fun confirmTwoFactor(code: String) {
        val data = post(
            "/auth/two_factor",
            body(
                "code" to code.trim(),
                "method_id" to (methodId ?: ""),
                "two_factor_state" to (twoFactorState ?: ""),
            ),
            tempToken,
        )
        capture(data)
        mintAndSave()
    }

    private fun capture(data: JSONObject) {
        if (data.optString("abra_access_token").isEmpty() &&
            data.optString("frl_access_token").isEmpty()
        ) {
            throw SignInException("サインイン情報を取得できませんでした")
        }
        credentials = data
    }

    private fun mintAndSave() {
        val sdkToken = store.loadSdkToken()
            ?: throw SignInException("先にSDKトークンを保存してね")
        val data = credentials ?: throw SignInException("サインインが完了していません")
        val candidates = listOf("abra_access_token", "frl_access_token")
            .map { data.optString(it) }
            .filter { it.isNotEmpty() }
        var lastError: SignInException? = null
        for (sessionToken in candidates) {
            val minted = try {
                post(
                    "/device_token/mint",
                    JSONObject()
                        .put("device_id", nodeId)
                        .put("sdk_token", sdkToken),
                    sessionToken,
                )
            } catch (e: SignInException) {
                lastError = e
                if (e.message?.contains("HTTP 401") == true) continue
                throw e
            }
            val payload = minted.optJSONObject("payload") ?: minted
            val access = payload.optString("access_token")
            val refresh = payload.optString("refresh_token")
            if (access.isEmpty() || refresh.isEmpty()) {
                throw SignInException("デバイストークンを取得できませんでした")
            }
            store.saveNewPairing(
                SavedPairing(
                    accessToken = access,
                    refreshToken = refresh,
                    tokenType = "device",
                    username = "",
                    apiUrl = "",
                    apiUrlV2 = API_BASE,
                    noiseHost = NOISE_HOST,
                    accessTokenSavedAt = System.currentTimeMillis() / 1000,
                    sdkTokenHint = GadgetStateStore.sdkTokenHint(sdkToken),
                    nodeId = nodeId,
                )
            )
            credentials = null
            tempToken = null
            authState = null
            return
        }
        throw lastError ?: SignInException("デバイストークンを取得できませんでした")
    }

    companion object {
        private const val API_BASE = "https://api.muse.ai"
        private const val NOISE_HOST = "hatch.metaaivm.com"
        private val JSON = "application/json".toMediaType()
    }
}
