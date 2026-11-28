package com.sora.geysermobile.runtime

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sora.geysermobile.data.Account
import com.sora.geysermobile.data.AuthKind
import com.sora.geysermobile.data.GeyserBuild
import com.sora.geysermobile.data.JavaVersions
import com.sora.geysermobile.data.LOCAL_PORT
import com.sora.geysermobile.data.Server
import com.sora.geysermobile.data.geyserBuildFor
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Owns the bundled JVM and the Geyser process.
 *
 * Everything lives under the app's private files directory: the JRE is extracted from assets once, Geyser's config and
 * the account file are rewritten on every start, and the JVM is started as a child process. Android allows executing
 * binaries from app-private storage on every version this app targets, and running the real `bin/java` means
 * `java.home` is derived from its own path, so no launcher shim is needed.
 */
class RuntimeManager(private val context: Context) {

    val dataDir = File(context.filesDir, "runtime")
    val jreDir = File(dataDir, "jre")
    private val geyserDir = File(dataDir, "geyser")
    private val jarFile = File(geyserDir, "geyser.jar")
    private val configFile = File(geyserDir, "config.yml")
    private val authFile = File(geyserDir, "external-auth.json")
    private val installedMarker = File(dataDir, ".installed")

    private var process: Process? = null

    /** Geyser builds taken from Geyser's own build service, kept between starts. */
    private val buildsDir = File(dataDir, "geyser-builds")
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    /** Only runs when the selected server asks for an older Java version than Geyser speaks. */
    private val viaProxy = ViaProxy(
        jreDir = jreDir,
        directory = File(dataDir, "viaproxy"),
        nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
        log = ::appendLog,
    )

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /**
     * True once the JRE and Geyser jar have been unpacked by *this* build of the app. The marker holds the asset
     * version so an update that changes the bundled runtime unpacks again instead of running the old one.
     */
    fun isInstalled(): Boolean =
        installedMarker.isFile &&
            installedMarker.readText().trim() == ASSET_VERSION &&
            File(jreDir, "bin/java").isFile &&
            jarFile.isFile

    /**
     * Unpacks assets/jre.zip and assets/geyser.jar. Called on first start and after an app update.
     *
     * @param onProgress called with a human readable step and a 0..100 value
     */
    suspend fun install(onProgress: (String, Int) -> Unit = { _, _ -> }) = withContext(Dispatchers.IO) {
        dataDir.mkdirs()
        geyserDir.mkdirs()

        // A build that carries a new runtime must not keep running the old one, and the marker alone does not
        // replace the files: drop both halves so the extraction below rebuilds a coherent pair.
        val installedVersion = if (installedMarker.isFile) installedMarker.readText().trim() else null
        if (installedVersion != ASSET_VERSION) {
            jarFile.delete()
            jreDir.deleteRecursively()
        }

        if (!File(jreDir, "bin/java").isFile) {
            onProgress("正在解压运行环境（约 60 秒）", 0)
            jreDir.deleteRecursively()
            jreDir.mkdirs()
            unpackJre { percent -> onProgress("正在解压运行环境", percent) }
        }

        if (!jarFile.isFile) {
            onProgress("正在释放代理组件", 90)
            context.assets.open("geyser.jar").use { input ->
                jarFile.outputStream().use { output -> input.copyTo(output) }
            }
        }

        installedMarker.parentFile?.mkdirs()
        installedMarker.writeText(ASSET_VERSION)
        onProgress("准备完成", 100)
    }

    private fun unpackJre(onProgress: (Int) -> Unit) {
        context.assets.open("jre.zip").use { raw ->
            ZipInputStream(raw.buffered()).use { zip ->
                var count = 0
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val target = File(jreDir, entry.name)
                    // Zip entry names come from our own asset, but never let one escape the directory
                    if (!target.canonicalPath.startsWith(jreDir.canonicalPath + File.separator)) {
                        throw IOException("不安全的压缩包路径: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().use { out -> zip.copyTo(out) }
                        // The bundled JVM has to be runnable; zip carries no permission bits
                        if (entry.name.startsWith("bin/") || entry.name.endsWith(".so") ||
                            entry.name.endsWith(".so.1") || entry.name.endsWith("jspawnhelper") ||
                            entry.name.endsWith("/jexec")
                        ) {
                            target.setExecutable(true, true)
                        }
                    }
                    zip.closeEntry()
                    if (++count % 40 == 0) {
                        onProgress(minOf(89, count / 25))
                    }
                }
            }
        }
        File(jreDir, "bin").listFiles()?.forEach { it.setExecutable(true, true) }
    }

