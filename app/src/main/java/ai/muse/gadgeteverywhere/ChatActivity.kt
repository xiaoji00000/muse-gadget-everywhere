package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import ai.muse.gadgeteverywhere.Ui.dp

/**
 * The conversation on its own screen — the native-chat shape: the bubbles and one composer,
 * nothing else. It hosts [ChatPage] in standalone mode over the same [ChatModel], so the
 * control screen's chat page (the fallback, still in the navigation) and this screen are two
 * faces of one conversation. Leaving is finishing: the standby screen that opened this is
 * what is underneath, and the page's idle return and tap-on-empty-space both land there.
 *
 * On a wide screen the conversation is a reading column centred at 60% of the width — the
 * desk display is long, and a reply stretched across it is hard to read. The black on
 * either side is not dead space: a tap anywhere on it leaves for standby, under the page's
 * own guard, so the whole surround is the way out.
 */
class ChatActivity : Activity() {
    private lateinit var chat: ChatPage

    companion object {
        /** Open straight into a voice note: the standby dome's long press. */
        const val EXTRA_START_VOICE = "start_voice"
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val wide = resources.configuration.screenWidthDp >= 600
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg))
            if (wide) setPadding(dp(4), dp(8), dp(4), dp(12)) else setPadding(dp(16), dp(8), dp(16), dp(12))
            // Taps that land on the column but on no control in it (the gaps between the
            // list, the hint and the composer) are outside taps too.
            setOnClickListener { outsideTap() }
        }
        val frame = FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(getColor(R.color.bg))
            val columnWidth = if (wide) (resources.displayMetrics.widthPixels * 0.60f).toInt() else -1
            addView(root, FrameLayout.LayoutParams(columnWidth, -1, Gravity.CENTER_HORIZONTAL))
            setOnClickListener { outsideTap() }
        }
        setContentView(frame)
        chat = ChatPage(this, standalone = true)
        chat.build(root)
        // The standby dome's long press: the page is built, so it can start listening now.
        if (intent?.getBooleanExtra(EXTRA_START_VOICE, false) == true) chat.startVoiceOnEntry()
    }

    /** A tap on the black around (or the gaps inside) the reading column: the page decides
     *  whether leaving is safe right now — its guard is the idle return's. */
    private fun outsideTap() { if (::chat.isInitialized) chat.leaveFromOutsideTap() }

    /** A press here is a user's, so Hey Muse may listen again, and the chat's idle
     *  countdown starts over — the same two hooks ControlActivity gives the page. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        WakeWord.userActed(this, event)
        if (::chat.isInitialized) chat.userActed()
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        WakeWord.userActed(this, event)
        if (::chat.isInitialized) chat.userActed()
        return super.dispatchKeyEvent(event)
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        chat.onResult(request, result, data)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == ChatPage.REQUEST_MIC) {
            chat.onMicPermission(grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED)
        }
    }

    override fun onStop() { chat.cancelRecording(); chat.pauseLive(); super.onStop() }
    override fun onStart() { super.onStart(); chat.resumeLive() }
    override fun onDestroy() { chat.detach(); if (!isChangingConfigurations) chat.destroyed(); super.onDestroy() }
}
