# 间歇泉 GeyserMobile

一个**单 APK、装完即用**的安卓版 Geyser：手机上的我的世界基岩版可以连任意 Java 服务器，账号支持离线 / 正版（微软）/ LittleSkin 等 Yggdrasil 外置登录。

不需要 Termux，不需要 root。

## 工作原理

```
我的世界基岩版（本机，26.59 及以前）
   ↓ UDP 127.0.0.1:19132（RakNet）
我的世界基岩版（本机，26.60 起）
   ↓ TCP 127.0.0.1:19132（NetherNet 信令）+ UDP 19133（WebRTC 媒体）
App 内嵌 JVM 里的 Geyser（改了传输层和认证层）
   ↓ TCP
Java 服务器
```

两套传输同时开着（`transport: both`）：新版客户端只认 NetherNet，老版只认 RakNet，关掉任何一个都会有一批客户端连不上。

APK 里打包了 Android 版 OpenJDK 21 和 Geyser，首次启动解压到应用私有目录，之后以子进程方式运行 `jre/bin/java -jar geyser.jar`。

### 为什么要改 Geyser

| 问题 | 上游行为 | 本仓库的做法 |
|---|---|---|
| 基岩传输 | Geyser 2.12 默认 NetherNet（WebRTC），`libdatachannel-java` 的原生库没有 Android 版 | 自己用 NDK 编一份 `libdatachannel-java.so` 放进 `jniLibs`，并开 `transport: both`（见下） |
| 账号 | 只支持 `online`/`offline`/`floodgate`，外置登录无法实现 | 新增 `auth-type: external`：账号由 App 认证后写入 `external-auth.json`，Geyser 只负责登录 |
| 会话校验 | 写死 `sessionserver.mojang.com` | 外置账号通过自定义 `SessionService` 走服务商的 Yggdrasil 会话服务器 |

补丁集中在四处：`api/.../AuthType.java`、`GeyserConfig.java`（`Transport` 与 `JavaConfig`）、`GeyserImpl.java`（跳过 NetherNet）、`GeyserSession.java` + `session/auth/External*.java`。

## 目录

| 路径 | 内容 |
|---|---|
| `app/` | Android 应用（Kotlin + Compose Material 3） |
| `geyser-fork/` | 打过补丁的 Geyser 源码 |
| `launcher/jvmexec.c` | 备用 JVM 启动器（见下） |
| `app/src/main/assets/jre.zip` | 裁剪后的 Android OpenJDK 21（arm64） |
| `app/src/main/assets/geyser.jar` | 补丁版 Geyser standalone |
| `app/src/main/jniLibs/arm64-v8a/libdatachannel-java.so` | 自编的 NetherNet WebRTC 原生库（mbedTLS + libjuice + usrsctp） |
| `scripts/build-libdatachannel-android.sh` | 上述原生库的可复现构建脚本 |

## 构建

需要 JDK 21、Android SDK 35（`local.properties` 里的 `sdk.dir`），以及 Geyser 的两个 submodule。

```bash
# 1. 拉上游源码并打补丁（补丁只含我们改的功能代码，不含构建调整）
git clone --filter=blob:none https://github.com/GeyserMC/Geyser geyser-src
cd geyser-src
git submodule update --init core/src/main/resources/languages core/src/main/resources/mappings
git apply ../patches/geyser-mobile.patch
JAVA_HOME=/path/to/jdk21 ./gradlew :standalone:shadowJar
cp bootstrap/standalone/build/libs/Geyser-Standalone.jar ../app/src/main/assets/geyser.jar

# 2. APK
cd ..
./gradlew :app:assembleRelease
```

## NetherNet（基岩 26.60 起唯一支持的传输）

基岩 26.60 起客户端不再用 RakNet，改走 NetherNet（WebRTC + HTTP 信令）。Geyser 早就支持，但它依赖的
`dev.opencollab:libdatachannel-java-arch-detect` 里只有 Linux / macOS / Windows 的原生库，Android 上会报
`Cannot identify the JVM's libc`，所以只能自己编一份。

仓库里已经放好编译产物（`app/src/main/jniLibs/arm64-v8a/libdatachannel-java.so`），需要重编时：

```bash
ANDROID_NDK_ROOT=/path/to/android-ndk-r27d scripts/build-libdatachannel-android.sh
```

几个要点：

- **JNI 表是从 Java 类生成的**，所以原生库必须和 Geyser 打包的那个 `libdatachannel-java` 版本同源。
  脚本里 `LDS_COMMIT` 锁定了版本；CI 每次构建会比对 Geyser 的 `libs.versions.toml`，不一致会给出警告 annotation。
  版本对不上时 NetherNet 加载失败（Geyser 会打 `NetherNet will not start!`），RakNet 仍然可用。