    /** Writes config.yml and external-auth.json, then starts the JVM. */
    @Synchronized
    fun start(
        server: Server,
        account: Account,
        shareOnLan: Boolean,
        geyserBuildId: String = GeyserBuild.BUILTIN,
        heapMb: Int = 512,
    ): Boolean {
        if (process != null) return false
        if (!isInstalled()) throw IllegalStateException("运行环境还没有准备好")

        val build = geyserBuildFor(geyserBuildId)
        // An official build knows online and offline only: the external (Yggdrasil) login is one of our patches.
        if (!build.isBuiltin && account.kind == AuthKind.YGGDRASIL) {
            appendLog("${build.label} 不支持外置登录，请在服务器设置里改用内置版本，或换成正版/离线账号")
            return false
        }
        val authType = when {
            build.isBuiltin -> "external"
            account.kind == AuthKind.MICROSOFT -> "online"
            else -> "offline"
        }
        val activeJar = if (build.isBuiltin) {
            jarFile
        } else {
            appendLog("使用 ${build.label}：${build.javaVersion}，${build.bedrockVersions}")
            ensureBuildJar(build) ?: return false
        }

        // A server older than the protocol Geyser speaks is reached through ViaProxy, which translates for it
        val javaAddress: String
        val javaPort: Int
        val javaVersion = server.javaVersion
        if (javaVersion != null) {
            appendLog("老版本兼容：以 ${JavaVersions.labelFor(javaVersion)} 连接，经由 ViaProxy 转发")
            if (!viaProxy.prepare { percent -> appendLog("下载 ViaProxy $percent%") }) return false
            if (!viaProxy.start(server, javaVersion)) return false
            javaAddress = "127.0.0.1"
            javaPort = viaProxy.port
            appendLog("ViaProxy 已在 127.0.0.1:$javaPort 就绪")
        } else {
            javaAddress = server.address
            javaPort = server.port
        }

        writeConfig(server, shareOnLan, javaAddress, javaPort, build, authType)
        writeAccount(account)
        File(geyserDir, "tmp").mkdirs()
        _log.value = emptyList()

        val javaCommand = listOf(
            File(jreDir, "bin/java").absolutePath,
            "-Xmx${heapMb}m",
            "-XX:+UseSerialGC",
            "-Dfile.encoding=UTF-8",
            "-Duser.home=${geyserDir.absolutePath}",
            "-Djava.io.tmpdir=${geyserDir.absolutePath}/tmp",
            // libdatachannel's Java binding first tries System.loadLibrary, then falls back to this property.
            // Android keeps app libraries out of the JVM's default search path, so the fallback is the reliable one.
            "-Dlibdatachannel.native.datachannel-java.path=" +
                File(context.applicationInfo.nativeLibraryDir, "libdatachannel-java.so").absolutePath,
            "-jar", activeJar.absolutePath,
            "--nogui",
            "-c", configFile.absolutePath,
        )

        // Normally the bundled bin/java is started as a plain child process: it behaves exactly like the JVM does in
        // a terminal. That is allowed because the app targets API 28 (Android 10+ only blocks exec() from the app's
        // home directory for apps targeting 29 and up).
        //
        // The two fallbacks exist for devices where that exec is still refused: running bin/java through su, and
        // creating the JVM inside this process through libjvmbridge.so.
        // The JVM's own native libraries live in the JRE; the few Termux support libraries it links against are
        // packaged both there and as jniLibs, because the app linker namespace only searches the latter.
        val libraryPath = listOf(
            File(jreDir, "lib").absolutePath,
            File(jreDir, "lib/server").absolutePath,
            context.applicationInfo.nativeLibraryDir,
        ).joinToString(":")

        appendLog("启动: ${server.address}:${server.port}，账号 ${account.name}（${account.subtitle}）")

        val direct = ProcessBuilder(javaCommand).directory(geyserDir).redirectErrorStream(true)
        direct.environment()["LD_LIBRARY_PATH"] = libraryPath

        var started: Process? = null
        try {
            started = direct.start()
        } catch (e: IOException) {
            appendLog("直接启动被系统拒绝（${e.message}），改用备用方式")
            if (isRootAvailable()) {
                val uid = android.os.Process.myUid()
                val script = buildString {
                    append("cd \"").append(geyserDir.absolutePath).append("\" && ")
                    append("LD_LIBRARY_PATH=\"").append(libraryPath).append("\" ")
                    append(javaCommand.joinToString(" ") { "\"$it\"" })
                    // Geyser rewrites its config and logs as root; hand them back so the app can overwrite them
                    append("; chown -R ").append(uid).append(":").append(uid)
                    append(" \"").append(dataDir.absolutePath).append("\"")
                }
                started = runCatching {
                    ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
                }.getOrNull()
            }
            if (started == null) {
                return startInProcess(heapMb)
            }
        }
        val proc = started ?: return false
        process = proc
        _running.value = true

        Thread({
            proc.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { appendLog(it.trimEnd()) }
            }
            val exit = runCatching { proc.waitFor() }.getOrDefault(-1)
            val wasStopped = process !== proc
            process = null
            _running.value = false
            appendLog(if (wasStopped) "已停止" else "进程退出（code=$exit）")
        }, "geyser-log").apply { isDaemon = true }.start()

