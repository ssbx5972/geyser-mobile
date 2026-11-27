package com.sora.geysermobile.data

import java.util.UUID

/** Which kind of Java account this is, and therefore how the token was obtained. */
enum class AuthKind {
    /** No token at all: the Java server must be in offline mode. */
    OFFLINE,

    /** Microsoft / Minecraft services token. */
    MICROSOFT,

    /** authlib-injector provider (LittleSkin, Blessing Skin, Ely.by, self hosted…). */
    YGGDRASIL,
}

/**
 * A Java account as the proxy will present it. The Bedrock account is irrelevant here: that is whatever the player is
 * signed into in Minecraft Bedrock, and Geyser only uses it to identify the connection.
 */
data class Account(
    val id: String = UUID.randomUUID().toString(),
    val kind: AuthKind,
    /** Java username, exactly as the server will see it. */
    val name: String,
    /** Java UUID (undashed or dashed), null for offline accounts. */
    val uuid: String? = null,
    /** Minecraft services token (Microsoft) or Yggdrasil access token. */
    val accessToken: String? = null,
    /** Only used by Yggdrasil: lets the provider invalidate the token on logout. */
    val clientToken: String? = null,
    /** Yggdrasil API root, e.g. https://littleskin.cn/api/yggdrasil */
    val apiRoot: String? = null,
    /** Microsoft refresh token, so the account can be renewed without the device code dance. */
    val refreshToken: String? = null,
    /** When [accessToken] stops being valid, epoch millis. 0 means unknown. */
    val expiresAt: Long = 0L,
) {
    /**
     * The session server this account has to be validated against, or null to use Mojang's (the MCProtocolLib
     * default). LittleSkin and friends expose the same Yggdrasil endpoints under their API root.
     */
    val joinUrl: String?
        get() = when (kind) {
            AuthKind.YGGDRASIL -> apiRoot?.trimEnd('/')?.let { "$it/sessionserver/session/minecraft/join" }
            else -> null
        }

    /** Short description for the account list. */
    val subtitle: String
        get() = when (kind) {
            AuthKind.OFFLINE -> "离线账号"
            AuthKind.MICROSOFT -> "正版（微软）"
            AuthKind.YGGDRASIL -> apiRoot?.let { root ->
                when {
                    root.contains("littleskin", ignoreCase = true) -> "LittleSkin"
                    root.contains("ely.by", ignoreCase = true) -> "Ely.by"
                    else -> root.removePrefix("https://").removePrefix("http://").substringBefore('/')
                }
            } ?: "外置登录"
        }
}

/** A Java server the proxy can point at. */
data class Server(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val address: String,
    val port: Int = 25565,
) {
    val display: String get() = if (port == 25565) address else "$address:$port"
}

/** Where the local Bedrock client should connect. */
const val LOCAL_PORT = 19132
