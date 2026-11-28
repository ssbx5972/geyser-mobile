package com.sora.geysermobile.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sora.geysermobile.GeyserApp
import com.sora.geysermobile.BuildConfig
import com.sora.geysermobile.auth.MicrosoftAuth
import com.sora.geysermobile.data.Account
import com.sora.geysermobile.data.AuthKind
import com.sora.geysermobile.data.Server
import com.sora.geysermobile.data.geyserBuildFor
import com.sora.geysermobile.runtime.ProxyService
import kotlinx.coroutines.launch

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as GeyserApp
    private val store = app.store
    private val runtime = app.runtime

    var accounts by mutableStateOf(store.accounts); private set
    var servers by mutableStateOf(store.servers); private set
    var selectedAccount by mutableStateOf(store.selectedAccount); private set
    var selectedServer by mutableStateOf(store.selectedServer); private set
    var shareOnLan by mutableStateOf(store.shareOnLan); private set
    var geyserBuild by mutableStateOf(geyserBuildFor(store.geyserBuildId)); private set

    var preparing by mutableStateOf(false); private set
    var prepareMessage by mutableStateOf(""); private set
    var prepareProgress by mutableStateOf(0f); private set
    var error by mutableStateOf<String?>(null)

    val running = runtime.running
    val log = runtime.log

    init {
        if (!runtime.isInstalled()) {
            // Unpack in the background so the first "start" is not a 60 second wait
            viewModelScope.launch { install() }
        }
    }

    private suspend fun install() {
        preparing = true
        try {
            runtime.install { message, percent ->
                prepareMessage = message
                prepareProgress = percent / 100f
            }
        } catch (e: Exception) {
            error = "运行环境解压失败：${e.message}"
        } finally {
            preparing = false
        }
    }

    fun refresh() {
        accounts = store.accounts
        servers = store.servers
        selectedAccount = store.selectedAccount
        selectedServer = store.selectedServer
        shareOnLan = store.shareOnLan
        geyserBuild = geyserBuildFor(store.geyserBuildId)
    }

    fun selectAccount(account: Account) {
        store.selectedAccountId = account.id
        refresh()
    }

    fun selectServer(server: Server) {
        store.selectedServerId = server.id
        refresh()
    }

    fun saveAccount(account: Account) {
        store.saveAccount(account)
        store.selectedAccountId = account.id
        refresh()
    }

    fun deleteAccount(account: Account) {
        store.deleteAccount(account.id)
        refresh()
    }

    fun saveServer(server: Server) {
        store.saveServer(server)
        store.selectedServerId = server.id
        refresh()
    }

    fun deleteServer(server: Server) {
        store.deleteServer(server.id)
        refresh()
    }

    fun updateShareOnLan(share: Boolean) {
        store.shareOnLan = share
        refresh()
    }

    fun updateGeyserBuild(id: String) {
        store.geyserBuildId = id
        refresh()
    }

    fun start() {
        val account = selectedAccount
        val server = selectedServer
        if (account == null) {
            error = "请先添加一个账号"
            return
        }
        if (server == null) {
            error = "请先添加一个 Java 服务器"
            return
        }
        viewModelScope.launch {
            if (!runtime.isInstalled()) install()
            if (!runtime.isInstalled()) return@launch
            // A premium token lives 24 hours; renew it before the server gets a chance to reject it
            val fresh = refreshIfExpiring(account) ?: return@launch
            if (fresh !== account) saveAccount(fresh)
            // Going through the service keeps the proxy alive once the activity is gone
            ProxyService.start(app)
        }
    }

    /** Returns the account to use, or null when the login has expired and the player has to sign in again. */
    private suspend fun refreshIfExpiring(account: Account): Account? {
        if (account.kind != AuthKind.MICROSOFT) return account
        if (account.refreshToken == null) return account
        if (account.expiresAt - System.currentTimeMillis() > 5 * 60_000L) return account
        return try {
            MicrosoftAuth.refresh(account)
        } catch (e: Exception) {
            error = "正版登录已过期，请在「账号」页重新登录：${e.message}"
            null
        }
    }

    fun stop() {
        ProxyService.stop(app)
        runtime.stop()
    }
}