        return true
    }

    @Synchronized
    fun stop() {
        // Its process outlives the JVM it was started for otherwise, and the next start would fail to bind
        viaProxy.stop()
        val current = process
        if (current != null) {
            appendLog("正在停止…")
            current.destroy()
            Thread {
                if (!current.waitFor(5, TimeUnit.SECONDS)) current.destroyForcibly()
            }.apply { isDaemon = true }.start()
            return
        }
        if (_running.value) {
            // The JVM lives in this process, so the only clean way out is to end it
            appendLog("正在停止…")
            _running.value = false
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    /** Last resort: create the JVM inside this process through libjvmbridge.so. */
    private fun startInProcess(heapMb: Int): Boolean {
        val consoleLog = File(geyserDir, "console.log")
        consoleLog.delete()
        if (!NativeJvm.load()) {
            appendLog("启动失败: 无法加载 JVM 桥接库")
            return false
        }
        val ok = NativeJvm.nativeStart(
            jreDir.absolutePath,
            jarFile.absolutePath,
            dataDir.absolutePath,
            heapMb,
            consoleLog.absolutePath,
            MAIN_CLASS,
        )
        if (!ok) {
            appendLog("启动失败: JVM 未能创建")
            return false
        }
        appendLog("已在应用进程内启动 JVM")
        _running.value = true
        tailConsoleLog(consoleLog)
        return true
    }

    /** Follows the console log the in-process JVM writes to. */
    private fun tailConsoleLog(file: File) {
        Thread({
            val buffer = StringBuilder()
            while (_running.value) {
                runCatching {
                    if (file.isFile) {
                        val text = file.readText()
                        if (text.length < buffer.length) buffer.setLength(0)  // truncated on restart
                        val fresh = text.substring(buffer.length)
                        if (fresh.isNotEmpty()) {
                            buffer.append(fresh)
                            fresh.lineSequence().filter { it.isNotBlank() }.forEach { appendLog(it.trimEnd()) }
                        }
                    }
                }
                Thread.sleep(400)
            }
        }, "console-tail").apply { isDaemon = true }.start()
    }

    private var rootChecked = false
    private var rootAvailable = false

    /**
     * Whether su actually works. The first call may show the superuser prompt, so it must not run on the main
     * thread.
     */
    fun isRootAvailable(): Boolean {
        if (rootChecked) return rootAvailable
        rootChecked = true
        rootAvailable = runCatching {
            val probe = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val output = probe.inputStream.bufferedReader().readText()
            probe.waitFor(8, TimeUnit.SECONDS)
            val ok = output.contains("uid=0")
            if (!ok) appendLog("root 检测: su 返回「${output.trim().take(120)}」")
            ok
        }.getOrElse {
            appendLog("root 检测失败: ${it.message}")
            false
        }
        return rootAvailable
    }

    private fun writeConfig(
        server: Server,
        shareOnLan: Boolean,
        javaAddress: String,
        javaPort: Int,
        build: GeyserBuild,
        authType: String,
    ) {
        val address = if (shareOnLan) "0.0.0.0" else "127.0.0.1"
        // Only the keys this app changes are written; Geyser fills the rest with its defaults and rewrites the file.
        val yaml = if (build.isBuiltin) {
            """
            bedrock:
              address: $address
              port: $LOCAL_PORT
              # Bedrock 26.60+ dropped RakNet and only speaks NetherNet (WebRTC), while older clients only speak
              # RakNet, so both are served: RakNet keeps UDP 19132 and NetherNet's built-in signaling takes TCP
              # 19132, which leaves the WebRTC media port on the next one up.
              transport: both
              webrtc-port: ${LOCAL_PORT + 1}
            java:
              address: $javaAddress
              port: $javaPort
              auth-type: $authType
              external-auth-file: external-auth.json
            gameplay:
              server-name: 间歇泉
            """.trimIndent()
        } else {
            // An official build reads "java" on the versions we offer, and "remote" on the oldest ones; it ignores
            // the other key, and ignores ours (transport, external auth). Both are written so one config serves all.
            """
            bedrock:
              address: $address
              port: $LOCAL_PORT
              server-name: 间歇泉
            java:
              address: $javaAddress
              port: $javaPort
              auth-type: $authType
            remote:
              address: $javaAddress
              port: $javaPort
              auth-type: $authType
            gameplay:
              server-name: 间歇泉
            """.trimIndent()
        }
        configFile.writeText(yaml)
    }

    /**
     * Makes sure the jar for an official [build] is on disk, taking it from Geyser's build service, which is also
     * where the digest comes from. Returns the jar, or null when it could not be fetched.
     */
    private fun ensureBuildJar(build: GeyserBuild): File? {
        val target = File(buildsDir, "geyser-${build.id}.jar")
        if (target.isFile && target.length() > 1_000_000) return target
        buildsDir.mkdirs()
        appendLog("正在向 Geyser 官方构建服务查询 ${build.id}…")
        val meta = try {
            http.newCall(
                Request.Builder().url("$BUILDS_URL/${build.id}/builds").build(),
            ).execute().use { response ->
                if (!response.isSuccessful) {
                    appendLog("查询失败（HTTP ${response.code}）")
                    return null
                }
                JsonParser.parseString(response.body?.string().orEmpty()).asJsonObject
            }
        } catch (e: Exception) {
            appendLog("查询失败：${e.message}")
            return null
        }
        val newest = meta.getAsJsonArray("builds").lastOrNull()?.asJsonObject ?: return null
        val number = newest.get("build").asInt
        val download = newest.getAsJsonObject("downloads").getAsJsonObject("standalone")
        val sha256 = download.get("sha256")?.takeIf { !it.isJsonNull }?.asString
        val url = "$BUILDS_URL/${build.id}/builds/$number/downloads/standalone"

        appendLog("正在下载 Geyser ${build.id}（构建 $number）…")
        val part = File(buildsDir, "geyser-${build.id}.jar.part")
        try {
            http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) {
                    appendLog("下载失败（HTTP ${response.code}）")
                    return null
                }
                val body = response.body ?: return null
                val total = body.contentLength()
                part.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var written = 0L
                        var lastPercent = -10
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            written += read
                            if (total > 0) {
                                val percent = (written * 100 / total).toInt()
                                if (percent >= lastPercent + 10) {
                                    appendLog("下载 Geyser ${build.id} $percent%")
                                    lastPercent = percent
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            appendLog("下载失败：${e.message}")
            part.delete()
            return null
        }
        if (sha256 != null) {
            val actual = runCatching { sha256Of(part) }.getOrNull()
            if (actual != sha256) {
                appendLog("下载校验失败（sha256=$actual）")
                part.delete()
                return null
            }
        }
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        appendLog("Geyser ${build.id} 已就绪")
        return target
    }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun writeAccount(account: Account) {
        val json = JsonObject().apply {
            addProperty("name", account.name)
            account.uuid?.let { addProperty("uuid", it) }
            if (account.kind != AuthKind.OFFLINE) {
                account.accessToken?.let { addProperty("accessToken", it) }
            }
            account.joinUrl?.let { addProperty("joinUrl", it) }
        }
        authFile.writeText(json.toString())
        authFile.setReadable(false, false)
        authFile.setReadable(true, true)
    }

    private companion object {
        const val MAIN_CLASS = "org.geysermc.geyser.platform.standalone.GeyserStandaloneBootstrap"
        // Bump whenever assets/jre.zip or assets/geyser.jar changes so installed copies are replaced.
        const val ASSET_VERSION = "4"

        /** Geyser's own build service, where official builds and their digests live. */
        private const val BUILDS_URL = "https://download.geysermc.org/v2/projects/geyser/versions"
    }

    /** log4j writes ANSI colour sequences to the console; the log view shows plain text. */
    private fun stripAnsi(text: String): String {
        if (text.indexOf(27.toChar()) < 0) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.code == 27 && i + 1 < text.length && text[i + 1] == '[') {
                i += 2
                while (i < text.length && (text[i].isDigit() || text[i] == ';')) i++
                if (i < text.length) i++
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun appendLog(line: String) {
        val cleaned = stripAnsi(line).trimEnd()
        val current = _log.value
        val next = if (current.size > 800) {
            current.subList(current.size - 700, current.size) + cleaned
        } else {
            current + cleaned
        }
        _log.value = next
    }
}
