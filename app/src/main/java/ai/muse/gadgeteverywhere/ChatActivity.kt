package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Intent
import android.os.Bundle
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
 */
class ChatActivity : Activity() {
    private lateinit var chat: ChatPage

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg))
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        val frame = FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(getColor(R.color.bg))
            addView(root, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(frame)
        chat = ChatPage(this, standalone = true)
        chat.build(root)
    }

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
