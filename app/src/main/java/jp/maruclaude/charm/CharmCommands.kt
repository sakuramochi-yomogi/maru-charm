package jp.maruclaude.charm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.service.notification.NotificationListenerService
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.Parameter
import org.json.JSONObject

/**
 * 音楽連携用。Androidは有効な通知リスナーにだけメディアセッションへの
 * アクセスを許すため、空のリスナーを置く (通知の内容は読まない)。
 * echo-muse の MediaAccessService と同じ方式。
 */
class MediaAccessService : NotificationListenerService()

/**
 * スマホのライト (背面フラッシュ) の点灯/消灯/状態確認 (2.3)。
 * CameraManager.setTorchMode を使う。カメラを開かないので、通常は
 * CAMERA権限の実行時許可なしでも動く (マニフェストのCAMERAは写真質問用)。
 * カメラ使用中は CameraAccessException (CAMERA_IN_USE等) になるため、
 * 理由を平易な文言で返す。実際の点灯状態は TorchCallback で追い、
 * 他アプリやクイック設定での切替も画面表示に反映する。
 */
object TorchController {
    @Volatile private var callbackRegistered = false
    @Volatile private var torchCameraId: String? = null

    private fun manager(context: Context): CameraManager? =
        context.applicationContext.getSystemService(CameraManager::class.java)

    /** フラッシュ付きカメラのID (背面を優先)。無ければnull。 */
    private fun findTorchCameraId(context: Context): String? {
        torchCameraId?.let { return it }
        val cm = manager(context) ?: return null
        var fallback: String? = null
        for (id in cm.cameraIdList) {
            val chars = runCatching { cm.getCameraCharacteristics(id) }.getOrNull()
                ?: continue
            if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true) continue
            if (chars.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK) {
                torchCameraId = id
                return id
            }
            if (fallback == null) fallback = id
        }
        torchCameraId = fallback
        return fallback
    }

    /** 状態変化 (他アプリでの切替・カメラ使用中で使えない等) を追う。 */
    fun ensureCallback(context: Context) {
        if (callbackRegistered) return
        val cm = manager(context) ?: return
        val id = findTorchCameraId(context)
        if (id == null) {
            CharmRuntime.setTorch(null, "ライト: このスマホでは使えないみたい")
            return
        }
        callbackRegistered = true
        runCatching {
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    if (cameraId != id) return
                    CharmRuntime.setTorch(
                        enabled,
                        if (enabled) "ライト: 点いてるよ" else "ライト: 消えてるよ",
                    )
                }
                override fun onTorchModeUnavailable(cameraId: String) {
                    if (cameraId != id) return
                    CharmRuntime.setTorch(
                        null,
                        "ライト: いまは使えないよ (カメラ使用中かも)",
                    )
                }
            }, Handler(Looper.getMainLooper()))
        }.onFailure { callbackRegistered = false }
    }

    /**
     * 点灯/消灯する。成功したら状態JSONを返し、失敗したら理由付きで
     * CommandFailure を投げる (Muse側がそのまま理由を伝えられるように)。
     */
    fun setTorch(context: Context, on: Boolean): JSONObject {
        ensureCallback(context)
        val cm = manager(context)
            ?: throw CommandFailure("unavailable", "カメラサービスが使えません")
        val id = findTorchCameraId(context)
            ?: throw CommandFailure(
                "unavailable", "このスマホには使えるライト (フラッシュ) がありません")
        try {
            cm.setTorchMode(id, on)
        } catch (e: CameraAccessException) {
            val reason = when (e.reason) {
                CameraAccessException.CAMERA_IN_USE,
                CameraAccessException.MAX_CAMERAS_IN_USE ->
                    "カメラが使用中なのでライトを操作できません。" +
                        "カメラアプリや写真質問を閉じてからもう一度頼んでください"
                CameraAccessException.CAMERA_DISABLED ->
                    "カメラが無効化されているのでライトを操作できません"
                CameraAccessException.CAMERA_DISCONNECTED ->
                    "カメラとの接続が切れているのでライトを操作できません"
                else -> "ライトを操作できませんでした (理由コード ${e.reason})"
            }
            CharmRuntime.setTorch(null, "ライト: 操作できなかったよ (カメラ使用中かも)")
            throw CommandFailure("torch_unavailable", reason)
        } catch (_: SecurityException) {
            CharmRuntime.setTorch(null, "ライト: 許可が足りないみたい")
            throw CommandFailure(
                "permission_required",
                "ライトの操作にカメラの許可が必要です。" +
                    "まるチャームのメイン画面「カメラの許可」から許可してください",
            )
        } catch (_: IllegalArgumentException) {
            throw CommandFailure("unavailable", "このスマホではライトを操作できません")
        }
        CharmRuntime.setTorch(on, if (on) "ライト: 点いてるよ" else "ライト: 消えてるよ")
        return statusJson()
    }

    /** 現在の状態 (不明なら available=false 寄りの文言を付ける)。 */
    fun status(context: Context): JSONObject {
        ensureCallback(context)
        if (findTorchCameraId(context) == null) {
            throw CommandFailure(
                "unavailable", "このスマホには使えるライト (フラッシュ) がありません")
        }
        return statusJson()
    }

    private fun statusJson(): JSONObject {
        val on = CharmRuntime.torchOn
        return JSONObject()
            .put("torch", when (on) { true -> "on"; false -> "off"; null -> "unknown" })
            .put("status", CharmRuntime.torchStatus)
    }
}

