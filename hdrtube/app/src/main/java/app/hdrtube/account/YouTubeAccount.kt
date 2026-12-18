package app.hdrtube.account

import android.content.Context
import app.hdrtube.net.Http
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import okhttp3.FormBody
import okhttp3.Request

class AccountException(message: String) : Exception(message)

/**
 * Google sign-in with the OAuth 2.0 device flow ("TVs and Limited Input
 * devices"), using an OAuth client the user creates in their own Google Cloud
 * project. Only the read-only YouTube scope is requested.
 *
 * See https://developers.google.com/identity/protocols/oauth2/limited-input-device
 */
class YouTubeAccount(context: Context) {
  private val sp = context.applicationContext.getSharedPreferences("account", Context.MODE_PRIVATE)

  /** True when this build carries its own OAuth client, so users need no setup. */
  val hasBuiltInClient get() = app.hdrtube.BuildConfig.OAUTH_CLIENT_ID.isNotBlank() &&
    app.hdrtube.BuildConfig.OAUTH_CLIENT_SECRET.isNotBlank()

  /** A user-entered client, if any, else the built-in one. Setting "" reverts to built-in. */
  var clientId: String
    get() = sp.getString("clientId", "").orEmpty().ifBlank { app.hdrtube.BuildConfig.OAUTH_CLIENT_ID }
    set(v) = sp.edit().putString("clientId", v.trim()).apply()

  var clientSecret: String
    get() = sp.getString("clientSecret", "").orEmpty().ifBlank { app.hdrtube.BuildConfig.OAUTH_CLIENT_SECRET }
    set(v) = sp.edit().putString("clientSecret", v.trim()).apply()

  /** The signed-in YouTube channel's name, for display. */
  var displayName: String
    get() = sp.getString("displayName", "") ?: ""
    set(v) = sp.edit().putString("displayName", v).apply()

  private var refreshToken: String
    get() = sp.getString("refreshToken", "") ?: ""
    set(v) = sp.edit().putString("refreshToken", v).apply()

  private var cachedAccess: String? = null
  private var cachedAccessExpiry = 0L

  val isConfigured get() = clientId.isNotBlank() && clientSecret.isNotBlank()
  val isSignedIn get() = isConfigured && refreshToken.isNotEmpty()

  data class DeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val intervalSec: Int,
    val expiresAtMs: Long,
  )

  sealed class PollResult {
    object Pending : PollResult()
    object SlowDown : PollResult()
    object Done : PollResult()
    data class Failed(val message: String) : PollResult()
  }

  /** Step 1: ask Google for a code to show on screen. Blocking. */
  fun startSignIn(): DeviceCode {
    if (!isConfigured) throw AccountException("Enter your OAuth client ID and secret first.")
    val json = post(DEVICE_CODE_URL, FormBody.Builder()
      .add("client_id", clientId)
      .add("scope", SCOPE)
      .build())
    json.getString("error")?.let { throw AccountException(describe(it, json)) }
    return DeviceCode(
      deviceCode = json.getString("device_code"),
      userCode = json.getString("user_code"),
      verificationUrl = json.getString("verification_url") ?: json.getString("verification_uri") ?: "https://www.google.com/device",
      intervalSec = json.getInt("interval", 5).coerceAtLeast(1),
      expiresAtMs = System.currentTimeMillis() + json.getInt("expires_in", 1800) * 1000L,
    )
  }

  /** Step 2: poll until the user has approved the code on another device. Blocking. */
  fun poll(code: DeviceCode): PollResult {
    if (System.currentTimeMillis() > code.expiresAtMs) return PollResult.Failed("The code expired. Try again.")
    val json = post(TOKEN_URL, FormBody.Builder()
      .add("client_id", clientId)
      .add("client_secret", clientSecret)
      .add("device_code", code.deviceCode)
      .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
      .build())
    return when (val err = json.getString("error")) {
      null -> {
        val refresh = json.getString("refresh_token")
          ?: return PollResult.Failed("Google did not return a refresh token.")
        refreshToken = refresh
        storeAccess(json)
        PollResult.Done
      }
      "authorization_pending" -> PollResult.Pending
      "slow_down" -> PollResult.SlowDown
      "access_denied" -> PollResult.Failed("Sign-in was declined.")
      "expired_token" -> PollResult.Failed("The code expired. Try again.")
      else -> PollResult.Failed(describe(err, json))
    }
  }

  /** A valid access token, refreshed when needed. Blocking. */
  @Synchronized
  fun accessToken(): String {
    val now = System.currentTimeMillis()
    cachedAccess?.let { if (now < cachedAccessExpiry - 60_000) return it }
    if (!isSignedIn) throw AccountException("Not signed in.")
    val json = post(TOKEN_URL, FormBody.Builder()
      .add("client_id", clientId)
      .add("client_secret", clientSecret)
      .add("refresh_token", refreshToken)
      .add("grant_type", "refresh_token")
      .build())
    json.getString("error")?.let { err ->
      if (err == "invalid_grant") {
        // Revoked, or the 7-day limit of an OAuth app left in "Testing".
        clearTokens()
        throw AccountException("Your Google sign-in expired or was revoked. Sign in again from Account.")
      }
      throw AccountException(describe(err, json))
    }
    return storeAccess(json)
  }

  @Synchronized
  fun invalidateAccessToken() {
    cachedAccess = null
  }

  /** Signs out and revokes the token with Google (best effort). Blocking. */
  fun signOut() {
    val token = refreshToken
    clearTokens()
    if (token.isNotEmpty()) {
      runCatching {
        Http.client.newCall(Request.Builder().url(REVOKE_URL)
          .post(FormBody.Builder().add("token", token).build()).build()).execute().close()
      }
    }
  }

  @Synchronized
  private fun clearTokens() {
    cachedAccess = null
    refreshToken = ""
    displayName = ""
  }

  @Synchronized
  private fun storeAccess(json: JsonObject): String {
    val token = json.getString("access_token") ?: throw AccountException("Google returned no access token.")
    cachedAccess = token
    cachedAccessExpiry = System.currentTimeMillis() + json.getInt("expires_in", 3600) * 1000L
    return token
  }

  private fun post(url: String, body: FormBody): JsonObject {
    Http.client.newCall(Request.Builder().url(url).post(body).build()).execute().use { resp ->
      val text = resp.body?.string().orEmpty()
      return try {
        JsonParser.`object`().from(text)
      } catch (e: Exception) {
        throw AccountException("Unexpected reply from Google (HTTP ${resp.code}).")
      }
    }
  }

  private fun describe(error: String, json: JsonObject): String {
    val desc = json.getString("error_description").orEmpty()
    return when (error) {
      "invalid_client" -> "Google rejected the client ID or secret. Check them, and that the client type is \"TVs and Limited Input devices\"."
      "unauthorized_client" -> "This OAuth client can't use TV sign-in. Create one of type \"TVs and Limited Input devices\"."
      "invalid_scope" -> "Google refused the YouTube scope. Enable the YouTube Data API v3 in your Cloud project."
      else -> if (desc.isNotEmpty()) "$error: $desc" else error
    }
  }

  companion object {
    const val SCOPE = "https://www.googleapis.com/auth/youtube.readonly"
    private const val DEVICE_CODE_URL = "https://oauth2.googleapis.com/device/code"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val REVOKE_URL = "https://oauth2.googleapis.com/revoke"
  }
}
