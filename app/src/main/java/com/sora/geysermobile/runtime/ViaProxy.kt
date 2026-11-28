package com.sora.geysermobile.runtime

import com.sora.geysermobile.data.JavaVersions
import com.sora.geysermobile.data.Server
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Runs ViaProxy in front of a Java server that is older than the protocol Geyser speaks.
 *
 * Geyser is built against one Java protocol version, so a 1.18.2 server rejects its handshake outright. ViaProxy
 * (the standalone proxy from the ViaVersion project) translates between them: Geyser connects to this process as if
 * it were the server, and this process connects to the real one speaking the version picked for that server.
 *
 * The jar is not bundled — it is 47 MB and most players never need it — so it is downloaded on first use into the
 * app's private directory, checked against a pinned digest, and started with the same bundled JRE as Geyser.
 */
class ViaProxy(
    private val jreDir: File,
    private val directory: File,
    private val nativeLibraryDir: String,
    private val log: (String) -> Unit,
) {

    private val jarFile = File(directory, "ViaProxy.jar")
    private var process: Process? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        // The release asset comes off a CDN that can stall for a while on a phone connection
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    /** Where Geyser should connect while this is running. */
    val port: Int get() = LOCAL_PORT

    fun isRunning(): Boolean = process?.isAlive == true

    /**
     * Downloads the jar if this install does not have it yet. Blocking: [RuntimeManager.start] runs on its own
     * worker thread, and a first use has to finish the download before Geyser can be pointed at it.
     */
    fun prepare(onProgress: (Int) -> Unit = {}): Boolean {
        if (jarFile.isFile && digest(jarFile) == SHA256) return true
        directory.mkdirs()
        log("首次使用老版本兼容，正在下载 ViaProxy（约 47MB）…")
        val part = File(directory, "ViaProxy.jar.part")
        for ((index, url) in DOWNLOAD_URLS.withIndex()) {
            if (index > 0) log("直连失败，改用镜像（${index + 1}/${DOWNLOAD_URLS.size}）…")
            try {
                part.delete()
                download(url, part, onProgress)
            } catch (e: Exception) {
                log("下载失败：${e.message}")
                continue
            }
            val actual = digest(part)
            if (actual != SHA256) {
                log("下载校验失败（sha256=$actual）")
                part.delete()
                continue
            }
            if (jarFile.exists()) jarFile.delete()
            if (!part.renameTo(jarFile)) {
                part.copyTo(jarFile, overwrite = true)
                part.delete()
            }
            log("ViaProxy 已就绪")
            return true
        }
        part.delete()
        log("ViaProxy 下载失败，请检查网络后重试")
        return false
    }

    /**
     * Starts the proxy and waits until it accepts connections. Returns false (with the reason in the log) when it
     * exits early or never binds.
     */
    fun start(server: Server, version: String): Boolean {
        stop()
        val command = mutableListOf(
            File(jreDir, "bin/java").absolutePath,
            "-Xmx256m",
            "-Djava.awt.headless=true",
            "-Dfile.encoding=UTF-8",
            // The main class is named instead of using -jar: the jar's Launcher-Agent-Class cannot be loaded by
            // the JVM this app ships ("error loading java agent"), and the classpath form starts it the same way.
            "-cp", jarFile.absolutePath,
            "net.raphimc.viaproxy.ViaProxy",
            "cli",
            "--bind-address", "127.0.0.1:$LOCAL_PORT",
            "--target-address", "${server.address}:${server.port}",
            // Geyser already authenticated the player; ViaProxy only translates the protocol
            "--auth-method", "NONE",
            "--log-ips", "false",
        )
        if (version != JavaVersions.AUTO) {
            command += listOf("--target-version", version)
        }

        val started = try {
            ProcessBuilder(command)
                .directory(directory)
                .redirectErrorStream(true)
                .apply {
                    environment()["LD_LIBRARY_PATH"] = listOf(
                        File(jreDir, "lib").absolutePath,
                        File(jreDir, "lib/server").absolutePath,
                        nativeLibraryDir,
                    ).joinToString(":")
                }
                .start()
        } catch (e: IOException) {
            log("ViaProxy 启动失败：${e.message}")
            return false
        }
        process = started
        Thread({
            started.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    // ViaProxy colours its console; the log view shows plain text
                    log("ViaProxy | " + stripAnsiSequences(line))
                    if (ONLINE_MODE_KICK in line) {
                        log(
                            "提示：这台 Java 服开了正版/外置验证，ViaProxy 没法替玩家完成登录，" +
                                "所以老版本 + 需要验证的服务器要在这个服上装 ViaVersion（服务端），" +
                                "或者改用微软账号并让 ViaProxy 自己登录。",
                        )
                    }
                }
            }
        }, "viaproxy-log").apply { isDaemon = true }.start()

        // It binds before its version mappings are loaded, and a connection in between is refused, so give it a
        // moment after the port answers before letting Geyser in.
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            if (!started.isAlive) {
                log("ViaProxy 提前退出（code=${runCatching { started.exitValue() }.getOrDefault(-1)}）")
                process = null
                return false
            }
            if (canConnect()) {
                Thread.sleep(3_000)
                return true
            }
            Thread.sleep(250)
        }
        log("ViaProxy 启动超时：${LOCAL_PORT} 端口没有就绪")
        stop()
        return false
    }

    fun stop() {
        val current = process ?: return
        process = null
        current.destroy()
        Thread {
            if (!current.waitFor(5, TimeUnit.SECONDS)) current.destroyForcibly()
        }.apply { isDaemon = true }.start()
    }

    private fun canConnect(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", LOCAL_PORT), 500) }
        true
    } catch (e: IOException) {
        false
    }

    private fun download(url: String, target: File, onProgress: (Int) -> Unit) {
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("响应为空")
            val total = body.contentLength()
            target.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var written = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        written += read
                        if (total > 0) onProgress((written * 100 / total).toInt())
                    }
                }
            }
        }
    }

    private fun digest(file: File): String {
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

    private fun stripAnsiSequences(text: String): String {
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

    private companion object {
        /**
         * Pinned to a release, not "latest": the digest below belongs to this exact file, and a silent upgrade
         * would change how the proxy translates without anyone looking.
         */
        const val RELEASE_URL = "https://github.com/ViaVersion/ViaProxy/releases/download/v3.4.14/ViaProxy-3.4.14.jar"
        const val SHA256 = "2894bbfb2f4342f8fde887af6c689313efd5b0e46a8006775eea0e21e2948ab5"
        const val LOCAL_PORT = 25568

        /** The line ViaProxy prints when the target server wants a login it cannot do with auth-method NONE. */
        const val ONLINE_MODE_KICK = "is in online mode and requires a valid authentication mode"

        /**
         * GitHub's release CDN is unreachable from some networks while github.com itself answers, so the download
         * is tried directly first and through a mirror after. The digest still decides what is accepted.
         */
        val DOWNLOAD_URLS = listOf(RELEASE_URL, "https://gh-proxy.com/$RELEASE_URL")
    }
}