/**
 * Museから呼べるコマンド (1.1 で復活)。
 * echo-muse の display.card と MediaControls を丸画面向けに移植したもの。
 * お知らせの本文はログに出さない。
 */
/**
 * まるチューブ連携 (6.6): 別アプリ「まるチューブ」の丸画面を明示Intentで開く。
 * 共有するのは宛名 (パッケージ名+画面名) と extras の項目名という約束だけ。
 * コードやデータは混ぜない (ライセンス分離)。相手が入っていない端末では
 * 入口ボタンを出さず、コマンドは失敗を返す。
 */
object TubeLink {
    const val TUBE_PACKAGE = "jp.maruclaude.marutube"
    private const val TUBE_ROUND_ACTIVITY = "jp.maruclaude.marutube.RoundActivity"

    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(TUBE_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /**
     * チューブ丸画面を開く。queryが無ければホーム、あれば検索。
     * autoplay=trueなら検索結果の1件目をすぐ再生 (mode=musicは音声のみ)。
     * @return 開けたらtrue
     */
    fun open(
        context: Context,
        query: String? = null,
        mode: String? = null,
        autoplay: Boolean = false,
    ): Boolean {
        if (!isInstalled(context)) return false
        val intent = Intent().apply {
            component = ComponentName(TUBE_PACKAGE, TUBE_ROUND_ACTIVITY)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("source", "charm")
            if (!query.isNullOrBlank()) putExtra("query", query.take(200))
            if (mode == "video" || mode == "music") putExtra("mode", mode)
            putExtra("autoplay", autoplay)
        }
        val options = RoundCharmActivity.roundLaunchOptions()
        return runCatching {
            context.startActivity(intent, options.toBundle())
            true
        }.getOrElse {
            runCatching { context.startActivity(intent); true }
                .getOrDefault(false)
        }
    }
}

object CharmCommands {
    private const val ROUND_DISPLAY_ID = 2

    private val mediaDescriptions = mapOf(
        "media.play" to "再生中の音楽プレイヤーを再生/再開します。プレイヤーの起動はできません。",
        "media.pause" to "再生中の音楽プレイヤーを一時停止します。止めたいときはこれを使ってください。",
        "media.next" to "再生中の音楽プレイヤーで次の曲へ進みます。",
        "media.previous" to "再生中の音楽プレイヤーで前の曲へ戻ります。",
        "media.now_playing" to "再生中の曲名・アーティストと再生状態を返します。",
    )