- **TLS 用 mbedTLS 而不是 OpenSSL**：libdatachannel 两者都支持，而 mbedTLS 是纯 CMake，OpenSSL 的 Android 构建需要 make。
  需要额外打开 `MBEDTLS_SSL_DTLS_SRTP`（默认关着），脚本里已经处理。上游自己是在 Docker 里用 OpenSSL 编的。
- **加载方式**：`RuntimeManager` 给子进程加了
  `-Dlibdatachannel.native.datachannel-java.path=<nativeLibraryDir>/libdatachannel-java.so`。
  Java 侧先试 `System.loadLibrary`，失败后用这个属性 `System.load`，绕开 Android 把应用库排除在
  `java.library.path` 之外的问题。
- **端口**：RakNet 占 UDP `port`（19132），NetherNet 的内置信令占 TCP `port`（同一个 19132），
  WebRTC 媒体另占 UDP `webrtc-port`（19133）。信令不需要 HTTPS，`https.certificate` 为空时 scheme 就是 `http://`。
- **STUN**：默认开着，会去 STUN 服务器问自己的公网地址。局域网直连时走的是 host 候选，公网映射只作为额外候选。

## 选择代理（Geyser）版本

Geyser 每个版本只对应**一个 Java 版本 + 一段基岩版本**（源码原话：`We only ever support one version for Java Edition`），
所以「代理版本」实际上决定了玩家要用哪一版基岩客户端——基岩版不能像 Java 那样跨版本连。

| 代理版本 | Java | 基岩 |
|---|---|---|
| 内置版本（推荐） | 26.3 | 26.40 – 26.66（NetherNet + RakNet） |
| Geyser 2.9.5 | 1.21.11 | 1.21.130 – 26.10 |
| Geyser 2.7.2 | 1.21.5 | 1.21.90 |
| Geyser 2.4.4 | 1.21 | 1.20.80 – 1.21.44 |
| Geyser 2.1.0 | 1.19.4 | 1.19.40 – 1.19.81 |

- 只有内置版本带本仓库的补丁：双传输（NetherNet/RakNet）和离线/正版/外置三种登录。
  官方版本只认 online/offline，选外置账号启动会被直接拒绝并给出提示。
- 官方版本按需从 Geyser 自己的构建服务下载（`download.geysermc.org`，带 sha256 校验），缓存后不再重复下载。
- 这些 Java/基岩版本是从各自 jar 的 `GameProtocol` / `MinecraftCodec` 里读出来的，不是猜的。

## 老版本 Java 服务器（ViaProxy）

