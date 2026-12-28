package jp.maruclaude.charm

import android.app.ActivityOptions
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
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
 * Museから呼べるコマンド (1.1 で復活)。
 * echo-muse の display.card と MediaControls を丸画面向けに移植したもの。
 * お知らせの本文はログに出さない。
 */
object CharmCommands {
    private const val ROUND_DISPLAY_ID = 2

    private val mediaDescriptions = mapOf(
        "media.play" to "再生中の音楽プレイヤーを再生/再開します。プレイヤーの起動はできません。",
        "media.pause" to "再生中の音楽プレイヤーを一時停止します。止めたいときはこれを使ってください。",
        "media.next" to "再生中の音楽プレイヤーで次の曲へ進みます。",
        "media.previous" to "再生中の音楽プレイヤーで前の曲へ戻ります。",
        "media.now_playing" to "再生中の曲名・アーティストと再生状態を返します。",
    )

    fun create(context: Context): List<Command> {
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
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val options = ActivityOptions.makeBasic()
                        .setLaunchDisplayId(ROUND_DISPLAY_ID)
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
        return listOf(displayCard) + media
    }

    /** 通知アクセス (音楽連携の許可) が有効か。 */
    fun hasMediaAccess(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(
                ComponentName(context, MediaAccessService::class.java)
            ) == true

    private fun executeMedia(context: Context, name: String): JSONObject {
        if (!hasMediaAccess(context)) {
            throw CommandFailure(
                "permission_required",
                "音楽連携には通知アクセスの許可が必要です。" +
                    "まるチャームのメイン画面「お知らせ・音楽連携」から許可してください",
            )
        }
        val manager = context.getSystemService(MediaSessionManager::class.java)
            ?: throw CommandFailure("unavailable", "media service unavailable")
        val controller = try {
            manager.getActiveSessions(
                ComponentName(context, MediaAccessService::class.java)
            ).firstOrNull()
        } catch (_: SecurityException) {
            throw CommandFailure(
                "permission_required",
                "音楽連携には通知アクセスの許可が必要です。" +
                    "まるチャームのメイン画面「お知らせ・音楽連携」から許可してください",
            )
        } ?: throw CommandFailure(
            "no_active_media_session",
            "再生中の音楽プレイヤーがありません。先にスマホで音楽を再生してください",
        )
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
