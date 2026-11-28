package com.sora.geysermobile.auth

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sora.geysermobile.data.Account
import com.sora.geysermobile.data.AuthKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Microsoft account login, the same chain the official launcher walks:
 * Microsoft OAuth (device code) → Xbox Live → XSTS → Minecraft services → profile.
 *
 * Device code rather than a WebView: it works with any browser, survives the phone switching apps, and keeps the
 * password out of the app entirely.
 *
 * The OAuth half goes through the launcher's own client id on the legacy live.com endpoints. An app registered in
 * Entra cannot be used instead: Minecraft Services refuses an unapproved registration with "Invalid app
 * registration" even when the whole chain succeeds, and getting one approved takes a Mojang review.
 */
object MicrosoftAuth {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** The official launcher's public client id. */
    private const val CLIENT_ID = "00000000402b5328"
    private const val SCOPE = "service::user.auth.xboxlive.com::MBI_SSL"
    private const val DEVICE_CODE_URL = "https://login.live.com/oauth20_connect.srf"
    private const val TOKEN_URL = "https://login.live.com/oauth20_token.srf"

    data class DeviceCode(
        val userCode: String,
        val verificationUri: String,
        val deviceCode: String,
        val intervalSeconds: Int,
        val expiresInSeconds: Int,
    )

    /** Asks Microsoft for a code the player types into the browser. */
    suspend fun requestDeviceCode(): DeviceCode = withContext(Dispatchers.IO) {
        val body = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("scope", SCOPE)
            .add("response_type", "device_code")
            .build()
        val response = post(DEVICE_CODE_URL, body)
        DeviceCode(
            userCode = response.get("user_code").asString,
            verificationUri = response.get("verification_uri").asString,
            deviceCode = response.get("device_code").asString,
            intervalSeconds = response.get("interval")?.asInt ?: 5,
            expiresInSeconds = response.get("expires_in")?.asInt ?: 900,
        )
    }

    /**
     * Polls until the player has finished the browser step, then completes the Xbox and Minecraft chain.
     * Cancellation (closing the dialog) simply stops polling.
     */
    suspend fun awaitAccount(code: DeviceCode): Account = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + code.expiresInSeconds * 1000L
        var interval = code.intervalSeconds.coerceAtLeast(1)
        var oauth: JsonObject? = null

        while (System.currentTimeMillis() < deadline) {
            delay(interval * 1000L)
            val body = FormBody.Builder()
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .add("client_id", CLIENT_ID)
                .add("device_code", code.deviceCode)
                .build()
            try {
                oauth = post(TOKEN_URL, body)
                break
            } catch (e: PendingException) {
                when (e.errorCode) {
                    "authorization_pending" -> Unit
                    "slow_down" -> interval += 5
                    "expired_token" -> throw IOException("验证码已过期，请重新登录")
                    "authorization_declined" -> throw IOException("已在网页上取消登录")
                    else -> throw IOException(e.message ?: "登录失败")
                }
            }
        }
        val msToken = oauth?.get("access_token")?.asString ?: throw IOException("登录超时，请重试")
        val refreshToken = oauth.get("refresh_token")?.takeIf { !it.isJsonNull }?.asString

        val (xstsToken, userHash) = xboxChain(msToken)
        val (accessToken, expiresIn) = minecraftToken(xstsToken, userHash)
        val profile = minecraftProfile(accessToken)

