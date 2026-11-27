/*
 * GeyserMobile JVM bridge.
 *
 * Android will not let an app exec() a program from its private storage, so the bundled JRE's bin/java cannot be
 * started as a child process. Instead the JVM is created inside the app process itself, the way Fold Craft Launcher
 * and PojavLauncher do it: this library dlopen()s the bundled libjvm.so and calls JNI_CreateJavaVM.
 *
 * Geyser's main() then runs on its own pthread. Its stdout/stderr are pointed at a log file first, because Geyser's
 * log4j console appender writes there and the app shows that file to the player.
 */

#include <jni.h>
#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>

#define TAG "GeyserJvm"
#define MAX_OPTIONS 24
#define MAIN_STACK_BYTES (8 * 1024 * 1024)

typedef jint (*CreateJavaVMFn)(JavaVM **, void **, void *);

static char g_jre_dir[1024];
static char g_jar_path[1024];
static char g_data_dir[1024];
static char g_main_class[256];
static int g_heap_mb = 512;
static char g_log_path[1024];

/** Points the process's stdout/stderr at the log file, inheriting to everything the JVM prints. */
static void redirect_stdio(const char *path) {
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND, 0600);
    if (fd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "cannot open log %s", path);
        return;
    }
    dup2(fd, STDOUT_FILENO);
    dup2(fd, STDERR_FILENO);
    if (fd > STDERR_FILENO) {
        close(fd);
    }
}

static JavaVM *vm;

static void set_context_loader(JNIEnv *env, jobject loader) {
    jclass thread_class = (*env)->FindClass(env, "java/lang/Thread");
    jmethodID current = (*env)->GetStaticMethodID(env, thread_class, "currentThread", "()Ljava/lang/Thread;");
    jobject thread = (*env)->CallStaticObjectMethod(env, thread_class, current);
    jmethodID setter = (*env)->GetMethodID(env, thread_class, "setContextClassLoader", "(Ljava/lang/ClassLoader;)V");
    (*env)->CallVoidMethod(env, thread, setter, loader);
}

