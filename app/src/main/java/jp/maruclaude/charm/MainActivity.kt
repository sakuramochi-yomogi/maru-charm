package jp.maruclaude.charm

import android.Manifest
import android.app.Activity
import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.app.NotificationManager
import android.graphics.Color
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import jp.nuits.muse.protocol.GadgetStateStore
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var store: GadgetStateStore
    private var signIn: SignInClient? = null
    private lateinit var statusView: TextView
    private lateinit var avatarView: TextView
    private var torchView: TextView? = null
    private var wakeView: TextView? = null
    private var wakeTestView: TextView? = null
    private var localView: TextView? = null
    private var lStandLabel: TextView? = null
    private var normalScroll: ScrollView? = null
    private var lStandRoot: View? = null
    private var lStandAvatarView: LStandAvatarView? = null
    private var lStandBuildError: String? = null
    private var lCallButton: Button? = null
    private var lTorchButton: Button? = null
    private var lCameraButton: Button? = null
    private var lShutterButton: Button? = null
    private var lStandStatusLabel: TextView? = null
    // 6.5: ブロック崩し/ジャンケンの遅延処理を、画面を離れたときに
    // 必ず止められるようフィールドに持つ (裏で60fps回り続ける・
    // 切替先のステータスを上書きする問題の対策)。
    private var breakoutView: BreakoutView? = null
    private var cancelJanken: (() -> Unit)? = null
    // 3.9 L字スタンド: 開閉角度はメイン画面が前面の間だけ監視する
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mainResumed = false
    private var hingeSensorManager: SensorManager? = null
    private var hingeRegistered = false
    private var currentHingeAngle: Float? = null
    private var lStandActive = false
    private var lStandCandidateSinceMs = 0L
    private var lStandSuppressed = false
    private var lStandManualHold = false
    private var refreshBatteryLabel: (() -> Unit)? = null
    private lateinit var twoFactorBox: LinearLayout
    private var twoFactorMode = false

    private val runtimeListener: () -> Unit = {
        runOnUiThread {
            if (::statusView.isInitialized) statusView.text = "状態: ${CharmRuntime.status}"
            if (::avatarView.isInitialized) avatarView.text = CharmRuntime.avatarStatus
            torchView?.text = CharmRuntime.torchStatus
            wakeView?.text = CharmRuntime.wakeStatus
            wakeTestView?.text = wakeTestText()
            localView?.text = CharmRuntime.localStatus
            refreshLStandLabels()
            if (lStandActive) lStandAvatarView?.refresh()
        }
    }

    /** 4.8 テスト表示 (5.2で方式別): 反応するか目で分かるように。 */
    private fun wakeTestText(): String {
        if (CharmRuntime.wakeMethod(this) == 0) {
            return "テスト表示: ${if (CharmRuntime.wakeListening) "聞き取り中" else "停止中"}" +
                " / 方式=日本語(Vosk)" +
                "\n音源=${CharmRuntime.wakeSourceName}" +
                " 入力ピーク直近10秒=${CharmRuntime.wakeInputPeak}" +
                " 最大=${CharmRuntime.wakeInputPeakMax}" +
                " 検出=${CharmRuntime.wakeDetectCount}回" +
                "\n直近の認識: ${CharmRuntime.wakeLastHeard.ifEmpty { "まだないよ" }}" +
                "\n「ねえミューズ」と言ってみてね"
        }
        val cutoff = CharmRuntime.wakeCutoff(this)
        val peak = CharmRuntime.wakePeakScore
        // 5.0: 境目と比較されるのは直近5回平均。バーも平均で出す。
        val mean = CharmRuntime.wakeMeanScore
        val ratio = if (cutoff > 0f) (mean / cutoff).coerceIn(0f, 1f) else 0f
        val filled = (ratio * 10).toInt()
        val bar = "█".repeat(filled) + "░".repeat(10 - filled)
        return "テスト表示: ${if (CharmRuntime.wakeListening) "聞き取り中" else "停止中"}" +
            " / 感度=${CharmRuntime.wakeSensitivityLabel(this)}" +
            "\nスコア 直近=${"%.2f".format(CharmRuntime.wakeLastScore)}" +
            " ピーク=${"%.2f".format(peak)} 平均5回=${"%.2f".format(mean)}" +
            " 境目=${"%.2f".format(cutoff)}" +
            "\n平均/境目 [$bar]" +
            "\n音源=${CharmRuntime.wakeSourceName}" +
            " 入力ピーク直近10秒=${CharmRuntime.wakeInputPeak}" +
            " 最大=${CharmRuntime.wakeInputPeakMax}" +
            " 増幅=${"%.1f".format(CharmRuntime.wakeGain)}倍" +
            " 検出=${CharmRuntime.wakeDetectCount}回" +
            "\n「Hey Muse」と言って平均が境目を超えるか見てね"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // まるランチャー等から丸画面(displayId=2)で起動されたら丸画面へ転送
        if (display?.displayId == 2) {
            startActivity(Intent(this, RoundCharmActivity::class.java).apply {
                putExtra(RoundCharmActivity.EXTRA_ROUTE, "launcher/display2-transfer")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }, RoundCharmActivity.roundLaunchOptions().toBundle())
            finish()
            return
        }
        store = CharmRuntime.store(this)
        CharmRuntime.loadCachedAvatar(this)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        // 6.1: Astryxの考え方 (カード/ボタン/余白) をネイティブへ翻訳。
        // 説明の羅列をやめ、見出しはカード、長い説明はタップで開く。
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 160)
            setBackgroundColor(Color.rgb(247, 243, 236))
        }
        fun label(text: String, size: Float = 16f) = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(Color.rgb(43, 38, 32))
            when {
                size >= 22f -> setPadding(8, 16, 8, 4)
                size >= 18f -> {
                    // セクション見出し = カードの頭
                    setPadding(36, 28, 36, 12)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = 36f
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { setMargins(0, 36, 0, 12) }
                }
                text.length > 90 && !text.startsWith("テスト表示") -> {
                    // 長い説明は畳んでおき、タップで開く
                    setPadding(36, 8, 36, 8)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setOnClickListener {
                        maxLines = if (maxLines == 2) Int.MAX_VALUE else 2
                    }
                }
                else -> setPadding(36, 12, 36, 8)
            }
        }
        fun field(hint: String, password: Boolean = false) = EditText(this).apply {
            this.hint = hint
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        fun button(text: String, action: () -> Unit) = Button(this).apply {
            this.text = text
            textSize = 16f
            minHeight = 132
            setTextColor(Color.rgb(43, 38, 32))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(232, 240, 220))
                cornerRadius = 999f
                setStroke(2, Color.rgb(150, 170, 130))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(12, 10, 12, 10) }
            setOnClickListener { action() }
        }

        root.addView(label("まるチャーム ${CharmRuntime.appVersion(this)}", 24f))
        root.addView(label(
            "丸画面とL字で、ミューズと話したり遊んだりできるよ。説明はタップで開くよ。",
            14f,
        ))
        statusView = label("状態: ${CharmRuntime.status}", 16f)
        root.addView(statusView)
        avatarView = label(CharmRuntime.avatarStatus, 14f)
        root.addView(avatarView)

        root.addView(button("● 丸画面を開く（タップで通話）") {
            CharmRuntime.ensureConnected(this, force = true)
            val options = RoundCharmActivity.roundLaunchOptions()
            startActivity(Intent(this, RoundCharmActivity::class.java).apply {
                putExtra(RoundCharmActivity.EXTRA_ROUTE, "main-button")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }, options.toBundle())
            Toast.makeText(this, "本体を閉じて指紋認証してね", Toast.LENGTH_LONG).show()
        })

        root.addView(label("0. マイクの許可（音声通話用）", 18f))
        val micLabel = label("", 14f)
        fun refreshMic() {
            micLabel.text = if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) "マイク: 許可済みだよ。丸画面をタップすると通話が始まるよ"
            else "マイク: まだ許可されてないよ。下のボタンで許可してね"
        }
        refreshMic()
        root.addView(micLabel)
        root.addView(button("マイクを許可する") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
        })

        root.addView(label("0-2. カメラの許可（見せながら質問用）", 18f))
        val cameraLabel = label("", 14f)
        fun refreshCamera() {
            cameraLabel.text = if (checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) "カメラ: 許可済みだよ。丸画面で音量下を長押しするとプレビューが出るよ。プレビュー中は音量下短押しで撮影だよ"
            else "カメラ: まだ許可されてないよ。下のボタンで許可してね"
        }
        refreshCamera()
        root.addView(cameraLabel)
        root.addView(button("カメラを許可する") {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 3)
        })

        root.addView(label("通話モード", 18f))
        val modeLabel = label("", 14f)
        fun refreshMode() {
            modeLabel.text = if (CharmRuntime.videoModeEnabled(this))
                "いま: 動画通話（アバターが声に合わせて動くよ。字幕は出ないよ）"
            else
                "いま: 音声通話（字幕が出るよ。実機で確認済み）"
        }
        refreshMode()
        root.addView(modeLabel)
        root.addView(button("音声 / 動画を切り替える") {
            CharmRuntime.setVideoMode(this, !CharmRuntime.videoModeEnabled(this))
            refreshMode()
            toast(if (CharmRuntime.videoModeEnabled(this))
                "動画通話にしたよ。丸画面をタップして話しかけてね"
            else "音声通話にしたよ")
        })

        root.addView(label("動画の表示倍率", 18f))
        val zoomLabel = label("", 14f)
        fun refreshZoom() {
            zoomLabel.text = "いま: ${CharmRuntime.liveZoomLabel(this)}" +
                "（全体=引きで全部収まる / 小=全体が収まる / 中=おすすめ / 大=アップで端が切れる）"
        }
        refreshZoom()
        root.addView(zoomLabel)
        root.addView(button("表示倍率を切り替える（全体 → 小 → 中 → 大）") {
            // 4.7: 全体(0.60)を追加して4段階。保存値は既存の意味を
            // 変えないよう 全体=3 のため、順序は明示的に回す
            val next = when (CharmRuntime.liveZoomLevel(this)) {
                3 -> 0; 0 -> 1; 1 -> 2; else -> 3
            }
            CharmRuntime.setLiveZoomLevel(this, next)
            refreshZoom()
            toast("表示倍率を「${CharmRuntime.liveZoomLabel(this)}」にしたよ")
        })

        root.addView(label("通話の割り込み方", 18f))
        val duplexLabel = label("", 14f)
        fun refreshDuplex() {
            duplexLabel.text = if (CharmRuntime.halfDuplexEnabled(this))
                "いま: 半二重（おすすめ。相手が話す間はこちらの声を止めるよ）"
            else
                "いま: 全二重（試し用。自然に割り込めるけど、声が回るかも）"
        }
        refreshDuplex()
        root.addView(duplexLabel)
        root.addView(button("半二重 / 全二重を切り替える") {
            CharmRuntime.setHalfDuplex(this, !CharmRuntime.halfDuplexEnabled(this))
            refreshDuplex()
            toast(if (CharmRuntime.halfDuplexEnabled(this))
                "半二重にしたよ" else "全二重にしたよ。次の通話から効くよ")
        })

        root.addView(label("写真返信の読み上げ", 18f))
        val ttsLabel = label("", 14f)
        fun refreshTts() {
            ttsLabel.text = if (CharmRuntime.photoReplyTtsEnabled(this))
                "いま: ON（写真の返信を声でも読むよ。タップでそのまま続けて話せるよ）"
            else
                "いま: OFF（写真の返信は文字だけだよ）"
        }
        refreshTts()
        root.addView(ttsLabel)
        root.addView(button("読み上げ ON / OFF を切り替える") {
            CharmRuntime.setPhotoReplyTts(this, !CharmRuntime.photoReplyTtsEnabled(this))
            refreshTts()
        })

        root.addView(label("お知らせ・音楽連携", 18f))
        root.addView(
            label(
                "Museが調べ物を終えたときなど、丸画面に短いお知らせを出せるようになったよ" +
                    " (display.card)。音楽の再生/停止/次の曲も頼めるけど、そちらは通知アクセスの" +
                    "許可がいるよ。通知の内容は読まないよ。",
                14f,
            )
        )
        val mediaLabel = label("", 14f)
        fun refreshMedia() {
            mediaLabel.text = if (CharmCommands.hasMediaAccess(this))
                "音楽連携: 許可済みだよ。音楽を再生中に「次の曲にして」と頼んでみてね"
            else
                "音楽連携: まだ許可されてないよ。下のボタンで「まるチャーム 音楽連携」を許可してね"
        }
        refreshMedia()
        root.addView(mediaLabel)
        root.addView(button("通知アクセスを許可する（音楽連携用）") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            toast("「まるチャーム 音楽連携」を許可して、戻ってきてね")
        })
        root.addView(button("お知らせをテスト表示") {
            CharmRuntime.setNotice("テストだよ。調べ物が終わったら、こんな感じで丸画面にお知らせが出るよ")
            CharmRuntime.ensureConnected(this, force = true)
            startActivity(Intent(this, RoundCharmActivity::class.java).apply {
                putExtra(RoundCharmActivity.EXTRA_ROUTE, "main-button/notice-test")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }, RoundCharmActivity.roundLaunchOptions().toBundle())
            toast("本体を閉じて指紋認証してね。丸画面のカードをタップすると消えるよ")
        })

        root.addView(label("ライト（懐中電灯）", 18f))
        root.addView(
            label(
                "通話中に「ライト付けて」「ライト消して」と言うと、スマホの背面フラッシュを" +
                    "点けたり消したりできるよ (torch.on / torch.off)。下のボタンでも試せるよ。" +
                    "カメラ使用中は操作できないことがあるよ。",
                14f,
            )
        )
        torchView = label(CharmRuntime.torchStatus, 14f)
        root.addView(torchView)
        root.addView(button("ライトを点ける / 消す") {
            val target = CharmRuntime.torchOn != true
            try {
                TorchController.setTorch(this, target)
                toast(if (target) "ライトを点けたよ" else "ライトを消したよ")
            } catch (e: Exception) {
                toast(e.message ?: "ライトを操作できなかったよ")
            }
            torchView?.text = CharmRuntime.torchStatus
        })

        root.addView(label("ウェイクワード（声で起動・試作）", 18f))
        root.addView(
            label(
                "ONにすると呼びかけだけで通話が始まるよ。寝てる時に" +
                    "「ねえミューズ、ライト付けて」と続けて言えるよ。検出は端末の中だけで行って、" +
                    "検出前の音声は外に出ないよ。ただしマイクとCPUが起き続けるから電池は減るよ。" +
                    "デフォルトはOFFで、ONにしても充電中だけ聞き取る設定から始まるよ。" +
                    "方式は日本語(Vosk、「ねえミューズ」「ねえ、さくらもち」等)と" +
                    "公式(Hey Muse、英語発音向け)から選べるよ。デフォルトは日本語だよ。" +
                    "聞き取り中は通知と丸画面に表示が出るよ。" +
                    "閉じたまま使うには、下の「電池の制限を外す」で制限なしにしてね" +
                    " (端末の省電力で聞き取りが止まるのを防ぐよ)。充電中のみ設定なら" +
                    "充電ケーブルを繋いだまま閉じてね。",
                14f,
            )
        )
        wakeView = label(CharmRuntime.wakeStatus, 14f)
        root.addView(wakeView)
        wakeTestView = label(wakeTestText(), 14f)
        root.addView(wakeTestView)
        val wakeSettingLabel = label("", 14f)
        fun refreshWakeSetting() {
            wakeSettingLabel.text =
                "いま: ${if (CharmRuntime.wakeEnabled(this)) "ON" else "OFF"}" +
                    " / 方式=${CharmRuntime.wakeMethodLabel(this)}" +
                    " / 感度=${CharmRuntime.wakeSensitivityLabel(this)}" +
                    " / ${if (CharmRuntime.wakeChargingOnly(this)) "充電中のみ" else "常時"}" +
                    " / マイク=${CharmRuntime.wakeMicSourceLabel(this)}"
        }
        refreshWakeSetting()
        root.addView(wakeSettingLabel)
        root.addView(button("ウェイクワード ON / OFF を切り替える") {
            val next = !CharmRuntime.wakeEnabled(this)
            if (next && checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
                toast("先にマイクを許可してね")
                return@button
            }
            CharmRuntime.setWakeEnabled(this, next)
            refreshWakeSetting()
            LinkForegroundService.refreshWake(this)
            toast(if (next)
                "ウェイクワードをONにしたよ。呼びかけてみてね"
            else "ウェイクワードをOFFにしたよ")
        })
        root.addView(button("方式を切り替える（日本語(Vosk) → 公式(Hey Muse)）") {
            val next = (CharmRuntime.wakeMethod(this) + 1) % 2
            CharmRuntime.setWakeMethod(this, next)
            refreshWakeSetting()
            LinkForegroundService.refreshWake(this)
            wakeTestView?.text = wakeTestText()
            toast("方式を「${CharmRuntime.wakeMethodLabel(this)}」にしたよ。" +
                if (next == 0) "「ねえミューズ」と言ってみてね"
                else "「Hey Muse」と言ってみてね")
        })
        root.addView(button("感度を切り替える（公式方式のみ・低 → 標準 → 高）") {
            val next = (CharmRuntime.wakeSensitivity(this) + 1) % 3
            CharmRuntime.setWakeSensitivity(this, next)
            refreshWakeSetting()
            LinkForegroundService.refreshWake(this)
            toast("感度を「${CharmRuntime.wakeSensitivityLabel(this)}」にしたよ。" +
                "高いほど拾うけど誤反応も増えるよ")
        })
        root.addView(button("マイク音源を切り替える（自動 → MIC固定 → 音声認識用固定）") {
            val next = (CharmRuntime.wakeMicSource(this) + 1) % 3
            CharmRuntime.setWakeMicSource(this, next)
            refreshWakeSetting()
            LinkForegroundService.refreshWake(this)
            toast("マイク音源を「${CharmRuntime.wakeMicSourceLabel(this)}」にしたよ。" +
                "テスト表示の入力ピークが大きい方が拾いやすいよ")
        })
        root.addView(button("充電中のみ / 常時を切り替える") {
            val next = !CharmRuntime.wakeChargingOnly(this)
            CharmRuntime.setWakeChargingOnly(this, next)
            refreshWakeSetting()
            LinkForegroundService.refreshWake(this)
            toast(if (next) "充電中だけ聞き取るよ" else "常時聞き取るよ。電池に注意してね")
        })
        // 2.6: 閉じたまま聞き取り続けるための端末設定案内
        // 6.2: 電源管理はここだけに集約 (一番下にあった重複ボタンを削除)
        root.addView(label("電源管理（電池・ロック画面表示）", 16f))
        val batteryLabel = label("", 14f)
        fun refreshBattery() {
            val pm = getSystemService(PowerManager::class.java)
            val ignoring = pm?.isIgnoringBatteryOptimizations(packageName) == true
            val nm = getSystemService(NotificationManager::class.java)
            val fullScreen = if (android.os.Build.VERSION.SDK_INT >= 34) {
                nm?.canUseFullScreenIntent() == true
            } else {
                true
            }
            batteryLabel.text =
                "電池の制限: ${if (ignoring) "制限なしだよ (閉じたまま聞き取れるよ)" else "まだ制限ありだよ。下のボタンで制限なしにしてね"}" +
                    // 5.6: 未許可だと閉じた消灯・ロック状態から丸画面
                    // (音声カメラ含む) が前面に出られないことを明記
                    "\nロック画面表示 (フルスクリーン通知): " +
                    if (fullScreen) {
                        "許可済みだよ (閉じた状態でも丸画面が出るよ)"
                    } else {
                        "⚠ 未許可だよ。このままだと閉じた消灯・ロック状態では" +
                            "丸画面が出られず、音声カメラも起動しないよ。" +
                            "下のボタンで許可してね"
                    }
        }
        refreshBattery()
        refreshBatteryLabel = { refreshBattery() }
        root.addView(batteryLabel)
        root.addView(button("電池の制限を外す（閉じたまま聞き取るため）") {
            val pm = getSystemService(PowerManager::class.java)
            if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
                toast("もう制限なしだよ")
            } else {
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName"),
                        )
                    )
                }.onFailure {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName"),
                        )
                    )
                    toast("電池の設定で「制限なし」を選んでね")
                }
            }
        })
        root.addView(button("ロック画面表示を許可する（閉じた状態で丸画面・カメラを出すため）") {
            if (CharmRuntime.canUseFullScreenIntent(this)) {
                toast("もう許可済みだよ")
            } else if (android.os.Build.VERSION.SDK_INT >= 34) {
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            Uri.parse("package:$packageName"),
                        )
                    )
                    toast("まるチャームを許可して、戻ってきてね")
                }.onFailure {
                    toast("この端末では設定画面を開けなかったよ")
                }
            } else {
                toast("このAndroidでは追加の許可はいらないよ")
            }
        })

        root.addView(label("オフライン音声コマンド（ローカル）", 18f))
        root.addView(
            label(
                "ONのとき、Hey Muse のあと接続できていない (オフライン/接続が遅い) 場合は" +
                    "端末の中の音声認識で聞き取って、「ライト付けて」「ライト消して」" +
                    "「カメラ起動」「写真撮って」をその場で実行するよ。ネットワークが無くても動くよ。" +
                    "カメラで撮った写真はギャラリー (Pictures/まるチャーム) に保存されて、" +
                    "Museには送られないよ。プレビュー中は「シャッター」「撮って」で撮影、" +
                    "「閉じて」で戻れるよ。接続できているときは今までどおり通話が始まって、" +
                    "通話中に「カメラ起動」「シャッター」と言うと Muse 経由で同じローカル保存になるよ。" +
                    "効いたときは高めの2音チャイムと丸画面のお知らせで分かるよ。デフォルトONだよ。",
                14f,
            )
        )
        localView = label(CharmRuntime.localStatus, 14f)
        root.addView(localView)
        val localSettingLabel = label("", 14f)
        fun refreshLocalSetting() {
            localSettingLabel.text =
                "いま: ${if (CharmRuntime.localVoiceEnabled(this)) "ON" else "OFF"}"
        }
        refreshLocalSetting()
        root.addView(localSettingLabel)
        root.addView(button("ローカル音声コマンド ON / OFF を切り替える") {
            val next = !CharmRuntime.localVoiceEnabled(this)
            CharmRuntime.setLocalVoiceEnabled(this, next)
            refreshLocalSetting()
            toast(if (next)
                "ローカル音声コマンドをONにしたよ。オフラインでもライトとカメラが使えるよ"
            else "ローカル音声コマンドをOFFにしたよ")
        })

        root.addView(label("L字スタンドモード", 18f))
        root.addView(
            label(
                "本体を机にL字 (約90度) で置くと、正面を向くメイン画面の" +
                    "上半分に大きな丸型チャームが自動で出るよ。下半分は" +
                    "通話・ライト・カメラ・閉じるボタンだよ。開閉角度は" +
                    "この画面が前面にある間だけ見て、画面OFFや他のアプリでは" +
                    "監視を止めるよ (WakeLockは使わないよ)。45〜135度が" +
                    "約0.5秒続くと始まって、35度以下か145度以上に開閉すると" +
                    "自動で通常画面へ戻るよ。手動で閉じたときは、同じ開閉の" +
                    "間は勝手に出直さないよ。デフォルトONだよ。",
                14f,
            )
        )
        lStandLabel = label("", 14f)
        root.addView(lStandLabel)
        root.addView(button("L字スタンドモード ON / OFF を切り替える") {
            val next = !CharmRuntime.lStandEnabled(this)
            CharmRuntime.setLStandEnabled(this, next)
            if (!next && lStandActive) exitLStandMode(manual = false)
            if (next) {
                lStandSuppressed = false
                lStandCandidateSinceMs = 0L
                currentHingeAngle?.let { onHingeAngle(it) }
            }
            refreshLStandLabels()
            toast(if (next)
                "L字スタンドモードをONにしたよ。本体をL字にしてみてね"
            else "L字スタンドモードをOFFにしたよ")
        })
        root.addView(button("L字スタンドを今すぐ開く") {
            enterLStandMode(manual = true)
        })

        root.addView(label("アバターの動き", 18f))
        root.addView(
            label(
                "丸画面で本体を傾けると、アバターがその方向へ走るように移動して" +
                    "弾むよ。強く振ると転んで、少し寝転がってから起き上がるよ。" +
                    "静止すれば中央へ戻るよ。通話中は控えめに、カメラや写真の" +
                    "画面では止まるよ。センサーは丸画面を表示している間だけ使うよ。",
                14f,
            )
        )
        val motionLabel = label("", 14f)
        fun refreshMotion() {
            motionLabel.text =
                "いま: ${if (CharmRuntime.motionEnabled(this)) "ON" else "OFF"}" +
                    " / 強さ=${CharmRuntime.motionStrengthLabel(this)}" +
                    " / 転倒エフェクト=${if (CharmRuntime.fallEffectEnabled(this)) "ON" else "OFF"}" +
                    " / 撫で・引っ張り=${if (CharmRuntime.petTouchEnabled(this)) "ON" else "OFF"}"
        }
        refreshMotion()
        root.addView(motionLabel)
        root.addView(button("アバターの動き ON / OFF を切り替える") {
            val next = !CharmRuntime.motionEnabled(this)
            CharmRuntime.setMotionEnabled(this, next)
            refreshMotion()
            toast(if (next)
                "動きをONにしたよ。丸画面で本体を傾けてみてね"
            else "動きをOFFにしたよ")
        })
        root.addView(button("転んだときのエフェクト ON / OFF を切り替える") {
            val next = !CharmRuntime.fallEffectEnabled(this)
            CharmRuntime.setFallEffectEnabled(this, next)
            refreshMotion()
            toast(if (next) "転倒エフェクトをONにしたよ。強く振ってみてね"
            else "転倒エフェクトをOFFにしたよ")
        })
        root.addView(
            label(
                "転んだときは顔に重ねず、頭の上で回る星と汗マーク、" +
                    "倒れた場所の衝撃線が出るよ。アバターが変わっても" +
                    "ズレないよ。",
                14f,
            )
        )
        root.addView(button("撫で・引っ張り反応 ON / OFF を切り替える") {
            val next = !CharmRuntime.petTouchEnabled(this)
            CharmRuntime.setPetTouchEnabled(this, next)
            refreshMotion()
            toast(if (next)
                "撫で・引っ張り反応をONにしたよ。丸画面やL字表示でなぞってみてね"
            else "撫で・引っ張り反応をOFFにしたよ")
        })
        root.addView(
            label(
                "丸画面とL字表示で、アバターをなぞる (行って戻る) と" +
                    "ハートや星が出て少し跳ねるよ。一方向へ引っぱると伸びて、" +
                    "離すと戻るよ。強く引っぱって離すと転ぶこともあるよ。" +
                    "短いタップの通話開始/終了とは競合しないよ。通話中は控えめ、" +
                    "カメラ中は無効だよ。",
                14f,
            )
        )
        root.addView(button("動きの強さを切り替える（弱 → 標準 → 強）") {
            val next = (CharmRuntime.motionStrength(this) + 1) % 3
            CharmRuntime.setMotionStrength(this, next)
            refreshMotion()
            toast("動きの強さを「${CharmRuntime.motionStrengthLabel(this)}」にしたよ")
        })

        root.addView(label("音楽中の姿", 18f))
        root.addView(
            label(
                "音楽の再生中、通話していない待機画面ではヘッドホン姿の動画を出すよ。" +
                    "公式の音楽用動画が届けばそちらを優先するよ。同梱の" +
                    "ローカル動画は標準では切で、使うときはここで選んでね。" +
                    "自動では今のアバターの色からブラッキー/ニンフィアを判定するよ。",
                14f,
            )
        )
        val musicClipLabel = label("", 14f)
        fun refreshMusicClip() {
            musicClipLabel.text =
                "いま: ${CharmRuntime.localMusicModeLabel(this)}" +
                    " / 出所=${CharmRuntime.musicClip(this).source}"
        }
        refreshMusicClip()
        root.addView(musicClipLabel)
        root.addView(button("音楽中の姿を切り替える（自動 → ブラッキー → ニンフィア → 使わない）") {
            val next = (CharmRuntime.localMusicMode(this) + 1) % 4
            CharmRuntime.setLocalMusicMode(this, next)
            refreshMusicClip()
            toast("音楽中の姿を「${CharmRuntime.localMusicModeLabel(this)}」にしたよ")
        })

        root.addView(label("1. SDKトークン", 18f))
        root.addView(
            label(
                "gadgets.muse.ai/settings/sdk-tokens で発行した mgst_ で始まる鍵を入れてね。" +
                    "まるガジェットと同じトークンで大丈夫。この端末の中だけに保存して、ログには出さないよ。",
                14f,
            )
        )
        val tokenField = field("mgst_...", password = true)
        root.addView(tokenField)
        root.addView(button("SDKトークンを保存") {
            val value = tokenField.text.toString()
            tokenField.text.clear()
            runAsync("保存中…") {
                store.saveSdkToken(value)
                "SDKトークンを保存したよ"
            }
        })

        root.addView(label("2. サインイン", 18f))
        root.addView(
            label(
                "Museアカウントのメールアドレスか電話番号を入れて、届いたコードを入力してね。" +
                    "連絡先とコードは保存しないよ。",
                14f,
            )
        )
        val contactField = field("メールアドレス / 電話番号")
        root.addView(contactField)
        root.addView(button("コードを送る") {
            val contact = contactField.text.toString()
            twoFactorMode = false
            twoFactorBox.removeAllViews()
            runAsync("コードを送ってるよ…") {
                val client = SignInClient(store)
                signIn = client
                client.sendCode(contact)
                "コードを送ったよ。届いたコードを入れてね"
            }
        })
        val codeField = field("コード")
        root.addView(codeField)
        root.addView(button("確認して登録") {
            val code = codeField.text.toString()
            codeField.text.clear()
            if (twoFactorMode) {
                runAsync("確認中…") {
                    val client = signIn ?: throw IllegalStateException("先にコードを送ってね")
                    client.confirmTwoFactor(code)
                    onPaired()
                    "登録できたよ"
                }
            } else {
                executor.execute {
                    try {
                        val client = signIn ?: throw IllegalStateException("先にコードを送ってね")
                        when (val result = client.confirmCode(code)) {
                            is SignInClient.ConfirmResult.Paired -> {
                                onPaired()
                                toast("登録できたよ")
                            }
                            is SignInClient.ConfirmResult.TwoFactor -> {
                                runOnUiThread {
                                    twoFactorBox.removeAllViews()
                                    twoFactorBox.addView(label("2要素認証の方法を選んでね", 14f))
                                    result.labels.forEachIndexed { index, name ->
                                        twoFactorBox.addView(button(name) {
                                            twoFactorMode = true
                                            runAsync("2要素コードを送ってるよ…") {
                                                client.sendTwoFactor(index)
                                                "2要素コードを送ったよ。コード欄に入れて「確認して登録」を押してね"
                                            }
                                        })
                                    }
                                }
                                toast("2要素認証が必要だよ。方法を選んでね")
                            }
                        }
                    } catch (e: Exception) {
                        toast(e.message ?: "うまくいかなかったよ (${e.javaClass.simpleName})")
                    }
                }
            }
        })
        twoFactorBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(twoFactorBox)

        root.addView(label("3. 接続", 18f))
        root.addView(button("接続する / 再接続") {
            CharmRuntime.markUserStopped(this, false)
            // 押した結果がすぐ分かるよう、先に状態文言とトーストを出す
            CharmRuntime.setState(
                CharmRuntime.ConnState.CONNECTING,
                "再接続を押したよ。接続し直してるよ…",
            )
            toast("再接続してるよ…")
            LinkForegroundService.restart(this)
        })
        root.addView(button("アバター再同期") {
            CharmRuntime.ensureConnected(this, force = true)
            LinkForegroundService.syncAvatar(this)
            toast("アバターを同期してるよ")
        })
        root.addView(button("接続を止める") {
            CharmRuntime.markUserStopped(this, true)
            LinkForegroundService.stop(this)
        })
        // 診断コピーはボタン1つに統一。通常タップは要点だけ、長押しで詳細。
        fun copyDiagnostics(detailed: Boolean) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = buildString {
                appendLine("まるチャーム診断 ${CharmRuntime.appVersion(this@MainActivity)}" +
                    if (detailed) " (詳細)" else " (要点)")
                appendLine("接続: ${CharmRuntime.connState} / ${CharmRuntime.status}" +
                    // 5.4: 回復条件が分かるよう要点にも再接続の経緯を出す
                    " / 再接続: ${CharmRuntime.reconnectInfo}" +
                    " / 遷移: ${CharmRuntime.connDiag()}")
                appendLine("アバター: ${CharmRuntime.avatarStatus}" +
                    " / 通話: ${CharmRuntime.callPhase} ${CharmRuntime.callStatus}" +
                    " / 音の優先権: ${CharmRuntime.callAudioFocusDiag}")
                appendLine(CharmRuntime.extraAvatarDiag(this@MainActivity))
                if (detailed) {
                    appendLine("写真送信: ${CharmRuntime.photoDiag}" +
                        " / 字幕購読: ${CharmRuntime.subtitleDiag}")
                }
                appendLine("ローカル音声: ${CharmRuntime.localStatus}" +
                    " / 直近=${CharmRuntime.localDiag}")
                appendLine("ライト: ${CharmRuntime.torchStatus}")
                appendLine("Hey Muse: " +
                    CharmRuntime.wakeDiag(this@MainActivity, detailed = detailed))
                appendLine(CharmRuntime.lStandDiag(this@MainActivity))
                // 5.7: 時計のまま/四角枠/カメラ未受取の切り分け
                appendLine("丸画面起動: ${CharmRuntime.roundLaunchDiag}" +
                    " / カメラ依頼: ${CharmRuntime.pendingLocalCameraDiag()}")
                appendLine(lStandAvatarView?.diagText()
                    ?: "L字表示: 生成できてないよ" +
                        (lStandBuildError?.let { " (理由: $it)" } ?: ""))
                append("端末: ${android.os.Build.MANUFACTURER} " +
                    "${android.os.Build.MODEL} / Android " +
                    "${android.os.Build.VERSION.RELEASE} " +
                    "(SDK ${android.os.Build.VERSION.SDK_INT})")
            }
            clipboard.setPrimaryClip(
                ClipData.newPlainText("まるチャーム診断", text))
            toast(if (detailed) "詳細診断をコピーしたよ"
                else "診断情報をコピーしたよ (要点だけ)")
        }
        root.addView(button("診断情報をコピー（長押しで詳細）") {
            copyDiagnostics(detailed = false)
        }.apply {
            setOnLongClickListener {
                copyDiagnostics(detailed = true)
                true
            }
        })
        root.addView(
            label(
                "ライセンス: 本アプリは nuitsjp/echo-muse (MIT) と muse-gadget-android (MIT) を" +
                    "土台にし、まるガジェットのサインイン経路を流用しています。詳細はREADMEを見てね。",
                12f,
            )
        )

        TorchController.ensureCallback(this)
        normalScroll = ScrollView(this).apply { addView(root) }
        // 4.1: L字画面の生成に失敗しても通常画面は必ず出す。
        // 4.2: 空のViewだとL字で真っ黒になるため、理由と閉じるボタンの
        // あるフォールバック画面にする。
        lStandRoot = runCatching { buildLStandRoot() }
            .getOrElse { e ->
                lStandBuildError = "${e.javaClass.simpleName}: ${e.message}"
                buildLStandFallbackRoot()
            }
            .apply { visibility = View.GONE }
        setContentView(FrameLayout(this).apply {
            addView(normalScroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(lStandRoot, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
        })
        refreshLStandLabels()
        CharmRuntime.addListener(runtimeListener)
        CharmRuntime.ensureConnected(this)
    }


    // --- L字スタンドモード (3.9) ---
    // メイン画面 (displayId=0) 内の全画面ビュー切替として実装し、
    // 丸画面専用の RoundCharmActivity は使い回さない。

    private val hingeListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val angle = event.values.getOrNull(0) ?: return
            // 4.1: 角度判定側の例外で起動を止めない
            runOnUiThread { runCatching { onHingeAngle(angle) } }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val lStandCandidateCheck = object : Runnable {
        override fun run() {
            if (!mainResumed || lStandActive) return
            val angle = currentHingeAngle ?: return
            if (!CharmRuntime.lStandEnabled(this@MainActivity) ||
                lStandSuppressed) return
            if (angle in 45f..135f &&
                lStandCandidateSinceMs != 0L &&
                System.currentTimeMillis() - lStandCandidateSinceMs >= 500) {
                enterLStandMode(manual = false)
                return
            }
            if (lStandCandidateSinceMs != 0L) {
                mainHandler.postDelayed(this, 100)
            }
        }
    }

    private fun registerHingeSensor() {
        if (hingeRegistered) return
        val manager = getSystemService(Context.SENSOR_SERVICE)
            as? SensorManager
        hingeSensorManager = manager
        val sensor = manager?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
        CharmRuntime.setLStandState(
            lStandActive, currentHingeAngle, sensor != null)
        if (sensor == null) {
            refreshLStandLabels()
            return
        }
        hingeRegistered = manager.registerListener(
            hingeListener, sensor, SensorManager.SENSOR_DELAY_UI)
        refreshLStandLabels()
    }

    private fun unregisterHingeSensor() {
        if (hingeRegistered) {
            hingeSensorManager?.unregisterListener(hingeListener)
            hingeRegistered = false
        }
    }

    /**
     * 開閉角度の判定 (ヒステリシス付き)。
     * 開始: 45〜135度が約0.5秒続く。終了: 35度以下 / 145度以上。
     * 手動で閉じたら、終了しきい値を越えるまで再表示しない。
     */
    private fun onHingeAngle(angle: Float) {
        currentHingeAngle = angle
        CharmRuntime.setLStandState(lStandActive, angle, true)
        refreshLStandLabels()
        if (!mainResumed) return
        if (lStandActive) {
            if (angle in 45f..135f) lStandManualHold = false
            if (!lStandManualHold && (angle <= 35f || angle >= 145f)) {
                exitLStandMode(manual = false)
            }
            return
        }
        if (lStandSuppressed) {
            if (angle <= 35f || angle >= 145f) lStandSuppressed = false
            lStandCandidateSinceMs = 0L
            return
        }
        if (!CharmRuntime.lStandEnabled(this)) {
            lStandCandidateSinceMs = 0L
            return
        }
        if (angle in 45f..135f) {
            val now = System.currentTimeMillis()
            if (lStandCandidateSinceMs == 0L) {
                lStandCandidateSinceMs = now
                mainHandler.removeCallbacks(lStandCandidateCheck)
                mainHandler.postDelayed(lStandCandidateCheck, 100)
            } else if (now - lStandCandidateSinceMs >= 500) {
                enterLStandMode(manual = false)
            }
        } else {
            lStandCandidateSinceMs = 0L
            mainHandler.removeCallbacks(lStandCandidateCheck)
        }
    }

    private fun enterLStandMode(manual: Boolean) {
        if (lStandActive) return
        lStandActive = true
        lStandCandidateSinceMs = 0L
        mainHandler.removeCallbacks(lStandCandidateCheck)
        // 手動で開いた場合、角度が範囲内なら自動終了を有効にし、
        // 範囲外 (平ら等) なら手動で閉じるまで出し続ける。
        val angle = currentHingeAngle
        lStandManualHold = manual && (angle == null || angle !in 45f..135f)
        normalScroll?.visibility = View.GONE
        lStandRoot?.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        CharmRuntime.setLStandState(true, currentHingeAngle, null)
        CharmRuntime.ensureConnected(this)
        // 4.1: L字表示開始で例外が出たら通常画面へ戻す (アプリを落とさない)
        val avatar = lStandAvatarView
        val startResult = if (avatar == null) {
            // 4.3: 生成時の元のエラー (lStandBuildError) を上書きしない。
            Result.failure(IllegalStateException(
                lStandBuildError ?: "L字表示を生成できてないよ"))
        } else {
            runCatching { avatar.start() }
        }
        if (startResult.isFailure) {
            val e = startResult.exceptionOrNull()
            if (avatar != null) {
                lStandBuildError = "${e?.javaClass?.simpleName}: ${e?.message}"
            }
            toast("L字表示を開始できなかったよ ($lStandBuildError)")
            lStandActive = false
            lStandSuppressed = true
            lStandRoot?.visibility = View.GONE
            normalScroll?.visibility = View.VISIBLE
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            CharmRuntime.setLStandState(false, currentHingeAngle, null)
        }
        refreshLStandLabels()
    }

    private fun exitLStandMode(manual: Boolean) {
        // 6.5: L字を閉じたらゲームのループ/遅延を必ず止める
        breakoutView?.pause()
        cancelJanken?.invoke()
        if (!lStandActive) return
        val angle = currentHingeAngle
        // 手動で閉じたら、同じ開閉の間 (終了しきい値を越えるまで)
        // 勝手に再表示しない。
        if (manual && angle != null && angle > 35f && angle < 145f) {
            lStandSuppressed = true
        }
        lStandActive = false
        lStandManualHold = false
        lStandCandidateSinceMs = 0L
        lStandAvatarView?.stop()
        lStandRoot?.visibility = View.GONE
        normalScroll?.visibility = View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        CharmRuntime.setLStandState(false, currentHingeAngle, null)
        refreshLStandLabels()
    }

    private fun refreshLStandLabels() {
        val angleText = currentHingeAngle?.let { "%.0f度".format(it) }
            ?: if (CharmRuntime.hingeSensorPresent == false)
                "センサーなし (手動ボタンで開けるよ)" else "未取得"
        lStandLabel?.text =
            "いま: ${if (CharmRuntime.lStandEnabled(this)) "ON" else "OFF"}" +
                " / 角度=$angleText" +
                " / 表示中=${if (lStandActive) "はい" else "いいえ"}"
        lStandStatusLabel?.text =
            "L字スタンド / 角度=$angleText / ${CharmRuntime.status}"
        lCallButton?.text = if (CharmRuntime.inCall)
            "通話を終わる" else "通話を始める"
        val torchOn = CharmRuntime.torchOn == true
        lTorchButton?.text = if (torchOn) "ライトを消す" else "ライトを点ける"
        lTorchButton?.setTextColor(
            if (torchOn) Color.rgb(255, 220, 90) else Color.WHITE)
        val cameraOpen = lStandAvatarView?.cameraOpen == true
        lCameraButton?.text = if (cameraOpen) "カメラを閉じる" else "カメラ起動"
        lShutterButton?.visibility = if (cameraOpen) View.VISIBLE else View.GONE
    }

    /** L字画面の生成に失敗したときの代替画面 (真っ黒にしない)。 */
    private fun buildLStandFallbackRoot(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(48, 48, 48, 48)
            addView(TextView(this@MainActivity).apply {
                text = "L字表示を生成できなかったよ\n" +
                    (lStandBuildError ?: "") +
                    "\n診断情報をコピーして送ってね"
                textSize = 18f
                setTextColor(Color.WHITE)
            })
            addView(Button(this@MainActivity).apply {
                text = "L字を閉じる"
                textSize = 20f
                setOnClickListener { exitLStandMode(manual = true) }
            })
        }
    }

    /** 上半分=丸型チャーム、下半分=操作ボタンのL字画面を作る。 */
    private fun buildLStandRoot(): View {
        val avatar = LStandAvatarView(this)
        lStandAvatarView = avatar
        avatar.onCameraStateChanged = { runOnUiThread { refreshLStandLabels() } }
        avatar.onStatusMessage = { message -> toast(message) }

        fun bigButton(text: String, action: () -> Unit) = Button(this).apply {
            this.text = text
            textSize = 18f
            // 6.3: 2行になるとゲーム画面を圧迫するので必ず1行
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            minHeight = 130
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(38, 38, 42))
                cornerRadius = 36f
                setStroke(2, Color.rgb(90, 90, 100))
            }
            setOnClickListener { action() }
        }
        fun row(vararg buttons: Button) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            buttons.forEach { button ->
                addView(button, LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                ).apply { setMargins(10, 10, 10, 10) })
            }
        }

        lCallButton = bigButton("通話を始める") {
            if (!CharmRuntime.inCall &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                    arrayOf(Manifest.permission.RECORD_AUDIO), 2)
                toast("先にマイクを許可してね")
                return@bigButton
            }
            CharmRuntime.ensureConnected(this, force = true)
            LinkForegroundService.toggleCall(this)
        }
        lTorchButton = bigButton("ライトを点ける") {
            if (avatar.cameraOpen) {
                toast("カメラを開いている間はライトを操作できないよ")
                return@bigButton
            }
            val target = CharmRuntime.torchOn != true
            try {
                TorchController.setTorch(this, target)
                toast(if (target) "ライトを点けたよ" else "ライトを消したよ")
            } catch (e: Exception) {
                toast(e.message ?: "ライトを操作できなかったよ")
            }
            refreshLStandLabels()
        }
        lCameraButton = bigButton("カメラ起動") {
            if (avatar.cameraOpen) {
                avatar.closeCameraMode()
            } else if (checkSelfPermission(Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 3)
                toast("先にカメラを許可してね")
            } else {
                avatar.openCameraMode()
            }
            refreshLStandLabels()
        }
        val closeButton = bigButton("L字を閉じる") {
            exitLStandMode(manual = true)
        }
        lShutterButton = bigButton("シャッター（端末へ保存）") {
            avatar.capturePhoto()
        }.apply { visibility = View.GONE }

        // 6.2: L字下半分のミニゲーム (オセロ / ブロック崩し / ジャンケン)。
        // 盤やゲーム画面は下半分の中だけに収め、ヒンジ (曲がる部分) には
        // かからない。通話中でも触れる独立Viewで、上半分アバターの
        // タップ (通話開始/終了・割り込み) には届かない。
        val othello = OthelloView(this)
        val breakout = BreakoutView(this)
        breakoutView = breakout
        val gameStatus = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setPadding(0, 6, 0, 6)
        }
        othello.onStateChanged = { text ->
            runOnUiThread { gameStatus.text = text }
        }
        breakout.onStateChanged = { text ->
            runOnUiThread { gameStatus.text = text }
        }

        // --- ジャンケン (6.2) ---
        val jankenHands = listOf("✊ グー", "✌ チョキ", "✋ パー")
        var jankenStreak = 0
        var jankenWins = 0
        var jankenLosses = 0
        var jankenDraws = 0
        var jankenBusy = false
        var jankenRunnable: Runnable? = null
        fun cancelJankenPending() {
            jankenRunnable?.let { mainHandler.removeCallbacks(it) }
            jankenRunnable = null
            jankenBusy = false
        }
        cancelJanken = { cancelJankenPending() }
        val jankenMine = TextView(this).apply {
            text = "ミューズ: ？？？"
            textSize = 34f
            setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setPadding(0, 24, 0, 8)
        }
        val jankenResult = TextView(this).apply {
            text = "下のボタンで手を選んでね"
            textSize = 24f
            setTextColor(Color.rgb(255, 220, 150))
            gravity = android.view.Gravity.CENTER
            setPadding(0, 8, 0, 8)
        }
        val jankenScore = TextView(this).apply {
            text = "連勝 0 / 勝ち 0・負け 0・あいこ 0"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
        }
        fun jankenScoreText(): String =
            "連勝 $jankenStreak / 勝ち $jankenWins・負け $jankenLosses・あいこ $jankenDraws"
        val jankenPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            visibility = View.GONE
            addView(jankenMine)
            addView(jankenResult)
            addView(jankenScore)
        }
        fun playJanken(mine: Int) {
            if (jankenBusy) return
            jankenBusy = true
            jankenMine.text = "ミューズ: ジャン…ケン…"
            jankenResult.text = "きみ: ${jankenHands[mine]}"
            // 6.5: 遅延処理を保持し、切替/閉じる/onPauseで
            // キャンセルできるようにする。
            val runnable = Runnable {
                val cpu = (0..2).random()
                jankenMine.text = "ミューズ: ${jankenHands[cpu]}"
                val diff = (mine - cpu + 3) % 3
                when (diff) {
                    0 -> {
                        jankenDraws++
                        jankenResult.text = "あいこだよ。もう一回!"
                    }
                    2 -> {
                        // グー(0)はチョキ(1)、チョキはパー(2)、パーはグーに勝つ
                        jankenWins++
                        jankenStreak++
                        jankenResult.text =
                            if (jankenStreak >= 2) "きみの勝ち! $jankenStreak 連勝だよ!"
                            else "きみの勝ち!"
                    }
                    else -> {
                        jankenLosses++
                        jankenStreak = 0
                        jankenResult.text = "ミューズの勝ち!"
                    }
                }
                jankenScore.text = jankenScoreText()
                gameStatus.text = "ジャンケン: ${jankenScoreText()}"
                jankenBusy = false
                jankenRunnable = null
            }
            jankenRunnable = runnable
            mainHandler.postDelayed(runnable, 700)
        }
        val jankenControls = row(
            bigButton("✊ グー") { playJanken(0) },
            bigButton("✌ チョキ") { playJanken(1) },
            bigButton("✋ パー") { playJanken(2) },
        ).apply { visibility = View.GONE }

        val othelloReset = bigButton("はじめから") {
            othello.reset(othello.isChildFirst())
        }
        val othelloFirst = bigButton("先手: きみ") {
            val next = !othello.isChildFirst()
            othello.reset(next)
        }
        val othelloUndo = bigButton("待った") { othello.undo() }
        val othelloControls = row(othelloReset, othelloFirst, othelloUndo)
        val baseStateChanged = othello.onStateChanged
        othello.onStateChanged = { text ->
            baseStateChanged?.invoke(text)
            runOnUiThread {
                othelloFirst.text =
                    if (othello.isChildFirst()) "先手: きみ" else "先手: ミューズ"
            }
        }
        othello.reset(childFirst = true)

        val breakoutToggle = bigButton("スタート / 一時停止") {
            breakout.toggleStart()
        }
        val breakoutReset = bigButton("はじめから") { breakout.reset() }
        val breakoutControls = row(breakoutToggle, breakoutReset).apply {
            visibility = View.GONE
        }

        // ゲーム選択 (オセロ / ブロック崩し / ジャンケン)
        var currentGame = "othello"
        val choiceOthello = bigButton("● オセロ") { }
        val choiceBreakout = bigButton("ブロック崩し") { }
        val choiceJanken = bigButton("ジャンケン") { }
        listOf(choiceOthello, choiceBreakout, choiceJanken).forEach {
            it.textSize = 17f
            it.minHeight = 110
        }
        fun selectGame(name: String) {
            // 6.5: ゲーム切替でジャンケンの遅延結果が
            // 切替先のステータスを上書きしないようにする。
            cancelJankenPending()
            currentGame = name
            // 6.5: オセロを表示し直したら止まった手番を再開する
            if (name == "othello") othello.resumeIfNeeded()
            othello.visibility = if (name == "othello") View.VISIBLE else View.GONE
            breakout.visibility = if (name == "breakout") View.VISIBLE else View.GONE
            jankenPanel.visibility = if (name == "janken") View.VISIBLE else View.GONE
            othelloControls.visibility =
                if (name == "othello") View.VISIBLE else View.GONE
            breakoutControls.visibility =
                if (name == "breakout") View.VISIBLE else View.GONE
            jankenControls.visibility =
                if (name == "janken") View.VISIBLE else View.GONE
            if (name != "breakout") breakout.pause()
            choiceOthello.text = if (name == "othello") "● オセロ" else "オセロ"
            choiceBreakout.text =
                if (name == "breakout") "● ブロック崩し" else "ブロック崩し"
            choiceJanken.text = if (name == "janken") "● ジャンケン" else "ジャンケン"
            gameStatus.text = when (name) {
                "breakout" -> "ブロック崩し: スタートを押して、指でなぞってね"
                "janken" -> "ジャンケン: ${jankenScoreText()}"
                else -> CharmRuntime.othelloSummary.ifBlank {
                    "白(きみ) 2 - 黒(ミューズ) 2 / きみの番だよ"
                }
            }
        }
        choiceOthello.setOnClickListener { selectGame("othello") }
        choiceBreakout.setOnClickListener { selectGame("breakout") }
        choiceJanken.setOnClickListener { selectGame("janken") }

        val gameContainer = FrameLayout(this).apply {
            addView(othello, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(breakout, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply { })
            addView(jankenPanel, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
        }
        breakout.visibility = View.GONE
        val gamePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(row(choiceOthello, choiceBreakout, choiceJanken))
            addView(gameStatus)
            addView(gameContainer, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(othelloControls)
            addView(breakoutControls)
            addView(jankenControls)
        }
        var gameOpen = false
        val gameToggle = bigButton("ミニゲーム") { }

        // 6.2: チャット選択。既存の Muse サブチャット一覧を取得する口は
        // 未確認なので、一覧に出るのは「いつものチャット」と、この画面で
        // 作った名前付き枠だけ。その旨と作成ボタンを一番上に出す。
        // 一覧はスクロール可能にして、下半分からはみ出して
        // 作成ボタンが見えなくなる問題 (6.1実機) を防ぐ。
        val chatStatus = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setPadding(0, 6, 0, 6)
        }
        val chatPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val chatScroll = ScrollView(this).apply {
            visibility = View.GONE
            addView(chatPanel)
        }
        fun refreshChatPanel() {
            chatStatus.text = "チャット: ${CharmRuntime.activeChatLabel(this)}"
            chatPanel.removeAllViews()
            chatPanel.addView(TextView(this).apply {
                text = "既存サブチャットの一覧を取る口は、coreにも公式SDKにも" +
                    "無かったよ (公式もメイン/最後のサブ/新規だけ)。" +
                    "IDが分かれば下から既存チャットを追加できるよ。"
                textSize = 15f
                setTextColor(Color.rgb(200, 200, 205))
                setPadding(16, 8, 16, 8)
            })
            chatPanel.addView(row(bigButton("＋ 新しいサブチャットを作る") {
                val name = CharmRuntime.createSubChat(this)
                refreshChatPanel()
                toast("「$name」を作って選んだよ")
            }))
            val existingIdInput = EditText(this).apply {
                hint = "既存チャットのID (UUID) を貼ってね"
                textSize = 15f
                setTextColor(Color.WHITE)
                setHintTextColor(Color.rgb(150, 150, 155))
                inputType = InputType.TYPE_CLASS_TEXT
                setPadding(24, 20, 24, 20)
            }
            chatPanel.addView(existingIdInput)
            chatPanel.addView(row(bigButton("既存チャットを追加") {
                val raw = existingIdInput.text.toString().trim()
                val name = CharmRuntime.addExistingChat(this, raw)
                if (name != null) {
                    refreshChatPanel()
                    toast("「$name」を追加して選んだよ")
                } else {
                    toast("IDの形が違うみたい。UUIDをそのまま貼ってね")
                }
            }))
            CharmRuntime.chatChoices(this).forEach { (name, id) ->
                chatPanel.addView(row(bigButton(
                    if (name == CharmRuntime.activeChatLabel(this))
                        "● $name（いま）" else name) {
                    CharmRuntime.selectChat(this, id)
                    refreshChatPanel()
                    toast("「$name」にしたよ。次の通話からこのチャットだよ")
                }))
            }
        }
        var chatOpen = false
        val chatToggle = bigButton("チャットを選ぶ") { }
        refreshChatPanel()

        val callRow = row(lCallButton!!, lTorchButton!!)
        val cameraRow = row(lCameraButton!!, closeButton)
        val gameRow = row(gameToggle, chatToggle)
        val lower = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            // 3ボタン方式の下部ナビ (戻る等) と被らない余白
            setPadding(36, 24, 36, 150)
            lStandStatusLabel = TextView(this@MainActivity).apply {
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = android.view.Gravity.CENTER
                setPadding(0, 8, 0, 16)
            }
            addView(lStandStatusLabel)
            addView(callRow)
            addView(cameraRow)
            addView(lShutterButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(10, 10, 10, 10) })
            addView(gameRow)
            addView(chatStatus)
            addView(chatScroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            // ゲームは下半分の中だけ (weight=1 の残り全部)
            addView(gamePanel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        // 上下は常に半分ずつ。ゲーム/チャットを開いても上半分を
        // 縮めないので、盤がヒンジ部分にかからない (6.1実機の指摘)。
        fun refreshLower() {
            val focus = gameOpen || chatOpen
            callRow.visibility = if (focus) View.GONE else View.VISIBLE
            cameraRow.visibility = if (focus) View.GONE else View.VISIBLE
            lStandStatusLabel?.visibility = if (focus) View.GONE else View.VISIBLE
            chatStatus.visibility = if (gameOpen) View.GONE else View.VISIBLE
            chatScroll.visibility = if (chatOpen) View.VISIBLE else View.GONE
            gamePanel.visibility = if (gameOpen) View.VISIBLE else View.GONE
            gameToggle.text = if (gameOpen) "ゲームを閉じる" else "ミニゲーム"
            chatToggle.text =
                if (chatOpen) "一覧を閉じる" else "チャットを選ぶ"
            if (!gameOpen) {
                breakout.pause()
                // 6.5: ゲームを閉じたらジャンケン遅延も止める
                cancelJankenPending()
            }
        }
        chatToggle.setOnClickListener {
            chatOpen = !chatOpen
            if (chatOpen) gameOpen = false
            refreshChatPanel()
            refreshLower()
        }
        gameToggle.setOnClickListener {
            gameOpen = !gameOpen
            if (gameOpen) {
                chatOpen = false
                selectGame(currentGame)
            }
            refreshLower()
        }
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(avatar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(lower, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        return rootLayout
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (lStandActive) {
            exitLStandMode(manual = true)
        } else {
            super.onBackPressed()
        }
    }

    private fun onPaired() {
        CharmRuntime.markUserStopped(this, false)
        LinkForegroundService.restart(this)
    }

    private fun runAsync(progress: String, block: () -> String) {
        toast(progress)
        executor.execute {
            try {
                toast(block())
            } catch (e: Exception) {
                toast(e.message ?: "うまくいかなかったよ (${e.javaClass.simpleName})")
            }
        }
    }

    private fun toast(text: String) {
        runOnUiThread { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            toast(if (granted) "マイクを許可したよ" else "マイクが許可されなかったよ。設定から許可してね")
            recreate()
        }
        if (requestCode == 3) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            toast(if (granted) "カメラを許可したよ" else "カメラが許可されなかったよ。設定から許可してね")
            recreate()
        }
    }

    /**
     * 5.7: メイン画面が丸サブ画面 (displayId=2) へ移されていたら
     * 丸画面へ転送する。本体を閉じると前面タスクがサブ画面へ
     * 移ることがあり、L字表示の四角枠が丸画面に残って見えた
     * (5.6実機)。onCreate だけでなく前面復帰でも判定する。
     * 転送したら true。
     */
    private var transferredToRound = false

    private fun transferToRoundIfOnSubDisplay(): Boolean {
        if (display?.displayId != 2 || transferredToRound) return false
        transferredToRound = true
        // L字表示の残像を消してから転送する
        if (lStandActive) exitLStandMode(manual = false)
        lStandRoot?.visibility = View.GONE
        normalScroll?.visibility = View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        CharmRuntime.setLStandState(false, currentHingeAngle, null)
        CharmRuntime.setRoundLaunchDiag(
            "メイン画面がサブ画面へ移されていたので丸画面へ転送した")
        CharmRuntime.noteWakeEvent("メイン画面を丸画面へ転送した (四角枠対策)")
        startActivity(Intent(this, RoundCharmActivity::class.java).apply {
            putExtra(RoundCharmActivity.EXTRA_ROUTE, "main/display2-transfer")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }, RoundCharmActivity.roundLaunchOptions().toBundle())
        finish()
        return true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) transferToRoundIfOnSubDisplay()
    }

    override fun onResume() {
        super.onResume()
        if (transferToRoundIfOnSubDisplay()) return
        mainResumed = true
        CharmRuntime.setMainResumed(true)
        // 電池・ロック画面表示の設定から戻ってきたら表示を更新する
        refreshBatteryLabel?.invoke()
        if (display?.displayId != 2) {
            CharmRuntime.ensureConnected(this)
            registerHingeSensor()
            val angle = currentHingeAngle
            if (lStandActive && !lStandManualHold && angle != null &&
                (angle <= 35f || angle >= 145f)) {
                exitLStandMode(manual = false)
            } else if (lStandActive) {
                // 4.6: onPauseで下ろした表示中フラグを戻す
                // 5.7: onPauseで隠したL字表示も戻す (メイン画面のみ)
                lStandRoot?.visibility = View.VISIBLE
                normalScroll?.visibility = View.GONE
                CharmRuntime.setLStandState(true, currentHingeAngle, null)
                lStandAvatarView?.start()
            }
        }
    }

    override fun onPause() {
        // 6.5: 裏へ回ったらブロック崩しのループと
        // ジャンケンの遅延処理を止める (電池消費・上書き防止)。
        breakoutView?.pause()
        cancelJanken?.invoke()
        mainResumed = false
        CharmRuntime.setMainResumed(false)
        // 5.7: 前面でない間はL字表示 (四角枠) を隠す。本体を閉じて
        // タスクがサブ画面へ移っても四角枠が残らないようにする。
        // 開き直したとき onResume で戻す。
        if (lStandActive) {
            lStandRoot?.visibility = View.GONE
            normalScroll?.visibility = View.VISIBLE
        }
        // 前面でない間は開閉角度の監視を必ず止める (WakeLockも使わない)
        unregisterHingeSensor()
        lStandCandidateSinceMs = 0L
        mainHandler.removeCallbacks(lStandCandidateCheck)
        if (lStandActive) lStandAvatarView?.stop()
        // 4.6: メイン画面が前面でない間は「L字表示中」ではない。
        // L字のまま本体を閉じると角度の終了判定を通らずフラグが残り、
        // 閉じた状態の音声カメラ宛先と Hey Muse の丸画面起動を
        // 邪魔していた (4.5実機)。ローカルの lStandActive は残し、
        // 開き直したとき onResume で表示中フラグを戻す。
        CharmRuntime.setLStandState(false, currentHingeAngle, null)
        super.onPause()
    }

    override fun onDestroy() {
        breakoutView?.pause()
        cancelJanken?.invoke()
        mainResumed = false
        CharmRuntime.setMainResumed(false)
        unregisterHingeSensor()
        mainHandler.removeCallbacks(lStandCandidateCheck)
        lStandAvatarView?.stop()
        CharmRuntime.setLStandState(false, currentHingeAngle, null)
        CharmRuntime.removeListener(runtimeListener)
        executor.shutdownNow()
        super.onDestroy()
    }
}