Geyser 只按一个 Java 协议版本说话（当前是 26.3），所以连 1.18.2 这类老服务器时握手直接被拒。App 里的
「Java 服务器 → Java 版本」就是为这个准备的：选了具体版本后，启动时会先用同一个 JRE 拉起
[ViaProxy](https://github.com/ViaVersion/ViaProxy)（ViaVersion 官方的独立代理，内含 ViaBackwards/ViaRewind），
Geyser 连本机的 `127.0.0.1:25568`，ViaProxy 再按选定的版本连真正的服务器。

- 默认「直接连接」，不经过代理；只有显式选了版本才会启动它。
- jar 不塞进 APK（47MB，多数人用不上）：第一次选老版本时按需下载到私有目录，带 sha256 校验；
  GitHub 的下载 CDN 在部分网络下不通，会退到 `gh-proxy.com` 镜像。
- 用的是 ViaProxy 的主类而不是 `-jar`：jar 里的 `Launcher-Agent-Class` 在本 App 的 JVM 上加载失败
  （`error loading java agent`），走 `-cp` 方式启动完全一样。
- 已经验证：Geyser → ViaProxy → 一个本地 1.18.2 服务端，Bedrock 端 ping 回来的 MOTD 正确变成那台服务器的 MOTD。

## 自动跟随 Geyser 更新

`.github/workflows/build.yml` 每天查一次 Geyser 的 `master` 提交：

- 没变化 → 跳过；
- 有新提交 → 拉源码、打补丁、编 Geyser、编 APK、发 Release（tag 形如 `geyser-1db6e73`），
  并把新提交写进 `geyser-version.txt`。

之所以盯 master 而不是 tag：**Geyser 仓库没有 git tag**，官方 `latest` 构建也是从 master 出的。

如果上游改了 `patches/geyser-mobile.patch` 涉及的文件，`git apply` 会失败，构建变红——这时把补丁更新一下即可。
工作流也支持手动触发（Actions → Build APK → Run workflow，可勾选 force 强制重建）。

签名：在仓库 Secrets 里配置 `KEYSTORE_BASE64`（release keystore 的 base64）、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、
`KEY_PASSWORD`，否则 CI 用 debug 签名——那样每次构建签名不同，用户升级时必须先卸载。

`jre.zip` 的生成方式见 `tools/build_jre_zip.py` 的文档注释：以 Termux 的 `openjdk-21` 为基础，去掉 jmods/demo/include/man，
补上它链接的四个 Termux 库（`libz.so.1`、`libandroid-shmem.so`、`libandroid-spawn.so`、`libc++_shared.so`），
并把 `lib/security/cacerts` 换成一个真实的信任库（Termux 包里那个是指向自身路径的符号链接）。

## 状态：已在真机跑通（不需要 root）

验证结果（Mi 10 / Android 13）：

| 项目 | 结果 |
|---|---|
| 启动代理 | ✅ `Started Geyser on UDP port 19132`，约 5 秒 |
| 基岩端可达（RakNet，26.59 及以前） | ✅ 本机与局域网都有 RakNet 应答，MOTD 透传 Java 服 |
| NetherNet 启动 | ✅ `Built-in signaling started on http://0.0.0.0:19132, with NetherNet on UDP port 19133`；TCP 19132、UDP 19132/19133 都已监听 |
| NetherNet 信令探测 | ✅ 用 Geyser 自带的 `NetherNetHTTPClientSignaling.probe` 拿到 MOTD（`transportLayer=2`） |
| WebRTC / DTLS / SCTP | ✅ 设备内起一对 `PeerConnection` 互通：ICE 完成、数据通道打开、消息送达 |
| 真机 26.60+ 客户端进服 | ✅ 项目主人用真实新版客户端实测通过（自造客户端过不了正版令牌校验，这条路测不到这一步） |
| 停止 | ✅ 点击「停止」后进程退出、端口释放 |
| root | ❌ 不需要 |

## 三个坑和解法（换手机/升级时最容易再踩）

1. **`targetSdk` 必须是 28。** 安卓 10 起禁止应用 exec 自己数据目录里的文件，但这条限制**只对 targetSdk ≥ 29 生效**。
   Termux 能跑 Java 就是因为它 targetSdk 是 28。targetSdk 一升到 33，`bin/java` 立刻变成
   `error=13, Permission denied`。
2. **子进程的库搜索路径。** 应用进程的 linker 命名空间不读 `LD_LIBRARY_PATH` 里的私有目录，
   `libjvm.so` 会报 `library "libandroid-shmem.so" not found`。解法：把 JRE 依赖的几个 Termux 库同时放进
   `jniLibs`，并把 `nativeLibraryDir` 加进 `LD_LIBRARY_PATH`。
3. **`libz.so.1` 的 soname。** Termux 的 `libzip.so`/`libjli.so` 依赖 `libz.so.1`，而 AGP 只打包 `lib*.so`。
   打包时把这两个 .so 里的 `DT_NEEDED` 字符串就地改成 `libz.so`，让它们用系统自带的 zlib。

## 备用方案 `launcher/jvmexec.c` 与 `jni/jvmbridge.c`

如果将来某个系统版本连 targetSdk 28 也禁止 exec，还有两条备用路径（都保留在仓库里）：

- `jni/jvmbridge.c`：在应用进程内用 JNI 创建 JVM（FCL/PojavLauncher 的做法）。
- `launcher/jvmexec.c`：打包成 native 库的独立启动器，dlopen `libjvm.so` 后建 VM。

两者在真机上都会在 Geyser 用到 `java.util.zip` 时被 JIT 弄崩（bionic 报 `Pointer tag ... truncated` 后 abort，
换 Pojav 的 JRE 17 也一样），所以**默认走 `bin/java` 子进程**。哪天需要启用它们，必须先解决这个崩溃。

## 已知限制

- **正版登录走官方启动器的 client id**（`00000000402b5328`，`login.live.com` 老式设备码流程）。原因是
  Minecraft Services 只接受被 Mojang 批准过的 Azure 应用：自己注册的应用即使整条 OAuth → Xbox → XSTS 链都成功，
  最后一步 `login_with_xbox` 也会 403 `Invalid app registration`，要先去
  <https://aka.ms/mce-reviewappid> 提交应用 ID 等审核。想换成自己的应用，需要连同 OAuth 端点一起改回 Entra v2。
- 基岩版客户端本身必须已登录 Xbox 账号，这是 Geyser 的硬性要求，与 Java 账号无关。
- 只支持 arm64 设备；x86_64 需要另外一份 JRE，也还需要一份 x86_64 的 `libdatachannel-java.so`。
- Geyser 版本更新后需要重新同步 `geyser-fork/` 的补丁。
- NetherNet 已用真实 26.60+ 客户端验收通过。以后要复现验证，能自动化的部分止步于信令探测和设备内
  WebRTC/DTLS 互通：自造客户端过不了正版令牌校验（服务端 `validate-bedrock-login` 打开时要求 Xbox 令牌）。

## 关于本项目

这个仓库的全部代码与文档——App、Geyser 补丁、NetherNet 原生库构建、CI 流程和这份 README——都是由 **AI（Claude Code）**
在与项目主人的对话中完成的，人类负责提需求、决策和真机验收。
