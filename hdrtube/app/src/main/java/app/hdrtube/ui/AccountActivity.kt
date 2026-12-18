package app.hdrtube.ui

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.hdrtube.R
import app.hdrtube.account.YouTubeAccount
import app.hdrtube.account.YouTubeApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Google account screen. Three states: no OAuth client entered yet, ready to
 * sign in (shows a code to enter at google.com/device), and signed in.
 */
class AccountActivity : ComponentActivity() {
  private lateinit var account: YouTubeAccount
  private lateinit var list: LinearLayout
  private var signInJob: Job? = null

  private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    account = YouTubeAccount(this)
    list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(48), dp(32), dp(48), dp(32)) }
    setContentView(ScrollView(this).apply { addView(list) })
    render()
  }

  override fun onDestroy() {
    signInJob?.cancel()
    super.onDestroy()
  }

  private fun render() {
    list.removeAllViews()
    title("YouTube account")
    when {
      account.isSignedIn -> renderSignedIn()
      account.isConfigured -> renderReady()
      else -> renderSetup()
    }
  }

  private var showAdvanced = false

  private fun renderSetup() {
    if (!showAdvanced) {
      text("Sign-in isn't available in this build of HDRTube yet. Everything else works " +
        "without an account; it will be enabled in a later update.")
      button("Back") { finish() }.requestFocus()
      button("Advanced: use my own Google Cloud client") { showAdvanced = true; render() }
      return
    }
    text("Sign-in uses your own free Google Cloud OAuth client, so it goes through the official " +
      "YouTube API. One-time setup (about 10 minutes, easiest on a computer or phone):\n\n" +
      "1. Go to console.cloud.google.com and create a project.\n" +
      "2. APIs & Services → Library → enable \"YouTube Data API v3\".\n" +
      "3. Google Auth Platform (OAuth consent screen) → External → fill in the app name and your email. " +
      "Under Audience, press \"Publish app\" so sign-in doesn't expire after 7 days.\n" +
      "4. Clients → Create client → type \"TVs and Limited Input devices\".\n" +
      "5. Enter the client ID and secret below. On a TV, the Google TV app on your phone " +
      "has a keyboard you can paste into.")
    val id = field("Client ID (…apps.googleusercontent.com)", account.clientId)
    val secret = field("Client secret", account.clientSecret)
    button("Save") {
      account.clientId = id.text.toString()
      account.clientSecret = secret.text.toString()
      if (account.isConfigured) render() else toastText("Both fields are needed.")
    }
  }

  private fun renderReady() {
    text("Sign in to see your Subscriptions, Liked videos and playlists. Access is read-only.")
    button("Sign in with Google") { startSignIn() }.requestFocus()
    if (!account.hasBuiltInClient) {
      button("Change OAuth client") { account.clientId = ""; account.clientSecret = ""; render() }
    }
  }

  private fun renderSignedIn() {
    text("Signed in" + (account.displayName.takeIf { it.isNotEmpty() }?.let { " as $it" } ?: "") + ".")
    button("Done") { finish() }.requestFocus()
    button("Sign out") {
      lifecycleScope.launch {
        withContext(Dispatchers.IO) { account.signOut() }
        render()
      }
    }
  }

  private fun startSignIn() {
    signInJob?.cancel()
    list.removeAllViews()
    title("Sign in with Google")
    val msg = text("Getting a code…")
    val code = TextView(this).apply {
      textSize = 48f
      typeface = Typeface.MONOSPACE
      setTextColor(Color.WHITE)
      setPadding(0, dp(16), 0, dp(16))
    }
    list.addView(code)
    val status = text("")
    button("Cancel") { signInJob?.cancel(); render() }.requestFocus()

    signInJob = lifecycleScope.launch {
      try {
        val dc = withContext(Dispatchers.IO) { account.startSignIn() }
        msg.text = "On your phone or computer, go to\n${dc.verificationUrl.removePrefix("https://")}\nand enter this code:"
        code.text = dc.userCode
        status.text = "Waiting for you to approve…"
        var interval = dc.intervalSec * 1000L
        while (true) {
          delay(interval)
          when (val r = withContext(Dispatchers.IO) { account.poll(dc) }) {
            YouTubeAccount.PollResult.Pending -> Unit
            YouTubeAccount.PollResult.SlowDown -> interval += 5000
            YouTubeAccount.PollResult.Done -> {
              status.text = "Signed in. Loading your channel…"
              account.displayName = withContext(Dispatchers.IO) {
                runCatching { YouTubeApi(account).myChannelTitle() }.getOrDefault("")
              }
              setResult(RESULT_OK)
              render()
              return@launch
            }
            is YouTubeAccount.PollResult.Failed -> {
              status.text = r.message
              return@launch
            }
          }
        }
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (e: Exception) {
        msg.text = "Couldn't start sign-in: ${e.message ?: e.javaClass.simpleName}"
      }
    }
  }

  // ---- Small view helpers ----------------------------------------------------

  private fun title(s: String) = list.addView(TextView(this).apply { text = s; textSize = 26f; setTextColor(Color.WHITE) })

  private fun text(s: String) = TextView(this).apply {
    text = s
    textSize = 17f
    setTextColor(0xDDFFFFFF.toInt())
    setPadding(0, dp(16), 0, 0)
    setLineSpacing(0f, 1.15f)
  }.also { list.addView(it) }

  private fun field(hint: String, value: String) = EditText(this).apply {
    this.hint = hint
    setText(value)
    setHintTextColor(0x99FFFFFF.toInt())
    setTextColor(Color.WHITE)
    isSingleLine = true
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
      .apply { topMargin = dp(12) }
  }.also { list.addView(it) }

  private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
    text = label
    isAllCaps = false
    textSize = 17f
    setTextColor(Color.WHITE)
    background = getDrawable(R.drawable.button_bg)
    setPadding(dp(24), 0, dp(24), 0)
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)).apply { topMargin = dp(16) }
    setOnClickListener { onClick() }
  }.also { list.addView(it) }

  private fun toastText(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
}
