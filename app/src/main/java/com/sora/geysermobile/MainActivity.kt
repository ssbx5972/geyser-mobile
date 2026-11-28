package com.sora.geysermobile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Subject
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.sora.geysermobile.auth.MicrosoftAuth
import com.sora.geysermobile.auth.YggdrasilAuth
import com.sora.geysermobile.data.Account
import com.sora.geysermobile.data.AuthKind
import com.sora.geysermobile.data.GEYSER_BUILDS
import com.sora.geysermobile.data.JavaVersions
import com.sora.geysermobile.data.LOCAL_PORT
import com.sora.geysermobile.data.Server
import com.sora.geysermobile.ui.AppViewModel
import com.sora.geysermobile.ui.theme.GeyserMobileTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            GeyserMobileTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    AppRoot()
                }
            }
        }
    }
}

private enum class Tab(val label: String) { Connect("连接"), Accounts("账号"), Log("日志") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppRoot(vm: AppViewModel = viewModel()) {
    var tab by remember { mutableStateOf(Tab.Connect) }
    val running by vm.running.collectAsStateWithLifecycle()

    // The proxy runs in a foreground service; without notification permission on 13+ the player gets no
    // indication it is running, and the system shows no way to stop it.
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("间歇泉") },
                actions = {
                    if (running) {
                        AssistChip(
                            onClick = {},
                            label = { Text("运行中") },
                            leadingIcon = { Icon(Icons.Filled.Cloud, null, modifier = Modifier.size(16.dp)) },
                        )
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { entry ->
                    NavigationBarItem(
                        selected = tab == entry,
                        onClick = { tab = entry },
                        icon = {
                            Icon(
                                when (entry) {
                                    Tab.Connect -> Icons.Filled.PlayArrow
                                    Tab.Accounts -> Icons.Filled.AccountCircle
                                    Tab.Log -> Icons.Filled.Subject
                                },
                                contentDescription = null,
                            )
                        },
                        label = { Text(entry.label) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (tab) {
                Tab.Connect -> ConnectScreen(vm)
                Tab.Accounts -> AccountsScreen(vm)
                Tab.Log -> LogScreen(vm)
            }
        }
    }

    vm.error?.let { message ->
        AlertDialog(
            onDismissRequest = { vm.error = null },
            confirmButton = { TextButton(onClick = { vm.error = null }) { Text("知道了") } },
            title = { Text("出错了") },
            text = { Text(message) },
        )
    }
}

@Composable
private fun ConnectScreen(vm: AppViewModel) {
    val context = LocalContext.current
    val running by vm.running.collectAsStateWithLifecycle()
    var showServerDialog by remember { mutableStateOf(false) }
    var showServerPicker by remember { mutableStateOf(false) }
    var showBuildPicker by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (vm.preparing) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(vm.prepareMessage, style = MaterialTheme.typography.titleSmall)
                    LinearProgressIndicator(
                        progress = { vm.prepareProgress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "首次启动需要解压内置运行环境，只需一次",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            ListItem(
                headlineContent = { Text(vm.selectedServer?.label ?: "还没有服务器") },
                supportingContent = { Text(vm.selectedServer?.display ?: "点此添加一个 Java 服务器") },
                leadingContent = { Icon(Icons.Filled.Dns, null) },
                trailingContent = { TextButton(onClick = { showServerDialog = true }) { Text("管理") } },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.clickable { showServerPicker = true },
            )
            HorizontalDivider()
            ListItem(
                headlineContent = { Text(vm.selectedAccount?.name ?: "还没有账号") },
                supportingContent = { Text(vm.selectedAccount?.subtitle ?: "点此添加离线 / 正版 / 外置账号") },
                leadingContent = { Icon(Icons.Filled.AccountCircle, null) },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            )
        }

        Card(Modifier.fillMaxWidth()) {
            ListItem(
                headlineContent = { Text("允许局域网加入") },
                supportingContent = {
                    Text(
                        if (vm.shareOnLan) "同一 WiFi 下的其他设备也能连接这台手机"
                        else "只有这台手机上的我的世界能连接"
                    )
                },
                leadingContent = { Icon(Icons.Filled.Lan, null) },
                trailingContent = {
                    Switch(checked = vm.shareOnLan, onCheckedChange = { vm.updateShareOnLan(it) })
                },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            )
            HorizontalDivider()
            // Geyser binds one Java version to one range of Bedrock versions, so this also picks which Bedrock
            // client can join — the player has to match it.
            ListItem(
                headlineContent = { Text("代理版本") },
                supportingContent = {
                    Text("${vm.geyserBuild.javaVersion} · ${vm.geyserBuild.bedrockVersions}")
                },
                leadingContent = { Icon(Icons.Filled.Tune, null) },
                trailingContent = { TextButton(onClick = { showBuildPicker = true }) { Text(vm.geyserBuild.label) } },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.clickable { showBuildPicker = true },
            )
        }

        Button(
            onClick = { if (running) vm.stop() else vm.start() },
            modifier = Modifier.fillMaxWidth().height(56.dp),
        ) {
            Icon(if (running) Icons.Filled.Stop else Icons.Filled.PlayArrow, null)
            Spacer(Modifier.size(8.dp))
            Text(if (running) "停止" else "启动代理", style = MaterialTheme.typography.titleMedium)
        }

        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("进游戏怎么连", style = MaterialTheme.typography.titleSmall)
                Text(
                    "打开《我的世界》基岩版 → 游戏 → 服务器 → 添加服务器，" +
                        "地址填 127.0.0.1，端口 $LOCAL_PORT。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("server", "127.0.0.1"))
                    }) { Text("复制地址") }
                }
            }
        }

