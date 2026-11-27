# 间歇泉 GeyserMobile

一个**单 APK、装完即用**的安卓版 Geyser：手机上的我的世界基岩版可以连任意 Java 服务器，账号支持离线 / 正版（微软）/ LittleSkin 等 Yggdrasil 外置登录。

不需要 Termux，不需要 root。

## 工作原理

```
我的世界基岩版（本机）
   ↓ UDP 127.0.0.1:19132（RakNet）
App 内嵌 JVM 里的 Geyser（改了传输层和认证层）
   ↓ TCP
Java 服务器
```

APK 里打包了 Android 版 OpenJDK 21 和 Geyser，首次启动解压到应用私有目录，之后以子进程方式运行 `jre/bin/java -jar geyser.jar`。

### 为什么要改 Geyser

| 问题 | 上游行为 | 本仓库的做法 |
|---|---|---|
| 基岩传输 | Geyser 2.12 默认 NetherNet（WebRTC），原生库没有 Android 版 | 新增 `transport: raknet`，纯 Java 网络栈 |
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
| 基岩端可达 | ✅ 本机与局域网都有 RakNet 应答，MOTD 透传 Java 服 |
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

- **正版登录需要自己的 Azure 应用 ID**：在 `gradle.properties` 里填 `msClientId=`，否则「正版」页签会提示未配置。
- 基岩版客户端本身必须已登录 Xbox 账号，这是 Geyser 的硬性要求，与 Java 账号无关。
- 只支持 arm64 设备；x86_64 需要另外一份 JRE。
- Geyser 版本更新后需要重新同步 `geyser-fork/` 的补丁。