    /**
     * onHangupRequest は常駐サービス側の通話終了処理 (4.5 call.hangup)。
     * 通話中なら終了して true、通話していなければ false を返す。
     */
    fun create(
        context: Context,
        onHangupRequest: () -> Boolean = { false },
    ): List<Command> {
        val app = context.applicationContext
        val displayCard = Command(
            name = "display.card",
            description = "Libero Flipの丸画面の下部カードに短いお知らせを表示し、軽くバイブします。" +
                "調べ物や作業が終わったときの知らせやリマインダーに使ってください。" +
                "空文字を送るとお知らせを消します。",
            required = mapOf(
                "text" to Parameter(
                    JsonType.STRING,
                    "丸画面に表示する短いお知らせ (200文字まで)。空文字で消去。",
                ),
            ),
            handler = { args ->
                val text = sanitize(args.optString("text")).trim().take(200)
                CharmRuntime.setNotice(text)
                if (text.isNotEmpty()) {
                    vibrate(app, 150)
                    // 丸画面が開いていなくても見えるよう丸画面を起こす。
                    // ロック中は指紋認証の後ろに回ることがあるが、バイブで気付ける。
                    val intent = Intent(app, RoundCharmActivity::class.java)
                        .putExtra(RoundCharmActivity.EXTRA_ROUTE, "command/display.card")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    // 5.7: 466x466 bounds + 全画面モードも明示する
                    val options = RoundCharmActivity.roundLaunchOptions()
                    runCatching { app.startActivity(intent, options.toBundle()) }
                        .onFailure { runCatching { app.startActivity(intent) } }
                }
                JSONObject().put("shown", text.isNotEmpty()).put("display", "round")
            },
        )
        val media = mediaDescriptions.map { (name, description) ->
            Command(name = name, description = description) { _ ->
                executeMedia(app, name)
            }
        }
        // 繰り返し再生 (6.7)。「繰り返して」で1曲リピート。
        val mediaRepeat = Command(
            name = "media.repeat",
            description = "再生中の音楽プレイヤーの繰り返し再生を設定します。" +
                "「繰り返して」「この曲を繰り返して」と言われたら mode=one、" +
                "「全部繰り返して」「全曲リピート」と言われたら mode=all、" +
                "「繰り返しやめて」「リピート止めて」と言われたら mode=off " +
                "を使ってください。modeを省略すると one (1曲繰り返し) です。" +
                "再生中のプレイヤーが無い場合や、プレイヤーが繰り返しに" +
                "対応していない場合は失敗します。プレイヤーの起動はできません。",
            optional = mapOf(
                "mode" to Parameter(
                    JsonType.STRING,
                    "\"one\" (1曲繰り返し) か \"all\" (全曲繰り返し) か " +
                        "\"off\" (繰り返しなし)。省略時は one",
                ),
            ),
            handler = { args ->
                executeMediaRepeat(app, args.optString("mode"))
            },
        )
        // スマホのライト (2.3)。「ライト付けて」と言われたら torch.on。
        val torch = listOf(
            Command(
                name = "torch.on",
                description = "スマホのライト (背面フラッシュ/懐中電灯) を点けます。" +
                    "「ライト付けて」「懐中電灯を点けて」と頼まれたら使ってください。" +
                    "カメラ使用中は失敗することがあります。",
            ) { _ -> TorchController.setTorch(app, true) },
            Command(
                name = "torch.off",
                description = "スマホのライト (背面フラッシュ/懐中電灯) を消します。" +
                    "「ライト消して」と頼まれたら使ってください。",
            ) { _ -> TorchController.setTorch(app, false) },
            Command(
                name = "torch.status",
                description = "スマホのライトが点いているか消えているかを返します。",
            ) { _ -> TorchController.status(app) },
        )
        // ローカル保存カメラ (3.3)。オンラインで「カメラ起動」
        // 「シャッター」と言われたら、丸画面プレビューを開いて撮影し、
        // 端末のギャラリーへ保存する。写真は Muse へ送らない。
        val camera = listOf(
            Command(
                name = "camera.open",
                description = "カメラプレビューを開きます (L字スタンド表示中は" +
                    "メイン画面の上半分、それ以外は丸画面)。" +
                    "「カメラ起動」「カメラ開いて」と頼まれたら使ってください。" +
                    "撮影は camera.shutter で、写真は端末のギャラリー" +
                    " (Pictures/まるチャーム) にローカル保存され、Museへは送られません。",
            ) { _ -> requestLocalCamera(app, "open") },
            Command(
                name = "camera.shutter",
                description = "カメラで撮影して端末のギャラリー" +
                    " (Pictures/まるチャーム) へローカル保存します。" +
                    "「シャッター」「写真撮って」と頼まれたら使ってください。" +
                    "プレビューが開いていなければ開いてから撮ります。" +
                    "写真は Muse へ送られません。",
            ) { _ -> requestLocalCamera(app, "shutter") },
        )
        // 通話終了 (4.5)。通話中に「会話終了」「おしまい」と
        // 言われたら、Muse側からこのコマンドで切れるようにする。
        // 端末側でも字幕購読の自分の発話から同じ言葉を拾って切る
        // (CallController) ので、二重に来ても問題ない。
        val call = listOf(
            Command(
                name = "call.hangup",
                description = "いまの音声/動画通話を終了します。" +
                    "通話中に「会話終了」「通話終了」「おしまい」と" +
                    "言われたら、長い返答をせずすぐに使ってください。",
            ) { _ ->
                val ended = onHangupRequest()
                JSONObject().put("call", if (ended) "ended" else "not_in_call")
            },
        )
        // L字オセロの盤面 (6.0)。子供と遊ぶとき盤面を理解できるよう、
        // 石配置・石数・直近手・合法手を返す。
        val game = listOf(
            Command(
                name = "game.state",
                description = "L字モード下半分のオセロの最新盤面を返します (要約・石配置・石数・手番・直近手・合法手。子供=白、ミューズ=黒の弱めCPU)。オセロ・盤面・石数・手番について答える前には推測せず、必ずその都度これを呼んでください。子供が打つたび盤面は変わります。",
            ) { _ ->
                JSONObject()
                    .put("playing", CharmRuntime.othelloPlaying)
                    .put("summary", CharmRuntime.othelloSummary)
                    .put("updated_at_ms", CharmRuntime.othelloUpdatedAtMs)
                    .put("state", CharmRuntime.othelloState)
            },
        )
        // まるチューブ連携 (6.6)。「〇〇の曲かけて」「〇〇見せて」で
        // 別アプリ「まるチューブ」の丸画面を開いて再生/検索する。
        val tubeParams = mapOf(
            "query" to Parameter(
                JsonType.STRING,
                "検索ワード (曲名・アーティスト名・動画の題名など、200文字まで)",
            ),
        )
        val tubeModeParam = mapOf(
            "mode" to Parameter(
                JsonType.STRING,
                "\"music\" (曲・音声のみ) か \"video\" (動画)。省略時は文脈で判断して指定してください",
            ),
        )
        fun tubeCommand(
            name: String,
            description: String,
            autoplay: Boolean,
        ) = Command(
            name = name,
            description = description,
            required = tubeParams,
            optional = tubeModeParam,
            handler = { args ->
                val query = sanitize(args.optString("query")).trim().take(200)
                if (query.isEmpty()) {
                    throw CommandFailure("invalid", "検索ワードが空です")
                }
                val mode = args.optString("mode")
                    .takeIf { it == "video" || it == "music" }
                if (!TubeLink.isInstalled(app)) {
                    throw CommandFailure(
                        "unavailable",
                        "まるチューブがこの端末に入っていません",
                    )
                }
                val opened = TubeLink.open(app, query, mode, autoplay)
                if (!opened) {
                    throw CommandFailure(
                        "unavailable", "まるチューブを開けませんでした")
                }
                JSONObject()
                    .put("opened", true)
                    .put("query", query)
                    .put("mode", mode ?: "video")
                    .put("autoplay", autoplay)
            },
        )
        val tube = listOf(
            tubeCommand(
                name = "tube.play",
                description = "まるチューブ (丸画面の動画・音楽プレイヤー) で" +
                    "検索して1件目をすぐ再生します。" +
                    "「〇〇の曲かけて」「〇〇流して」「〇〇の動画見せて」と" +
                    "頼まれたら使ってください。曲なら mode=\"music\" " +
                    "(音声のみ再生)、動画なら mode=\"video\" を指定します。" +
                    "かけたら、短く一言だけ返事して call.hangup で通話を" +
                    "終えてください (曲と会話の音が重ならないように)。",
                autoplay = true,
            ),
            tubeCommand(
                name = "tube.search",
                description = "まるチューブ (丸画面の動画・音楽プレイヤー) で" +
                    "検索して候補一覧を表示します (再生はしません)。" +
                    "「〇〇の動画ある？」のように候補を見せたいときや、" +
                    "どれを再生するか選んでもらいたいときに使ってください。" +
                    "曲の候補なら mode=\"music\"、動画なら mode=\"video\"。" +
                    "表示したら短く一言だけ返事して call.hangup で通話を" +
                    "終えてください。",
                autoplay = false,
            ),
        )
        TorchController.ensureCallback(app)
        return listOf(displayCard) + media + mediaRepeat + torch + camera + call + game + tube
    }