static void run_geyser(JNIEnv *env) {
    /* Build a class loader over the Geyser jar. -Djava.class.path alone does not populate the app loader when the
     * VM is embedded, because no launcher parsed a -cp for it. */
    jclass file_class = (*env)->FindClass(env, "java/io/File");
    jmethodID file_ctor = (*env)->GetMethodID(env, file_class, "<init>", "(Ljava/lang/String;)V");
    jobject jar_file = (*env)->NewObject(env, file_class, file_ctor, (*env)->NewStringUTF(env, g_jar_path));
    jmethodID to_uri = (*env)->GetMethodID(env, file_class, "toURI", "()Ljava/net/URI;");
    jobject uri = (*env)->CallObjectMethod(env, jar_file, to_uri);
    jclass uri_class = (*env)->FindClass(env, "java/net/URI");
    jmethodID to_url = (*env)->GetMethodID(env, uri_class, "toURL", "()Ljava/net/URL;");
    jobject url = (*env)->CallObjectMethod(env, uri, to_url);

    jclass url_array_class = (*env)->FindClass(env, "[Ljava/net/URL;");
    jobjectArray urls = (*env)->NewObjectArray(env, 1, url_array_class, url);
    jclass loader_class = (*env)->FindClass(env, "java/net/URLClassLoader");
    jmethodID new_instance = (*env)->GetStaticMethodID(env, loader_class, "newInstance",
                                                       "([Ljava/net/URL;)Ljava/net/URLClassLoader;");
    jobject loader = (*env)->CallStaticObjectMethod(env, loader_class, new_instance, urls);

    if ((*env)->ExceptionCheck(env) || loader == NULL) {
        (*env)->ExceptionDescribe(env);
        __android_log_print(ANDROID_LOG_ERROR, TAG, "could not create the class loader");
        return;
    }
    set_context_loader(env, loader);

    jclass class_class = (*env)->FindClass(env, "java/lang/Class");
    jmethodID for_name = (*env)->GetStaticMethodID(env, class_class, "forName",
                                                   "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;");
    jclass main_class = (jclass) (*env)->CallStaticObjectMethod(env, class_class, for_name,
                                                                (*env)->NewStringUTF(env, g_main_class),
                                                                JNI_TRUE, loader);
    if ((*env)->ExceptionCheck(env) || main_class == NULL) {
        (*env)->ExceptionDescribe(env);
        __android_log_print(ANDROID_LOG_ERROR, TAG, "main class not found");
        return;
    }

    jmethodID main_method = (*env)->GetStaticMethodID(env, main_class, "main", "([Ljava/lang/String;)V");
    jclass string_class = (*env)->FindClass(env, "java/lang/String");
    char config[1200];
    snprintf(config, sizeof config, "%s/geyser/config.yml", g_data_dir);
    jobjectArray args3 = (*env)->NewObjectArray(env, 3, string_class, NULL);
    (*env)->SetObjectArrayElement(env, args3, 0, (*env)->NewStringUTF(env, "--nogui"));
    (*env)->SetObjectArrayElement(env, args3, 1, (*env)->NewStringUTF(env, "-c"));
    (*env)->SetObjectArrayElement(env, args3, 2, (*env)->NewStringUTF(env, config));

    (*env)->CallStaticVoidMethod(env, main_class, main_method, args3);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

/**
 * Loads every library in the given JRE directory by absolute path.
 *
 * An app runs in its own linker namespace, where LD_LIBRARY_PATH is ignored, so libjvm's DT_NEEDED entries
 * (libandroid-shmem.so, libandroid-spawn.so, libz.so.1, ...) cannot be found by soname. Loading them up front
 * registers them under their sonames, which is enough for the linker to satisfy libjvm's dependencies afterwards.
 */
static void preload_libs(const char *dir) {
    for (int pass = 0; pass < 2; pass++) {
        DIR *handle = opendir(dir);
        if (handle == NULL) {
            return;
        }
        struct dirent *entry;
        while ((entry = readdir(handle)) != NULL) {
            if (strncmp(entry->d_name, "lib", 3) != 0 || strstr(entry->d_name, ".so") == NULL) {
                continue;
            }
            char path[1400];
            snprintf(path, sizeof path, "%s/%s", dir, entry->d_name);
            // Failures are expected on the first pass (a library may need one loaded later in the listing)
            dlopen(path, RTLD_NOW | RTLD_GLOBAL);
        }
        closedir(handle);
    }
}

static void *java_main(void *unused) {
    redirect_stdio(g_log_path);

    char lib_dir[1200];
    snprintf(lib_dir, sizeof lib_dir, "%s/lib", g_jre_dir);
    preload_libs(lib_dir);
    snprintf(lib_dir, sizeof lib_dir, "%s/lib/server", g_jre_dir);
    preload_libs(lib_dir);

    char libjvm[1200];
    snprintf(libjvm, sizeof libjvm, "%s/lib/server/libjvm.so", g_jre_dir);
    void *handle = dlopen(libjvm, RTLD_NOW | RTLD_GLOBAL);
    if (handle == NULL) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "dlopen %s failed: %s", libjvm, dlerror());
        return NULL;
    }
    CreateJavaVMFn create_vm = (CreateJavaVMFn) dlsym(handle, "JNI_CreateJavaVM");
    if (create_vm == NULL) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "JNI_CreateJavaVM missing");
        return NULL;
    }

    JavaVMOption options[MAX_OPTIONS];
    memset(options, 0, sizeof options);
    static char buf[8][1200];
    int n = 0;
    snprintf(buf[0], sizeof buf[0], "-Djava.home=%s", g_jre_dir);
    snprintf(buf[1], sizeof buf[1], "-Djava.class.path=%s", g_jar_path);
    snprintf(buf[2], sizeof buf[2], "-Duser.home=%s/geyser", g_data_dir);
    snprintf(buf[3], sizeof buf[3], "-Djava.io.tmpdir=%s/geyser/tmp", g_data_dir);
    snprintf(buf[4], sizeof buf[4], "-Xmx%dm", g_heap_mb);
    options[n++].optionString = buf[0];
    options[n++].optionString = buf[1];
    options[n++].optionString = buf[2];
    options[n++].optionString = buf[3];
    options[n++].optionString = buf[4];
    options[n++].optionString = "-Dfile.encoding=UTF-8";
    options[n++].optionString = "-Dstdout.encoding=UTF-8";
    options[n++].optionString = "-Dstderr.encoding=UTF-8";
    options[n++].optionString = "-XX:+UseSerialGC";

    JavaVMInitArgs args;
    args.version = JNI_VERSION_1_6;
    args.nOptions = n;
    args.options = options;
    args.ignoreUnrecognized = JNI_TRUE;

    JNIEnv *env = NULL;
    jint rc = create_vm(&vm, (void **) &env, &args);
    if (rc != JNI_OK) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "JNI_CreateJavaVM failed: %d", rc);
        return NULL;
    }

    run_geyser(env);

    /* Geyser's non-daemon threads keep the VM alive; this thread just exits */
    __android_log_print(ANDROID_LOG_INFO, TAG, "geyser main returned");
    return NULL;
}

JNIEXPORT jboolean JNICALL
Java_com_sora_geysermobile_runtime_NativeJvm_nativeStart(JNIEnv *env, jclass clazz,
                                                         jstring jre_dir, jstring jar_path,
                                                         jstring data_dir, jint heap_mb,
                                                         jstring log_path, jstring main_class) {
    const char *jre = (*env)->GetStringUTFChars(env, jre_dir, NULL);
    const char *jar = (*env)->GetStringUTFChars(env, jar_path, NULL);
    const char *data = (*env)->GetStringUTFChars(env, data_dir, NULL);
    const char *log = (*env)->GetStringUTFChars(env, log_path, NULL);
    const char *main = (*env)->GetStringUTFChars(env, main_class, NULL);

    snprintf(g_jre_dir, sizeof g_jre_dir, "%s", jre);
    snprintf(g_jar_path, sizeof g_jar_path, "%s", jar);
    snprintf(g_data_dir, sizeof g_data_dir, "%s", data);
    snprintf(g_log_path, sizeof g_log_path, "%s", log);
    snprintf(g_main_class, sizeof g_main_class, "%s", main);
    g_heap_mb = heap_mb;

    (*env)->ReleaseStringUTFChars(env, jre_dir, jre);
    (*env)->ReleaseStringUTFChars(env, jar_path, jar);
    (*env)->ReleaseStringUTFChars(env, data_dir, data);
    (*env)->ReleaseStringUTFChars(env, log_path, log);
    (*env)->ReleaseStringUTFChars(env, main_class, main);

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, MAIN_STACK_BYTES);
    pthread_t thread;
    if (pthread_create(&thread, &attr, java_main, NULL) != 0) {
        pthread_attr_destroy(&attr);
        return JNI_FALSE;
    }
    pthread_attr_destroy(&attr);
    pthread_detach(thread);
    return JNI_TRUE;
}