        Spacer(Modifier.height(4.dp))
    }

    if (showServerDialog) {
        ServerDialog(
            existing = vm.selectedServer,
            onDismiss = { showServerDialog = false },
            onSave = { vm.saveServer(it); showServerDialog = false },
        )
    }

    if (showServerPicker) {
        PickerDialog(
            title = "选择服务器",
            onDismiss = { showServerPicker = false },
            options = vm.servers.map { server ->
                val version = server.javaVersion?.let { "  ·  Java ${JavaVersions.labelFor(it)}" } ?: ""
                server.id to "${server.label}  ${server.display}$version"
            },
            onPick = { id -> vm.servers.firstOrNull { it.id == id }?.let(vm::selectServer); showServerPicker = false },
            onCreate = { showServerPicker = false; showServerDialog = true },
        )
    }

    if (showBuildPicker) {
        AlertDialog(
            onDismissRequest = { showBuildPicker = false },
            title = { Text("代理版本") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "Geyser 的每个版本只对应一个 Java 版本和一段基岩版本，换版本就等于换客户端：" +
                            "选老版本后，玩家必须用对应版本的基岩版才能进。只有内置版本支持外置（LittleSkin）登录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    GEYSER_BUILDS.forEach { build ->
                        TextButton(
                            onClick = {
                                vm.updateGeyserBuild(build.id)
                                showBuildPicker = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(
                                    (if (build.id == vm.geyserBuild.id) "✓ " else "") + build.label,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Text(
                                    "${build.javaVersion} · ${build.bedrockVersions}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showBuildPicker = false }) { Text("关闭") } },
        )
    }
}

@Composable
private fun AccountsScreen(vm: AppViewModel) {
    var showAdd by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (vm.accounts.isEmpty()) {
                item {
                    Text(
                        "还没有账号。离线账号不需要密码；正版账号走微软设备码登录；外置账号支持 LittleSkin 等 Yggdrasil 服务。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(vm.accounts, key = { it.id }) { account ->
                val selected = vm.selectedAccount?.id == account.id
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { vm.selectAccount(account) },
                    colors = CardDefaults.cardColors(
                        containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant
                    ),
                ) {
                    ListItem(
                        headlineContent = { Text(account.name) },
                        supportingContent = { Text(account.subtitle) },
                        leadingContent = { Icon(Icons.Filled.AccountCircle, null) },
                        trailingContent = {
                            IconButton(onClick = { vm.deleteAccount(account) }) {
                                Icon(Icons.Filled.Delete, "删除")
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                    )
                }
            }
        }

        ExtendedFloatingActionButton(
            onClick = { showAdd = true },
            icon = { Icon(Icons.Filled.Add, null) },
            text = { Text("添加账号") },
            modifier = Modifier.align(Alignment.BottomEnd).padding(24.dp),
        )
    }

    if (showAdd) {
        AddAccountDialog(onDismiss = { showAdd = false }, onSaved = { vm.saveAccount(it); showAdd = false })
    }
}

@Composable
private fun LogScreen(vm: AppViewModel) {
    val lines by vm.log.collectAsStateWithLifecycle()
    val state = rememberLazyListState()

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) state.scrollToItem(lines.lastIndex)
    }

    if (lines.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("还没有日志。启动代理后这里会显示 Geyser 的输出。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }

    LazyColumn(state = state, contentPadding = PaddingValues(12.dp), modifier = Modifier.fillMaxSize()) {
        items(lines) { line ->
            Text(
                line,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = if ("ERROR" in line) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/* ------------------------------- dialogs ------------------------------- */

@Composable
private fun ServerDialog(existing: Server?, onDismiss: () -> Unit, onSave: (Server) -> Unit) {
    var label by remember { mutableStateOf(existing?.label ?: "") }
    var address by remember { mutableStateOf(existing?.address ?: "") }
    var port by remember { mutableStateOf((existing?.port ?: 25565).toString()) }
    var javaVersion by remember { mutableStateOf(existing?.javaVersion) }
    var choosingVersion by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Java 服务器") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("备注名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    label = { Text("地址") },
                    placeholder = { Text("mc.example.com") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit) },
                    label = { Text("端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                // Geyser speaks one Java protocol version; anything older has to go through ViaProxy
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Java 版本", style = MaterialTheme.typography.labelMedium)
                        Text(
                            javaVersion?.let { JavaVersions.labelFor(it) } ?: "直接连接（默认）",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    TextButton(onClick = { choosingVersion = true }) { Text("更改") }
                }
                Text(
                    "只有老服务器（例如 1.18.2）才需要改这个：选了具体版本后，连接会先经过内置的 ViaProxy 转协议，首次使用需下载约 47MB。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = address.isNotBlank(),
                onClick = {
                    onSave(
                        Server(
                            id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                            label = label.ifBlank { address },
                            address = address.trim(),
                            port = port.toIntOrNull() ?: 25565,
                            javaVersion = javaVersion,
                        )
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )

    if (choosingVersion) {
        AlertDialog(
            onDismissRequest = { choosingVersion = false },
            title = { Text("Java 版本") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    JavaVersions.choices.forEach { (value, name) ->
                        TextButton(
                            onClick = {
                                javaVersion = value
                                choosingVersion = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (value == javaVersion) "✓ $name" else name,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosingVersion = false }) { Text("关闭") } },
        )
    }
}

@Composable
private fun PickerDialog(
    title: String,
    onDismiss: () -> Unit,
    options: List<Pair<String, String>>,
    onPick: (String) -> Unit,
    onCreate: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (options.isEmpty()) {
                    Text("列表还是空的", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                options.forEach { (id, label) ->
                    TextButton(onClick = { onPick(id) }, modifier = Modifier.fillMaxWidth()) {
                        Text(label, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onCreate) { Text("新建") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun AddAccountDialog(onDismiss: () -> Unit, onSaved: (Account) -> Unit) {
    var kind by remember { mutableStateOf(AuthKind.OFFLINE) }
    var offlineName by remember { mutableStateOf("") }

    // Yggdrasil
    var apiRoot by remember { mutableStateOf(YggdrasilAuth.presets.first().apiRoot) }
    var yggName by remember { mutableStateOf("") }
    var yggPassword by remember { mutableStateOf("") }

    // Microsoft
    var deviceCode by remember { mutableStateOf<MicrosoftAuth.DeviceCode?>(null) }
    var msBusy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加账号") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(kind == AuthKind.OFFLINE, { kind = AuthKind.OFFLINE }, { Text("离线") })
                    FilterChip(kind == AuthKind.MICROSOFT, { kind = AuthKind.MICROSOFT }, { Text("正版") })
                    FilterChip(kind == AuthKind.YGGDRASIL, { kind = AuthKind.YGGDRASIL }, { Text("外置") })
                }

                when (kind) {
                    AuthKind.OFFLINE -> {
                        OutlinedTextField(
                            value = offlineName,
                            onValueChange = { offlineName = it },
                            label = { Text("游戏内用户名") },
                            supportingText = { Text("服务器必须是离线模式") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    AuthKind.MICROSOFT -> {
                        Text(
                            "点击登录后，用浏览器打开 microsoft.com/link 输入显示的验证码。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        deviceCode?.let { code ->
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("验证码", style = MaterialTheme.typography.labelMedium)
                                    Text(code.userCode, style = MaterialTheme.typography.headlineMedium)
                                    Text(code.verificationUri, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        if (msBusy) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(20.dp))
                                Spacer(Modifier.size(12.dp))
                                Text("等待浏览器完成登录…", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    AuthKind.YGGDRASIL -> {
                        OutlinedTextField(
                            value = apiRoot,
                            onValueChange = { apiRoot = it },
                            label = { Text("API 根地址") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            YggdrasilAuth.presets.take(2).forEach { preset ->
                                AssistChip(
                                    onClick = { apiRoot = preset.apiRoot },
                                    label = { Text(preset.label) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = yggName,
                            onValueChange = { yggName = it },
                            label = { Text("邮箱 / 用户名") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = yggPassword,
                            onValueChange = { yggPassword = it },
                            label = { Text("密码") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                message?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            when (kind) {
                AuthKind.OFFLINE -> TextButton(
                    enabled = offlineName.isNotBlank(),
                    onClick = {
                        onSaved(Account(kind = AuthKind.OFFLINE, name = offlineName.trim()))
                    },
                ) { Text("保存") }

                AuthKind.MICROSOFT -> TextButton(
                    enabled = !msBusy,
                    onClick = {
                        msBusy = true
                        message = null
                        scope.launch {
                            try {
                                val code = MicrosoftAuth.requestDeviceCode()
                                deviceCode = code
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("code", code.userCode))
                                val account = MicrosoftAuth.awaitAccount(code)
                                onSaved(account)
                            } catch (e: Exception) {
                                message = e.message ?: "登录失败"
                            } finally {
                                msBusy = false
                            }
                        }
                    },
                ) { Text(if (deviceCode == null) "开始登录" else "等待中…") }

                AuthKind.YGGDRASIL -> TextButton(
                    enabled = yggName.isNotBlank() && yggPassword.isNotBlank(),
                    onClick = {
                        message = null
                        scope.launch {
                            try {
                                onSaved(YggdrasilAuth.login(apiRoot, yggName, yggPassword))
                            } catch (e: Exception) {
                                message = e.message ?: "登录失败"
                            }
                        }
                    },
                ) { Text("登录") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