    /**
     * ローカルカメラ依頼を置く (3.3、4.5で宛先振り分け)。
     * L字スタンド表示中はメイン画面の LStandAvatarView が受け取るので
     * 丸画面 (displayId=2) は起動しない。それ以外は丸画面を起こす。
     * 丸画面が裏・ロック中でも開けるよう、素の startActivity だけでなく
     * Hey Muse と同じフルスクリーン通知経路も併用する (4.5、Gemini指摘。
     * Android 15 のバックグラウンド起動制限対策)。
     * ただし丸画面が既に前面のときはどちらも投げない (4.7)。投げると
     * 前面の RoundCharmActivity に onPause が一瞬走り、開いた直後の
     * カメラを onPause 側が閉じてしまうため (閉じた状態で音声カメラが
     * 起動しない原因)。前面なら依頼を置くだけで画面側が受け取る。
     */
    private fun requestLocalCamera(context: Context, action: String): JSONObject {
        if (!CharmRuntime.localVoiceEnabled(context)) {
            throw CommandFailure(
                "disabled",
                "ローカル音声コマンドがOFFになっています。" +
                    "まるチャームのメイン画面でONにしてください",
            )
        }
        val forLStand = CharmRuntime.isLStandShowing()
        CharmRuntime.requestLocalCamera(action)
        CharmRuntime.setLocalStatus(
            if (action == "shutter") {
                "ローカル音声: 撮影して端末に保存するよ"
            } else {
                "ローカル音声: カメラを開くよ"
            })
        val roundFront = !forLStand && CharmRuntime.roundResumed
        CharmRuntime.setLocalDiag(
            "コマンド=camera.$action / 結果=" + when {
                forLStand -> "L字画面へ依頼"
                roundFront -> "丸画面へ依頼 (前面のため起動通知なし)"
                else -> "丸画面へ依頼"
            })
        if (!forLStand && !CharmRuntime.roundResumed) {
            showRoundScreenForCamera(context, action)
        }
        // 5.5: 閉じた状態で起動しない対策。丸画面が前面のはずでも
        // 依頼が受け取られていない (前面判定が古い/ロック画面の裏/
        // バックグラウンド起動制限で弾かれた) 場合は、少し待って
        // フルスクリーン通知+直接起動をもう一度投げる。依頼が残って
        // いる間はカメラはまだ開いていないので、onPause で開いた
        // 直後のカメラを閉じてしまう心配はない。
        if (!forLStand) {
            val appContext = context.applicationContext
            val handler = Handler(Looper.getMainLooper())
            for (delayMs in longArrayOf(1_200L, 3_500L)) {
                handler.postDelayed({
                    if (CharmRuntime.hasPendingLocalCamera() &&
                        !CharmRuntime.isLStandShowing()) {
                        CharmRuntime.noteWakeEvent(
                            "音声カメラ依頼が未受取なので丸画面を起こし直す")
                        showRoundScreenForCamera(appContext, action)
                    }
                }, delayMs)
            }
        }
        return JSONObject()
            .put("camera", action)
            .put("display", if (forLStand) "lstand" else "round")
            .put("saveTo", "Pictures/まるチャーム")
            .put("sentToMuse", false)
    }

