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
    /**
     * Java version to reach the server through ViaProxy with, or null to connect to Geyser's own protocol directly.
     * Servers older than the version Geyser speaks (1.18.2 against 26.3 today) only work through the proxy.
     */
    val javaVersion: String? = null,
) {
    val display: String get() = if (port == 25565) address else "$address:$port"

    /** Second line in the server list, so an old server does not look like it was set up wrong. */
    val subtitle: String
        get() = javaVersion?.let { JavaVersions.labelFor(it) } ?: display
}

/** The versions the compatibility proxy is offered for. */
object JavaVersions {
    /** Let ViaProxy read the version off the server's own status ping. */
    const val AUTO = "auto"

    /** Null first: that is "no proxy", which is right for every current server. */
    val choices: List<Pair<String?, String>> = listOf(
        null to "直接连接（默认）",
        AUTO to "自动检测",
        "1.8.9" to "1.8.9",
        "1.12.2" to "1.12.2",
        "1.16.5" to "1.16.5",
        "1.18.2" to "1.18.2",
        "1.19.4" to "1.19.4",
        "1.20.4" to "1.20.4",
        "1.21.4" to "1.21.4",
        "1.21.8" to "1.21.8",
    )

    fun labelFor(version: String): String =
        choices.firstOrNull { it.first == version }?.second ?: version
}

/**
 * A Geyser build the app can run.
 *
 * Geyser binds one Java version to one range of Bedrock versions, so choosing a build also chooses which Bedrock
 * client can connect: an old build only speaks to an old client. Only [BUILTIN] is patched (NetherNet, RakNet and
 * the three account kinds); the rest are downloaded from Geyser's own build service and know online/offline only.
 */
data class GeyserBuild(
    val id: String,
    val label: String,
    val javaVersion: String,
    val bedrockVersions: String,
) {
    val isBuiltin: Boolean get() = id == BUILTIN

    companion object {
        const val BUILTIN = "builtin"
    }
}

/** Newest first. The Java and Bedrock columns are read out of each jar's own codec classes. */
val GEYSER_BUILDS: List<GeyserBuild> = listOf(
    GeyserBuild(GeyserBuild.BUILTIN, "内置版本（推荐）", "Java 26.3", "基岩 26.40 – 26.66"),
    GeyserBuild("2.9.5", "Geyser 2.9.5", "Java 1.21.11", "基岩 1.21.130 – 26.10"),
    GeyserBuild("2.7.2", "Geyser 2.7.2", "Java 1.21.5", "基岩 1.21.90"),
    GeyserBuild("2.4.4", "Geyser 2.4.4", "Java 1.21", "基岩 1.20.80 – 1.21.44"),
    GeyserBuild("2.1.0", "Geyser 2.1.0", "Java 1.19.4", "基岩 1.19.40 – 1.19.81"),
)

fun geyserBuildFor(id: String?): GeyserBuild =
    GEYSER_BUILDS.firstOrNull { it.id == id } ?: GEYSER_BUILDS.first()

/** Where the local Bedrock client should connect. */
const val LOCAL_PORT = 19132
