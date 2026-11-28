package com.sora.geysermobile.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * Persists the account and server lists.
 *
 * Tokens live in the app's private preferences. Every installed app can read only its own file, and the phone is
 * expected to be the player's own, so this is the same threat model as any launcher's credential file.
 */
class Store(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("geyser_mobile", Context.MODE_PRIVATE)
    private val gson = Gson()

    private val accountType = object : TypeToken<List<Account>>() {}.type
    private val serverType = object : TypeToken<List<Server>>() {}.type

    var accounts: List<Account>
        get() = read(prefs.getString(KEY_ACCOUNTS, null), accountType)
        private set(value) = prefs.edit().putString(KEY_ACCOUNTS, gson.toJson(value)).apply()

    var servers: List<Server>
        get() = read(prefs.getString(KEY_SERVERS, null), serverType)
        private set(value) = prefs.edit().putString(KEY_SERVERS, gson.toJson(value)).apply()

    var selectedAccountId: String?
        get() = prefs.getString(KEY_ACCOUNT, null)
        set(value) = prefs.edit().putString(KEY_ACCOUNT, value).apply()

    var selectedServerId: String?
        get() = prefs.getString(KEY_SERVER, null)
        set(value) = prefs.edit().putString(KEY_SERVER, value).apply()

    /** Bind the Bedrock listener to 0.0.0.0 so other devices on the same WiFi can join too. */
    var shareOnLan: Boolean
        get() = prefs.getBoolean(KEY_LAN, false)
        set(value) = prefs.edit().putBoolean(KEY_LAN, value).apply()

    /** Id from [GEYSER_BUILDS]; decides the Java version served and the Bedrock client that can join. */
    var geyserBuildId: String
        get() = prefs.getString(KEY_BUILD, GeyserBuild.BUILTIN) ?: GeyserBuild.BUILTIN
        set(value) = prefs.edit().putString(KEY_BUILD, value).apply()

    val selectedAccount: Account?
        get() = accounts.firstOrNull { it.id == selectedAccountId } ?: accounts.firstOrNull()

    val selectedServer: Server?
        get() = servers.firstOrNull { it.id == selectedServerId } ?: servers.firstOrNull()

    fun saveAccount(account: Account) {
        val list = accounts.toMutableList()
        val index = list.indexOfFirst { it.id == account.id }
        if (index >= 0) list[index] = account else list.add(account)
        accounts = list
        if (selectedAccountId == null) selectedAccountId = account.id
    }

    fun deleteAccount(id: String) {
        accounts = accounts.filterNot { it.id == id }
        if (selectedAccountId == id) selectedAccountId = accounts.firstOrNull()?.id
    }

    fun saveServer(server: Server) {
        val list = servers.toMutableList()
        val index = list.indexOfFirst { it.id == server.id }
        if (index >= 0) list[index] = server else list.add(server)
        servers = list
        if (selectedServerId == null) selectedServerId = server.id
    }

    fun deleteServer(id: String) {
        servers = servers.filterNot { it.id == id }
        if (selectedServerId == id) selectedServerId = servers.firstOrNull()?.id
    }

    private fun <T> read(json: String?, type: java.lang.reflect.Type): List<T> =
        if (json.isNullOrBlank()) emptyList() else runCatching { gson.fromJson<List<T>>(json, type) }.getOrDefault(emptyList())

    private companion object {
        const val KEY_ACCOUNTS = "accounts"
        const val KEY_SERVERS = "servers"
        const val KEY_ACCOUNT = "selected_account"
        const val KEY_SERVER = "selected_server"
        const val KEY_LAN = "share_on_lan"
        const val KEY_BUILD = "geyser_build"
    }
}