    /** 5.7: カメラ起動の試行回数 (通知/PendingIntentを毎回新しくするため)。 */
    @Volatile private var cameraLaunchSeq: Int = 0

    /** 丸画面をフルスクリーン通知+直接起動の両経路で起こす (4.5)。 */
    private fun showRoundScreenForCamera(context: Context, action: String) {
        // 5.6: 未許可だと閉じた消灯・ロック状態から前面に出られない
        if (!CharmRuntime.canUseFullScreenIntent(context)) {
            CharmRuntime.noteWakeEvent(
                "フルスクリーン通知が未許可だよ。閉じた状態では" +
                    "カメラ画面が出られないかも (メイン画面で許可してね)")
        }
        val seq = ++cameraLaunchSeq
        val intent = Intent(context, RoundCharmActivity::class.java).apply {
            // 5.7: 試行ごとにIntentを別物にする (同じPendingIntent/
            // 同じ通知IDの再通知だとフルスクリーン通知が再発火
            // しないことがあるため)
            data = Uri.parse("maru-charm://round/camera/$seq")
            putExtra(RoundCharmActivity.EXTRA_ROUTE, "command/camera.$action")
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            )
        }
        // 5.7: displayId=2 だけでなく 466x466 bounds + 全画面
        // モードも明示する (メイン画面ボタンと同じ経路)
        val options = runCatching {
            RoundCharmActivity.roundLaunchOptions().toBundle()
        }.getOrNull()
        CharmRuntime.setRoundLaunchDiag(
            "カメラ起動を投げた (camera.$action #$seq) / " +
                CharmRuntime.pendingLocalCameraDiag())
        // フルスクリーン通知 (ロック画面表示の正式な経路)。
        // RoundCharmActivity は showWhenLocked / turnScreenOn 付き。
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CAMERA_CHANNEL, "カメラ起動",
                    NotificationManager.IMPORTANCE_HIGH)
            )
            // 5.7: 前の通知が残っていると再発火しないことがある
            manager.cancel(CAMERA_NOTIFICATION_ID)
            val fullScreen = PendingIntent.getActivity(
                context, 2000 + seq, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                options,
            )
            val notification = Notification.Builder(context, CAMERA_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("まるチャーム")
                .setContentText(
                    if (action == "shutter") "写真を撮るよ" else "カメラを開くよ")
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setFullScreenIntent(fullScreen, true)
                .setAutoCancel(true)
                .build()
            manager.notify(CAMERA_NOTIFICATION_ID, notification)
            CharmRuntime.noteWakeEvent("カメラのフルスクリーン通知を出した")
        }.onFailure {
            CharmRuntime.noteWakeEvent(
                "カメラのフルスクリーン通知に失敗 (${it.javaClass.simpleName})")
        }
        // 直接起動も試みる (丸画面表示中・許可がある端末ではこちらが速い)
        runCatching { context.startActivity(intent, options) }
            .onFailure {
                CharmRuntime.noteWakeEvent(
                    "カメラの直接起動は止められた (${it.javaClass.simpleName})")
                runCatching { context.startActivity(intent) }
            }
    }

    private const val CAMERA_CHANNEL = "camera-open"
    private const val CAMERA_NOTIFICATION_ID = 4206

    @Volatile private var musicPlayingCacheAtMs = 0L
    @Volatile private var musicPlayingCache = false

    /**
     * 6.9: どこかのプレイヤーで音楽が再生中か (playing_music 表示用)。
     * 通知アクセスが無い場合は false。丸画面の1秒見張りから呼ばれるため
     * 2秒キャッシュする。自アプリのセッションは数えない。
     */
    fun isMusicPlaying(context: Context): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - musicPlayingCacheAtMs < 2_000) return musicPlayingCache
        musicPlayingCacheAtMs = now
        musicPlayingCache = runCatching {
            if (!hasMediaAccess(context)) return@runCatching false
            val manager = context.getSystemService(MediaSessionManager::class.java)
                ?: return@runCatching false
            manager.getActiveSessions(
                ComponentName(context, MediaAccessService::class.java)
            ).any { c ->
                c.packageName != context.packageName &&
                    (c.playbackState?.state == PlaybackState.STATE_PLAYING ||
                        c.playbackState?.state == PlaybackState.STATE_BUFFERING)
            }
        }.getOrDefault(false)
        return musicPlayingCache
    }

    /** 通知アクセス (音楽連携の許可) が有効か。 */
    fun hasMediaAccess(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(
                ComponentName(context, MediaAccessService::class.java)
            ) == true

    /**
     * 操作対象のメディアセッションを選ぶ。既存の media.* は従来通り
     * 先頭のセッション。media.repeat だけは、繰り返しの頼まれ方が
     * まるチューブ再生の文脈であることが多いため、再生中 (または
     * 読み込み中) のまるチューブのセッションを優先し、無ければ
     * 再生中のセッション、それも無ければまるチューブ、最後に先頭。
     */
    private fun activeMediaController(
        context: Context,
        preferTube: Boolean,
    ): android.media.session.MediaController {
        if (!hasMediaAccess(context)) {
            throw CommandFailure(
                "permission_required",
                "音楽連携には通知アクセスの許可が必要です。" +
                    "まるチャームのメイン画面「お知らせ・音楽連携」から許可してください",
            )
        }
        val manager = context.getSystemService(MediaSessionManager::class.java)
            ?: throw CommandFailure("unavailable", "media service unavailable")
        val sessions = try {
            manager.getActiveSessions(
                ComponentName(context, MediaAccessService::class.java)
            )
        } catch (_: SecurityException) {
            throw CommandFailure(
                "permission_required",
                "音楽連携には通知アクセスの許可が必要です。" +
                    "まるチャームのメイン画面「お知らせ・音楽連携」から許可してください",
            )
        }
        if (sessions.isEmpty()) {
            throw CommandFailure(
                "no_active_media_session",
                "再生中の音楽プレイヤーがありません。先にスマホで音楽を再生してください",
            )
        }
        if (!preferTube) return sessions.first()
        fun playing(c: android.media.session.MediaController): Boolean =
            c.playbackState?.state == PlaybackState.STATE_PLAYING ||
                c.playbackState?.state == PlaybackState.STATE_BUFFERING
        return sessions.firstOrNull {
            it.packageName == TubeLink.TUBE_PACKAGE && playing(it)
        } ?: sessions.firstOrNull { playing(it) }
            ?: sessions.firstOrNull { it.packageName == TubeLink.TUBE_PACKAGE }
            ?: sessions.first()
    }

    /**
     * 繰り返し再生 (6.7)。mode 省略時は one。
     * framework の MediaController には setRepeatMode が無いため、
     * カスタムアクションで送る。まるチューブは専用アクション
     * (extras の repeat_mode = "off"|"all"|"one") を PlaybackState の
     * カスタムアクションとして公開しているのでそれを使い、それ以外の
     * プレイヤーは互換ライブラリ方式 (ACTION_SET_REPEAT_MODE の
     * アクションbit + 互換カスタムアクション、値は NONE=0/ONE=1/ALL=2)
     * で送る。どちらにも対応していないプレイヤーは失敗を返す。
     */
    private fun executeMediaRepeat(context: Context, modeRaw: String): JSONObject {
        val mode = modeRaw.trim().lowercase().ifEmpty { "one" }
        // 互換ライブラリ PlaybackStateCompat の REPEAT_MODE_* 値
        val repeatMode = when (mode) {
            "one" -> 1
            "all" -> 2
            "off" -> 0
            else -> throw CommandFailure(
                "invalid",
                "mode は one / all / off のどれかで指定してください",
            )
        }
        val controller = activeMediaController(context, preferTube = true)
        val state = controller.playbackState
            ?: throw CommandFailure(
                "unavailable", "プレイヤーの再生状態が分かりません")
        val customActions = state.customActions.map { it.action }
        val extras = Bundle().apply {
            putString("repeat_mode", mode)
            putInt("android.support.v4.media.session.action.ARGUMENT_REPEAT_MODE",
                repeatMode)
            putInt("android.support.v4.media.session.ARGUMENT_REPEAT_MODE",
                repeatMode)
        }
        val tubeAction = "jp.maruclaude.marutube.action.SET_REPEAT_MODE"
        val compatAction = "android.support.v4.media.session.action.SET_REPEAT_MODE"
        when {
            tubeAction in customActions ->
                controller.transportControls.sendCustomAction(tubeAction, extras)
            // 互換ライブラリ PlaybackStateCompat.ACTION_SET_REPEAT_MODE = 1<<18
            state.actions and (1L shl 18) != 0L || compatAction in customActions ->
                controller.transportControls.sendCustomAction(compatAction, extras)
            else -> throw CommandFailure(
                "unsupported",
                "いまのプレイヤーは繰り返し再生の操作に対応していません",
            )
        }
        return JSONObject()
            .put("package", controller.packageName)
            .put("repeat", mode)
            .put("result", "sent")
    }

    private fun executeMedia(context: Context, name: String): JSONObject {
        val controller = activeMediaController(context, preferTube = false)
        val state = controller.playbackState
        val payload = JSONObject().put("package", controller.packageName)
        if (name == "media.now_playing") {
            val metadata = controller.metadata
            val status = when (state?.state) {
                PlaybackState.STATE_PLAYING -> "playing"
                PlaybackState.STATE_PAUSED -> "paused"
                PlaybackState.STATE_STOPPED -> "stopped"
                PlaybackState.STATE_BUFFERING -> "buffering"
                PlaybackState.STATE_ERROR -> "error"
                else -> "unknown"
            }
            return payload.put("state", status)
                .put("title", metadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
                .put("artist", metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST))
        }
        if (state == null) throw CommandFailure("unavailable", "playback state unavailable")
        if ((name == "media.play" && state.state == PlaybackState.STATE_PLAYING) ||
            (name == "media.pause" && state.state == PlaybackState.STATE_PAUSED)
        ) return payload.put("result", "already in requested state")
        val action = when (name) {
            "media.play" -> PlaybackState.ACTION_PLAY
            "media.pause" -> PlaybackState.ACTION_PAUSE
            "media.next" -> PlaybackState.ACTION_SKIP_TO_NEXT
            "media.previous" -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
            else -> throw CommandFailure("unsupported", "unknown media command")
        }
        if (state.actions and action == 0L) {
            throw CommandFailure("unsupported", "player does not support $name")
        }
        val controls = controller.transportControls
        when (action) {
            PlaybackState.ACTION_PLAY -> controls.play()
            PlaybackState.ACTION_PAUSE -> controls.pause()
            PlaybackState.ACTION_SKIP_TO_NEXT -> controls.skipToNext()
            PlaybackState.ACTION_SKIP_TO_PREVIOUS -> controls.skipToPrevious()
        }
        return payload.put("result", "sent")
    }

    private fun vibrate(context: Context, durationMs: Long) {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(
                VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        }
    }

    /** 制御文字を除く (echo-muse の sanitizeDisplayText と同じ)。 */
    private fun sanitize(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
        }
    }
}
