package jp.maruclaude.charm

import android.Manifest
import android.app.Activity
import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup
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
    private lateinit var twoFactorBox: LinearLayout
    private var twoFactorMode = false

    private val runtimeListener: () -> Unit = {
        runOnUiThread {
            if (::statusView.isInitialized) statusView.text = "状態: ${CharmRuntime.status}"
            if (::avatarView.isInitialized) avatarView.text = CharmRuntime.avatarStatus
        }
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

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        fun label(text: String, size: Float = 16f) = TextView(this).apply {
            this.text = text
            textSize = size
            setPadding(0, 24, 0, 8)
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
            setOnClickListener { action() }
        }

        root.addView(label("まるチャーム 2.2", 24f))
        root.addView(
            label(
                "Libero Flipの丸画面に自分のMuseアバターを表示して、タップで音声/動画通話、音量下長押しでカメラ質問ができる試作だよ。音量の短押しは通常の音量調整だよ。" +
                    "まるガジェットとは別アプリだから、並べて使えるよ。",
                14f,
            )
        )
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
                "（小=全体が収まる / 中=おすすめ / 大=アップで端が切れる）"
        }
        refreshZoom()
        root.addView(zoomLabel)
        root.addView(button("表示倍率を切り替える（小 → 中 → 大）") {
            val next = (CharmRuntime.liveZoomLevel(this) + 1) % 3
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
        root.addView(button("診断情報をコピー") {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("まるチャーム診断", CharmRuntime.loadDiagnostics(this)))
            toast("診断情報をコピーしたよ")
        })
        root.addView(button("バッテリー設定を開く(「制限なし」がおすすめ)") {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName"),
                )
            )
        })

        root.addView(
            label(
                "ライセンス: 本アプリは nuitsjp/echo-muse (MIT) と muse-gadget-android (MIT) を" +
                    "土台にし、まるガジェットのサインイン経路を流用しています。詳細はREADMEを見てね。",
                12f,
            )
        )

        setContentView(ScrollView(this).apply { addView(root) })
        CharmRuntime.addListener(runtimeListener)
        CharmRuntime.ensureConnected(this)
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

    override fun onResume() {
        super.onResume()
        if (display?.displayId != 2) CharmRuntime.ensureConnected(this)
    }

    override fun onDestroy() {
        CharmRuntime.removeListener(runtimeListener)
        executor.shutdownNow()
        super.onDestroy()
    }
}
