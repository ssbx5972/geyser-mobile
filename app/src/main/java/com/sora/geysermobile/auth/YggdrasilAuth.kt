package com.sora.geysermobile.auth

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sora.geysermobile.data.Account
import com.sora.geysermobile.data.AuthKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Login against an authlib-injector provider: LittleSkin, Blessing Skin, Ely.by or anything else that implements the
 * Yggdrasil API. The same spec Mojang used, so the request and response shapes are fixed by authlib-injector.
 */
object YggdrasilAuth {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val json = "application/json; charset=utf-8".toMediaType()

    /** Well-known providers offered in the UI. Any other API root can be typed in by hand. */
    val presets = listOf(
        Preset("LittleSkin", "https://littleskin.cn/api/yggdrasil"),
        Preset("Blessing Skin（自建）", "https://skin.example.com/api/yggdrasil"),
        Preset("Ely.by", "https://authserver.ely.by/api/authlib-injector"),
    )

    data class Preset(val label: String, val apiRoot: String)

    /**
     * Authenticates and returns a ready-to-use account. The provider's `selectedProfile` is the character the server
     * will see, so a user with several characters has to pick one on the provider's website.
     */
    suspend fun login(apiRoot: String, username: String, password: String): Account = withContext(Dispatchers.IO) {
        val root = normalize(apiRoot)
        val body = JsonObject().apply {
            addProperty("username", username)
            addProperty("password", password)
            addProperty("clientToken", UUID.randomUUID().toString().replace("-", ""))
            addProperty("requestUser", true)
            add("agent", JsonObject().apply {
                addProperty("name", "Minecraft")
                addProperty("version", 1)
            })
        }

        val response = post("$root/authserver/authenticate", body)
        val selected = response.getAsJsonObject("selectedProfile")
            ?: throw IOException("该账号还没有创建角色，请先在 ${root.substringBefore("/api")} 创建角色后再登录")

        Account(
            kind = AuthKind.YGGDRASIL,
            name = selected.get("name").asString,
            uuid = selected.get("id").asString,
            accessToken = response.get("accessToken").asString,
            clientToken = response.get("clientToken")?.takeIf { !it.isJsonNull }?.asString,
            apiRoot = root,
        )
    }

    /** Checks the token is still valid, so the UI can warn before the player hits "join". */
    suspend fun validate(account: Account): Boolean = withContext(Dispatchers.IO) {
        val root = account.apiRoot ?: return@withContext false
        val token = account.accessToken ?: return@withContext false
        runCatching {
            val body = JsonObject().apply { addProperty("accessToken", token) }
            post("${normalize(root)}/authserver/validate", body)
            true
        }.getOrDefault(false)
    }

    private fun normalize(apiRoot: String): String {
        var root = apiRoot.trim()
        require(root.startsWith("https://") || root.startsWith("http://")) {
            "API 根地址需要以 https:// 或 http:// 开头"
        }
        root = root.trimEnd('/')
        // People paste the base site or the yggdrasil root; both are common enough to be forgiving about
        if (!root.endsWith("/api/yggdrasil") && !root.contains("/api/yggdrasil") && root.endsWith("/api")) {
            root = "$root/yggdrasil"
        }
        return root
    }

    private fun post(url: String, body: JsonObject): JsonObject {
        val request = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(json))
            .header("Accept", "application/json")
            .header("User-Agent", "GeyserMobile/0.1")
            .build()

        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val parsed = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            if (!response.isSuccessful) {
                val message = parsed?.get("errorMessage")?.takeIf { !it.isJsonNull }?.asString
                    ?: parsed?.get("error")?.asString
                    ?: "HTTP ${response.code}"
                throw IOException(message)
            }
            return parsed ?: throw IOException("服务器返回了无法解析的内容")
        }
    }
}