        Account(
            kind = AuthKind.MICROSOFT,
            name = profile.get("name").asString,
            uuid = profile.get("id").asString,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAt = System.currentTimeMillis() + expiresIn * 1000L,
        )
    }

    /**
     * Renews a Minecraft token from the stored Microsoft refresh token, so the player does not have to repeat the
     * device code flow every day (Minecraft tokens live 24 hours).
     */
    suspend fun refresh(account: Account): Account = withContext(Dispatchers.IO) {
        val refreshToken = account.refreshToken ?: throw IOException("没有可用的刷新令牌，请重新登录")
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", CLIENT_ID)
            .add("refresh_token", refreshToken)
            .add("scope", SCOPE)
            .build()
        val oauth = try {
            post(TOKEN_URL, body)
        } catch (e: PendingException) {
            throw IOException("登录状态已失效（${e.errorCode}），请重新登录", e)
        }
        val msToken = oauth.get("access_token")?.asString ?: throw IOException("刷新响应里没有 access_token")
        val newRefresh = oauth.get("refresh_token")?.takeIf { !it.isJsonNull }?.asString ?: refreshToken

        val (xstsToken, userHash) = xboxChain(msToken)
        val (accessToken, expiresIn) = minecraftToken(xstsToken, userHash)
        val profile = minecraftProfile(accessToken)

        account.copy(
            name = profile.get("name").asString,
            uuid = profile.get("id").asString,
            accessToken = accessToken,
            refreshToken = newRefresh,
            expiresAt = System.currentTimeMillis() + expiresIn * 1000L,
        )
    }

    /** Xbox Live token, then an XSTS token authorised for Minecraft. */
    private fun xboxChain(msAccessToken: String): Pair<String, String> {
        val xbl = JsonObject().apply {
            add("Properties", JsonObject().apply {
                addProperty("AuthMethod", "RPS")
                addProperty("SiteName", "user.auth.xboxlive.com")
                addProperty("RpsTicket", "d=$msAccessToken")
            })
            addProperty("RelyingParty", "http://auth.xboxlive.com")
            addProperty("TokenType", "JWT")
        }

        val xblResponse = postJson("https://user.auth.xboxlive.com/user/authenticate", xbl)
        val xblToken = xblResponse.get("Token").asString

        val xsts = JsonObject().apply {
            add("Properties", JsonObject().apply {
                addProperty("SandboxId", "RETAIL")
                add("UserTokens", com.google.gson.JsonArray().apply { add(xblToken) })
            })
            addProperty("RelyingParty", "rp://api.minecraftservices.com/")
            addProperty("TokenType", "JWT")
        }

        val xstsResponse = try {
            postJson("https://xsts.auth.xboxlive.com/xsts/authorize", xsts)
        } catch (e: HttpError) {
            throw IOException(xstsMessage(e.body), e)
        }

        val userHash = xstsResponse.getAsJsonObject("DisplayClaims")
            .getAsJsonArray("xui")[0].asJsonObject.get("uhs").asString
        return xstsResponse.get("Token").asString to userHash
    }

    private fun minecraftToken(xstsToken: String, userHash: String): Pair<String, Long> {
        val body = JsonObject().apply {
            addProperty("identityToken", "XBL3.0 x=$userHash;$xstsToken")
        }
        val response = try {
            postJson("https://api.minecraftservices.com/authentication/login_with_xbox", body)
        } catch (e: HttpError) {
            // Every failure used to be reported as "this account has no Java Edition", which hides the real
            // cause (rate limiting, a stale token, an account issue). Say what actually came back.
            throw IOException(describe("登录 Xbox", e), e)
        }
        return response.get("access_token").asString to (response.get("expires_in")?.asLong ?: 86_400L)
    }

    private fun minecraftProfile(accessToken: String): JsonObject {
        val request = Request.Builder()
            .url("https://api.minecraftservices.com/minecraft/profile")
            .header("Authorization", "Bearer $accessToken")
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException(
                    if (response.code == 404) {
                        "该微软账号没有 Minecraft Java 版（Xbox 档案里没有游戏数据）"
                    } else {
                        "读取 Minecraft 档案失败（HTTP ${response.code}）：${text.take(200)}"
                    }
                )
            }
            return JsonParser.parseString(text).asJsonObject
        }
    }

    private fun describe(step: String, error: HttpError): String {
        val detail = runCatching {
            val json = JsonParser.parseString(error.body).asJsonObject
            listOfNotNull(
                json.get("errorMessage")?.takeIf { !it.isJsonNull }?.asString,
                json.get("error")?.takeIf { !it.isJsonNull }?.asString,
            ).joinToString(" / ")
        }.getOrDefault("")
        val suffix = detail.ifBlank { error.body.take(160) }
        return "$step 失败（HTTP ${error.code}）${if (suffix.isBlank()) "" else "：$suffix"}"
    }

    private fun xstsMessage(body: String): String {
        val code = runCatching {
            JsonParser.parseString(body).asJsonObject.get("XErr")?.asLong
        }.getOrNull()
        return when (code) {
            2148916233L -> "这个微软账号还没有 Xbox 档案，请先在 xbox.com 创建"
            2148916235L -> "该地区无法使用 Xbox Live"
            2148916238L -> "未成年人账号需要先加入家庭组"
            else -> "Xbox 验证失败（XErr=$code）"
        }
    }

    private fun post(url: String, form: FormBody): JsonObject {
        // live.com answers form encoded unless asked for JSON, both for tokens and for "not yet" errors
        val request = Request.Builder().url(url).header("Accept", "application/json").post(form).build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            if (!response.isSuccessful) {
                val error = json?.get("error")?.asString
                // The device code flow uses 400 + error for "not yet", which is not a failure
                if (error != null) throw PendingException(error)
                throw IOException("HTTP ${response.code}")
            }
            return json ?: throw IOException("响应无法解析")
        }
    }

    private fun postJson(url: String, body: JsonObject): JsonObject {
        val request = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw HttpError(response.code, text)
            return JsonParser.parseString(text).asJsonObject
        }
    }

    private class PendingException(val errorCode: String) : IOException(errorCode)

    private class HttpError(val code: Int, val body: String) : IOException("HTTP $code")
}
