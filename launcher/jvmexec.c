/*
 * GeyserMobile JVM launcher.
 *
 * Android refuses to exec() a program that lives in the app's writable data directory, but it runs anything in the
 * native library directory (where files packaged as lib*.so from jniLibs end up). So this is a normal executable
 * packaged as libjvmexec.so, exec'd from that directory, which creates a JVM inside its own process by dlopen'ing
 * the bundled libjvm.so.
 *
 * Creating the VM ourselves (rather than going through the JRE's bin/java) also means we control java.home, which a
 * relocated JRE cannot work out from its own path.
 *
 * usage: libjvmexec.so <jreDir> <jarPath> <dataDir> <heapMb> <mainClass> [program args...]
 */

#include <jni.h>
#include <dlfcn.h>
#include <execinfo.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define MAX_OPTIONS 24
/* Same order of magnitude as the JVM's own launcher thread; the main thread's stack is not usable for this on
 * Android and compiled code that overflows it corrupts the heap instead of faulting cleanly. */
#define MAIN_STACK_BYTES (8 * 1024 * 1024)

typedef jint (*CreateJavaVMFn)(JavaVM **, void **, void *);

struct job {
    JavaVM *vm;
    CreateJavaVMFn create_vm;
    JavaVMInitArgs *vm_args;
    const char *jar_path;
    const char *main_class;
    int argc;
    char **argv;
    jint create_result;
};

static char *concat(const char *a, const char *b, const char *c) {
    size_t len = strlen(a) + strlen(b) + strlen(c) + 1;
    char *out = (char *) malloc(len);
    if (out == NULL) {
        fprintf(stderr, "jvmexec: out of memory\n");
        exit(3);
    }
    snprintf(out, len, "%s%s%s", a, b, c);
    return out;
}

/**
 * Loads the jar through our own class loader and runs mainClass. Setting -Djava.class.path only sets the property;
 * HotSpot takes the application class loader's path from the launcher's -cp argument, which does not exist when
 * embedding. Hence the URLClassLoader.
 */
