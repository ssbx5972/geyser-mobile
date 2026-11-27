package com.sora.geysermobile.runtime

/**
 * Runs the bundled JVM inside the app process.
 *
 * The app sandbox does not allow exec() from filesDir, so the JRE's bin/java cannot be a child process. Instead
 * libjvmbridge.so (packaged as a native library, which the app *is* allowed to load) dlopen()s the bundled
 * libjvm.so and creates the VM in-process, the same way Fold Craft Launcher and PojavLauncher do.
 */
object NativeJvm {

    @Volatile
    private var loaded = false

    fun load(): Boolean {
        if (loaded) return true
        loaded = runCatching { System.loadLibrary("jvmbridge") }.isSuccess
        return loaded
    }

    /**
     * Starts Geyser on a background thread inside the app process. Returns false if the bridge could not start.
     *
     * The JVM cannot be created twice in one process, so stopping Geyser means ending the process.
     */
    @JvmStatic
    external fun nativeStart(
        jreDir: String,
        jarPath: String,
        dataDir: String,
        heapMb: Int,
        logPath: String,
        mainClass: String,
    ): Boolean
}