static void run_main(JNIEnv *env, struct job *job) {
    jclass file_class = (*env)->FindClass(env, "java/io/File");
    jmethodID file_ctor = (*env)->GetMethodID(env, file_class, "<init>", "(Ljava/lang/String;)V");
    jstring jar_string = (*env)->NewStringUTF(env, job->jar_path);
    jobject jar_file = (*env)->NewObject(env, file_class, file_ctor, jar_string);
    jmethodID to_uri = (*env)->GetMethodID(env, file_class, "toURI", "()Ljava/net/URI;");
    jobject jar_uri = (*env)->CallObjectMethod(env, jar_file, to_uri);
    jclass uri_class = (*env)->FindClass(env, "java/net/URI");
    jmethodID to_url = (*env)->GetMethodID(env, uri_class, "toURL", "()Ljava/net/URL;");
    jobject jar_url = (*env)->CallObjectMethod(env, jar_uri, to_url);

    jclass url_array_class = (*env)->FindClass(env, "[Ljava/net/URL;");
    jobjectArray urls = (*env)->NewObjectArray(env, 1, url_array_class, jar_url);

    jclass url_loader_class = (*env)->FindClass(env, "java/net/URLClassLoader");
    jmethodID new_instance = (*env)->GetStaticMethodID(env, url_loader_class, "newInstance",
                                                       "([Ljava/net/URL;)Ljava/net/URLClassLoader;");
    jobject loader = (*env)->CallStaticObjectMethod(env, url_loader_class, new_instance, urls);

    if ((*env)->ExceptionCheck(env) || loader == NULL) {
        fprintf(stderr, "jvmexec: could not create a class loader for %s\n", job->jar_path);
        (*env)->ExceptionDescribe(env);
        return;
    }

    // Libraries that resolve resources through the thread context loader (log4j, configurate) need this
    jclass thread_class = (*env)->FindClass(env, "java/lang/Thread");
    jmethodID current_thread = (*env)->GetStaticMethodID(env, thread_class, "currentThread", "()Ljava/lang/Thread;");
    jobject thread = (*env)->CallStaticObjectMethod(env, thread_class, current_thread);
    jmethodID set_context_loader = (*env)->GetMethodID(env, thread_class, "setContextClassLoader",
                                                       "(Ljava/lang/ClassLoader;)V");
    (*env)->CallVoidMethod(env, thread, set_context_loader, loader);

    jclass class_class = (*env)->FindClass(env, "java/lang/Class");
    jmethodID for_name = (*env)->GetStaticMethodID(env, class_class, "forName",
                                                   "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;");
    jstring main_name = (*env)->NewStringUTF(env, job->main_class);
    jclass clazz = (jclass) (*env)->CallStaticObjectMethod(env, class_class, for_name, main_name, JNI_TRUE, loader);
    if ((*env)->ExceptionCheck(env) || clazz == NULL) {
        fprintf(stderr, "jvmexec: main class %s not found in %s\n", job->main_class, job->jar_path);
        (*env)->ExceptionDescribe(env);
        return;
    }

    jmethodID main_method = (*env)->GetStaticMethodID(env, clazz, "main", "([Ljava/lang/String;)V");
    if (main_method == NULL) {
        fprintf(stderr, "jvmexec: %s has no main(String[])\n", job->main_class);
        return;
    }

    jclass string_class = (*env)->FindClass(env, "java/lang/String");
    jobjectArray program_args = (*env)->NewObjectArray(env, job->argc, string_class, NULL);
    for (int i = 0; i < job->argc; i++) {
        jstring arg = (*env)->NewStringUTF(env, job->argv[i]);
        (*env)->SetObjectArrayElement(env, program_args, i, arg);
        (*env)->DeleteLocalRef(env, arg);
    }

    (*env)->CallStaticVoidMethod(env, clazz, main_method, program_args);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

/**
 * Creates the VM *inside* this thread and runs main on it, which is exactly what the JVM's own launcher does
 * (JLI_Launch starts a thread and JavaMain creates the VM there). Creating it on the process's primordial thread
 * instead makes HotSpot misjudge the main stack on Android and compiled code corrupts the heap.
 */
static void *thread_entry(void *arg) {
    struct job *job = (struct job *) arg;
    JNIEnv *env = NULL;

    job->create_result = job->create_vm(&job->vm, (void **) &env, job->vm_args);
    if (job->create_result != JNI_OK) {
        return NULL;
    }
    if ((*env)->ExceptionCheck(env)) {
        fprintf(stderr, "jvmexec: VM initialisation threw:\n");
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        return NULL;
    }

    run_main(env, job);

    return NULL;
}

int main(int argc, char **argv) {
    if (argc < 6) {
        fprintf(stderr,
                "usage: %s <jreDir> <jarPath> <dataDir> <heapMb> <mainClass> [program args...]\n",
                argv[0]);
        return 1;
    }

    const char *jre_dir = argv[1];
    const char *jar_path = argv[2];
    const char *data_dir = argv[3];
    const char *heap_mb = argv[4];
    const char *main_class = argv[5];

    char libjvm_path[4096];
    snprintf(libjvm_path, sizeof libjvm_path, "%s/lib/server/libjvm.so", jre_dir);

    void *handle = dlopen(libjvm_path, RTLD_NOW | RTLD_GLOBAL);
    if (handle == NULL) {
        fprintf(stderr, "jvmexec: dlopen(%s) failed: %s\n", libjvm_path, dlerror());
        return 2;
    }

    CreateJavaVMFn create_vm = (CreateJavaVMFn) dlsym(handle, "JNI_CreateJavaVM");
    if (create_vm == NULL) {
        fprintf(stderr, "jvmexec: JNI_CreateJavaVM not found: %s\n", dlerror());
        return 2;
    }

    // Must be zeroed: a JavaVMOption's extraInfo is read for some options, and a stack garbage pointer there is
    // handed to the VM and freed later.
    JavaVMOption options[MAX_OPTIONS];
    memset(options, 0, sizeof options);
    int count = 0;

    options[count++].optionString = concat("-Djava.home=", jre_dir, "");
    options[count++].optionString = concat("-Djava.class.path=", jar_path, "");
    options[count++].optionString = concat("-Duser.home=", data_dir, "");
    options[count++].optionString = concat("-Djava.io.tmpdir=", data_dir, "/tmp");
    options[count++].optionString = (char *) "-Dfile.encoding=UTF-8";
    options[count++].optionString = (char *) "-Dstdout.encoding=UTF-8";
    options[count++].optionString = (char *) "-Dstderr.encoding=UTF-8";

    // A proxy does not need the throughput of a server VM, and a phone cares about memory
    const char *extra_options = getenv("JVMEXEC_EXTRA");
    if (extra_options != NULL && extra_options[0] != '\0') {
        char *copy = strdup(extra_options);
        for (char *token = strtok(copy, " "); token != NULL && count < MAX_OPTIONS - 2; token = strtok(NULL, " ")) {
            options[count++].optionString = token;
        }
    }
    options[count++].optionString = concat("-Xmx", heap_mb, "m");

    JavaVMInitArgs vm_args;
    vm_args.version = JNI_VERSION_1_8;
    vm_args.nOptions = count;
    vm_args.options = options;
    vm_args.ignoreUnrecognized = JNI_TRUE;

    struct job job;
    memset(&job, 0, sizeof job);
    job.create_vm = create_vm;
    job.vm_args = &vm_args;
    job.jar_path = jar_path;
    job.main_class = main_class;
    job.argc = argc - 6;
    job.argv = &argv[6];

    // Create the VM on a thread with a real stack, like the JVM's own launcher does
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, MAIN_STACK_BYTES);

    pthread_t thread;
    if (pthread_create(&thread, &attr, thread_entry, &job) != 0) {
        fprintf(stderr, "jvmexec: could not start the main thread\n");
        return 6;
    }
    pthread_attr_destroy(&attr);
    pthread_join(thread, NULL);

    if (job.create_result != JNI_OK) {
        fprintf(stderr, "jvmexec: JNI_CreateJavaVM failed with %d\n", job.create_result);
        return 4;
    }

    (*job.vm)->DestroyJavaVM(job.vm);
    return 0;
}
