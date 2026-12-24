/* Embedded bridge: runs the fake-JNI WeType harness inside the app process.
 *
 * JNI <-> Unix socketpair:
 *   daemon side (sv[0]) is used by jinterop_main for its line protocol;
 *   bridge side (sv[1]) is used by nativeCommand() from Java.
 */
#define _GNU_SOURCE
#include <jni.h>
#include <sys/system_properties.h>
#include <android/api-level.h>
#include <fcntl.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

int jinterop_main(int argc, char **argv);

#define BRIDGE_LOG(...) __android_log_print(ANDROID_LOG_INFO, "GboardWeType", __VA_ARGS__)

int gwt_embedded = 0;
int gwt_cmd_fd = -1;
int gwt_out_fd = -1;

static int g_bridge_fd = -1;
static JavaVM *g_vm;
static jobject g_cos_self;      /* NativeEngine 实例（Kotlin object） */
static jmethodID g_cos_mid;
static jobject g_event_self;    /* 候选事件推送回调对象（NativeEngine 单例） */
static jmethodID g_event_mid;
static jmethodID g_cloud_event_mid;
static jmethodID g_glyph_mid;

/* Called by the engine harness (fake-JNI) when it needs a COS transfer. */
__attribute__((visibility("default")))
int gwt_cos_transfer(const char *url, const char *path, int upload, int job) {
    if (!g_vm || !g_cos_self || !g_cos_mid || !url || !path) {
        BRIDGE_LOG("cos: transfer unavailable (vm=%p self=%p mid=%p url=%p path=%p)",
                   (void *)g_vm, (void *)g_cos_self, (void *)g_cos_mid,
                   (const void *)url, (const void *)path);
        return -1;
    }
    JNIEnv *env = NULL;
    int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return -1;
        attached = 1;
    }
    jstring ju = (*env)->NewStringUTF(env, url);
    jstring jp = (*env)->NewStringUTF(env, path);
    if (ju && jp)
        (*env)->CallVoidMethod(env, g_cos_self, g_cos_mid,
                               ju, jp, upload ? JNI_TRUE : JNI_FALSE, (jint)job);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (ju) (*env)->DeleteLocalRef(env, ju);
    if (jp) (*env)->DeleteLocalRef(env, jp);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
    return 0;
}

/* 引擎候选事件回调：引擎线程里通过真实 JVM 调 NativeEngine.onEngineEvent()。
 * Java 侧只做投递（Handler.post），不会同步等待引擎锁。 */
__attribute__((visibility("default")))
void gwt_engine_event(const char *input, int known) {
    if (!g_vm || !g_event_self || !g_event_mid) return;
    JNIEnv *env = NULL;
    int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
        attached = 1;
    }
    jstring ji = (*env)->NewStringUTF(env, input ? input : "");
    if (ji) {
        (*env)->CallVoidMethod(env, g_event_self, g_event_mid, ji,
                               known ? JNI_TRUE : JNI_FALSE);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, ji);
    }
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

/* 云端联想结果推送：引擎线程里通过真实 JVM 调 NativeEngine.onCloudEngineEvent()。 */
__attribute__((visibility("default")))
void gwt_cloud_event(void) {
    if (!g_vm || !g_event_self || !g_cloud_event_mid) return;
    JNIEnv *env = NULL;
    int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
        attached = 1;
    }
    (*env)->CallVoidMethod(env, g_event_self, g_cloud_event_mid);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

/* Host-equivalent of WeType Z0.a.u0 / androidx PaintCompat.hasGlyph.
 * Runs on the engine daemon thread and calls back into NativeEngine.hasGlyph;
 * returns 1 (displayable) when the callback is unavailable. */
__attribute__((visibility("default")))
int gwt_has_glyph(const char *text) {
    if (!g_vm || !g_event_self || !g_glyph_mid || !text) return 1;
    JNIEnv *env = NULL;
    int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, (void **)&env, NULL) != JNI_OK) return 1;
        attached = 1;
    }
    jstring js = (*env)->NewStringUTF(env, text);
    jboolean ok = JNI_TRUE;
    if (js) {
        ok = (*env)->CallBooleanMethod(env, g_event_self, g_glyph_mid, js);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            ok = JNI_TRUE;
        }
        (*env)->DeleteLocalRef(env, js);
    }
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
    return ok == JNI_TRUE;
}

/* Resolve the COS callback on the NativeEngine instance that calls start().
 * FindClass cannot be used here: under LSPosed the module classes live in an
 * injected class loader that the native-library lookup does not see. */
static int resolve_cos_class(JNIEnv *env, jobject thiz) {
    if (!g_event_self || !g_event_mid || !g_cloud_event_mid) {
        jclass ec = (*env)->GetObjectClass(env, thiz);
        if (ec) {
            g_event_mid = (*env)->GetMethodID(env, ec, "onEngineEvent", "(Ljava/lang/String;Z)V");
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            g_cloud_event_mid = (*env)->GetMethodID(env, ec, "onCloudEngineEvent", "()V");
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            g_glyph_mid = (*env)->GetMethodID(env, ec, "hasGlyph", "(Ljava/lang/String;)Z");
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            if (g_event_mid && g_cloud_event_mid) {
                g_event_self = (*env)->NewGlobalRef(env, thiz);
                BRIDGE_LOG("engine event: callback resolved (hasGlyph=%s)",
                           g_glyph_mid ? "yes" : "no");
            } else {
                BRIDGE_LOG("engine event: GetMethodID(onEngineEvent/onCloudEngineEvent) failed");
            }
        }
    }
    if (g_cos_self && g_cos_mid) return 0;
    jclass c = (*env)->GetObjectClass(env, thiz);
    if (!c) return -1;
    g_cos_mid = (*env)->GetMethodID(
        env, c, "cosTransfer", "(Ljava/lang/String;Ljava/lang/String;ZI)V");
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (!g_cos_mid) {
        BRIDGE_LOG("cos: GetMethodID(cosTransfer) failed");
        return -1;
    }
    g_cos_self = (*env)->NewGlobalRef(env, thiz);
    BRIDGE_LOG("cos: callback resolved");
    return 0;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}
static pthread_t g_thread;
static int g_thread_started = 0;
static pthread_mutex_t g_io_mu = PTHREAD_MUTEX_INITIALIZER;

typedef struct {
    char *jni_lib;
} ThreadArg;

static char *jstr_dup(JNIEnv *env, jstring s) {
    if (!s) return NULL;
    const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
    if (!utf) return NULL;
    char *copy = strdup(utf);
    (*env)->ReleaseStringUTFChars(env, s, utf);
    return copy;
}

static int read_line(int fd, char *out, size_t cap, int timeout_ms) {
    size_t n = 0;
    while (n + 1 < cap) {
        struct pollfd pfd = {fd, POLLIN, 0};
        int pr = poll(&pfd, 1, timeout_ms);
        if (pr == 0) return -2; /* timeout */
        if (pr < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        char c;
        ssize_t r = read(fd, &c, 1);
        if (r == 0) return n ? (int)n : -1;
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (c == '\n') {
            out[n] = 0;
            return (int)n;
        }
        out[n++] = c;
    }
    out[cap - 1] = 0;
    return (int)n;
}

static int write_all(int fd, const char *data, size_t len) {
    while (len) {
        ssize_t r = write(fd, data, len);
        if (r < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        data += r;
        len -= (size_t)r;
    }
    return 1;
}

static void *daemon_thread(void *opaque) {
    ThreadArg *arg = opaque;
    char *argv[] = {"gwt_engine", arg->jni_lib, "--daemon", NULL};
    jinterop_main(3, argv);
    if (gwt_cmd_fd >= 0) close(gwt_cmd_fd);
    gwt_cmd_fd = -1;
    free(arg->jni_lib);
    free(arg);
    return NULL;
}

/* 引擎 stdout/stderr 逐行转发到 logcat；不落盘。仅在日志开关开启时创建。 */
static int high_fd(int fd) {
    if (fd < 0) return -1;
    if (fd > STDERR_FILENO) return fd;
    int nfd = fcntl(fd, F_DUPFD_CLOEXEC, STDERR_FILENO + 1);
    if (nfd >= 0) close(fd);
    return nfd;
}

static void *engine_log_reader(void *arg) {
    int fd = (int)(intptr_t)arg;
    char buf[4096];
    char line[4000];
    size_t len = 0;
    for (;;) {
        ssize_t n = read(fd, buf, sizeof buf);
        if (n <= 0) break;
        for (ssize_t i = 0; i < n; i++) {
            char c = buf[i];
            if (c == '\n' || c == '\r') {
                if (len > 0) {
                    line[len] = 0;
                    __android_log_print(ANDROID_LOG_DEBUG, "GboardWeTypeEngine", "%s", line);
                    len = 0;
                }
            } else if (c != 0) {
                line[len++] = c;
                if (len == sizeof line - 1) {
                    line[len] = 0;
                    __android_log_print(ANDROID_LOG_DEBUG, "GboardWeTypeEngine", "%s", line);
                    len = 0;
                }
            }
        }
    }
    if (len > 0) {
        line[len] = 0;
        __android_log_print(ANDROID_LOG_DEBUG, "GboardWeTypeEngine", "%s", line);
    }
    close(fd);
    return NULL;
}

static void redirect_engine_output(int enableLog) {
    if (enableLog) {
        int p[2];
        if (pipe(p) == 0) {
            int rfd = high_fd(p[0]);
            int wfd = high_fd(p[1]);
            if (rfd >= 0 && wfd >= 0) {
                /* 引擎输出不能被日志 pipe 背压阻塞：管道满时 write 返回 EAGAIN，
                 * 丢弃溢出日志而不是卡住引擎线程。 */
                int fl = fcntl(wfd, F_GETFL, 0);
                if (fl >= 0) fcntl(wfd, F_SETFL, fl | O_NONBLOCK);
                pthread_t tid;
                if (pthread_create(&tid, NULL, engine_log_reader,
                                   (void *)(intptr_t)rfd) == 0) {
                    pthread_detach(tid);
                    dup2(wfd, STDOUT_FILENO);
                    dup2(wfd, STDERR_FILENO);
                    if (wfd > STDERR_FILENO) close(wfd);
                    return;
                }
            }
            if (rfd >= 0) close(rfd);
            if (wfd >= 0) close(wfd);
        }
        BRIDGE_LOG("engine log: pipe failed errno=%d, discarding", errno);
    }
    int fd = open("/dev/null", O_WRONLY);
    if (fd >= 0) {
        dup2(fd, STDOUT_FILENO);
        dup2(fd, STDERR_FILENO);
        if (fd > STDERR_FILENO) close(fd);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_yifeplayte_gboardwetype_engine_NativeEngine_start(
    JNIEnv *env, jobject thiz,
    jstring jniLib, jstring dictDir, jstring assetDir, jstring workDir,
    jstring uin, jboolean enableLog) {
    if (g_thread_started) return JNI_TRUE;

    (*env)->GetJavaVM(env, &g_vm);
    resolve_cos_class(env, thiz);

    char *lib = jstr_dup(env, jniLib);
    char *dict = jstr_dup(env, dictDir);
    char *asset = jstr_dup(env, assetDir);
    char *work = jstr_dup(env, workDir);
    char *uinStr = jstr_dup(env, uin);
    if (!lib || !dict || !asset || !work) goto fail;

    setenv("WETYPE_DICT_DIR", dict, 1);
    setenv("WETYPE_ASSET_DIR", asset, 1);
    setenv("WETYPE_WORK_DIR", work, 1);
    setenv("WETYPE_MAX_CAND", "10000", 1);
    {
        char man[PROP_VALUE_MAX] = {0}, brand[PROP_VALUE_MAX] = {0};
        char dev[PROP_VALUE_MAX] = {0}, model[PROP_VALUE_MAX] = {0};
        __system_property_get("ro.product.manufacturer", man);
        __system_property_get("ro.product.brand", brand);
        __system_property_get("ro.product.device", dev);
        __system_property_get("ro.product.model", model);
        char info[512];
        snprintf(info, sizeof info, "%s;%s;%s;%s;sdk %d;PHONE",
                 man, brand, dev, model, android_get_device_api_level());
        setenv("WETYPE_DEVICE_INFO", info, 1);
    }
    /* Protocol constants are owned by Kotlin WeTypeProtocol and passed in env. */
    if (!getenv("WETYPE_APP_VER") || !*getenv("WETYPE_APP_VER") ||
        !getenv("WETYPE_PACKAGE_TYPE") || !*getenv("WETYPE_PACKAGE_TYPE")) {
        BRIDGE_LOG("missing WETYPE_APP_VER/WETYPE_PACKAGE_TYPE");
        goto fail;
    }
    {
        char sysver[16];
        snprintf(sysver, sizeof sysver, "%d", android_get_device_api_level());
        setenv("WETYPE_SYSTEM_VERSION", sysver, 1);
    }
    setenv("WETYPE_CLOUD_TIMEOUT_MS", "1500", 1);
    setenv("WETYPE_UIN",
           (uinStr && *uinStr) ? uinStr : "123456789012345", 1);
    unsetenv("WETYPE_SKIP_DICTS");
    {
        char *slash = strrchr(lib, '/');
        if (slash) {
            *slash = 0;
            setenv("LD_LIBRARY_PATH", lib, 1);
            setenv("WETYPE_LIB_DIR", lib, 1);
            /* Preload engine dependencies from our guest dir. After the
             * engine payload is no longer bundled in the module APK the
             * loader's namespace search paths no longer contain the WeChat
             * libraries, so resolve them by absolute path first. */
            static const char *deps[] = {
                "libc++_shared.so", "libcryptopp.so", "libowl.so",
                "libprotobuf-lite.so", "libwcwss.so", "libwechatxlog.so",
                "libtensorflowlite_c.so", "libandromeda.so", "libime_net.so",
                "libwxhld.so", NULL
            };
            for (int i = 0; deps[i]; i++) {
                char path[1024];
                snprintf(path, sizeof path, "%s/%s", lib, deps[i]);
                void *dh = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
                if (!dh) BRIDGE_LOG("preload %s failed: %s", deps[i], dlerror());
            }
            *slash = '/';
        }
    }

    /* 引擎 stdout/stderr 不再写盘：开关开启时逐行进 logcat，关闭时丢弃。 */
    redirect_engine_output(enableLog ? 1 : 0);
    BRIDGE_LOG("engine log: %s", enableLog ? "logcat (GboardWeTypeEngine)" : "off");

    int sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv) != 0) {
        BRIDGE_LOG("engine bridge: socketpair failed errno=%d", errno);
        goto fail;
    }
    BRIDGE_LOG("engine bridge: socketpair ok");
    gwt_embedded = 1;
    gwt_cmd_fd = sv[0];
    gwt_out_fd = sv[0];
    g_bridge_fd = sv[1];

    ThreadArg *arg = calloc(1, sizeof *arg);
    if (!arg) goto fail;
    arg->jni_lib = lib;
    lib = NULL;
    if (pthread_create(&g_thread, NULL, daemon_thread, arg) != 0) {
        BRIDGE_LOG("engine bridge: pthread_create failed");
        free(arg->jni_lib);
        free(arg);
        goto fail;
    }
    g_thread_started = 1;
    BRIDGE_LOG("engine bridge: daemon thread started");

    char line[4096];
    int n = read_line(g_bridge_fd, line, sizeof line, 60000);
    if (n < 0 || strcmp(line, "READY") != 0) {
        BRIDGE_LOG("engine bridge: handshake failed n=%d line=%s", n, n >= 0 ? line : "");
        goto fail;
    }
    BRIDGE_LOG("engine bridge: READY");

    free(dict);
    free(asset);
    free(work);
    free(uinStr);
    return JNI_TRUE;

fail:
    free(lib);
    free(dict);
    free(asset);
    free(work);
    free(uinStr);
    if (g_bridge_fd >= 0) { close(g_bridge_fd); g_bridge_fd = -1; }
    if (gwt_cmd_fd >= 0) { close(gwt_cmd_fd); gwt_cmd_fd = -1; }
    g_thread_started = 0;
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_yifeplayte_gboardwetype_engine_NativeEngine_send(
    JNIEnv *env, jobject thiz, jstring line) {
    (void)thiz;
    if (g_bridge_fd < 0 || !line) return;
    const char *utf = (*env)->GetStringUTFChars(env, line, NULL);
    if (!utf) return;
    pthread_mutex_lock(&g_io_mu);
    write_all(g_bridge_fd, utf, strlen(utf));
    write_all(g_bridge_fd, "\n", 1);
    pthread_mutex_unlock(&g_io_mu);
    (*env)->ReleaseStringUTFChars(env, line, utf);
}

JNIEXPORT jstring JNICALL
Java_com_yifeplayte_gboardwetype_engine_NativeEngine_command(
    JNIEnv *env, jobject thiz, jstring command) {
    (void)thiz;
    if (g_bridge_fd < 0 || !command) return NULL;

    const char *line = (*env)->GetStringUTFChars(env, command, NULL);
    if (!line) return NULL;

    pthread_mutex_lock(&g_io_mu);
    int ok = write_all(g_bridge_fd, line, strlen(line)) &&
             write_all(g_bridge_fd, "\n", 1);
    (*env)->ReleaseStringUTFChars(env, command, line);

    jstring result = NULL;
    if (ok) {
        /* 10000 candidates * up to 256 bytes + spans/prefixes can exceed 1 MiB. */
        char *buf = malloc(4 << 20);
        if (buf) {
            int n = read_line(g_bridge_fd, buf, 4 << 20, 30000);
            if (n >= 0) result = (*env)->NewStringUTF(env, buf);
            free(buf);
        }
    }
    pthread_mutex_unlock(&g_io_mu);
    return result;
}

JNIEXPORT void JNICALL
Java_com_yifeplayte_gboardwetype_engine_NativeEngine_stop(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    if (g_bridge_fd >= 0) {
        pthread_mutex_lock(&g_io_mu);
        write_all(g_bridge_fd, "Q\n", 2);
        char buf[256];
        for (;;) {
            int n = read_line(g_bridge_fd, buf, sizeof buf, 2000);
            if (n < 0 || !strcmp(buf, "BYE")) break;
        }
        close(g_bridge_fd);
        g_bridge_fd = -1;
        pthread_mutex_unlock(&g_io_mu);
    }
    if (g_thread_started) {
        pthread_join(g_thread, NULL);
        g_thread_started = 0;
    }
    gwt_embedded = 0;
    gwt_cmd_fd = -1;
    gwt_out_fd = -1;
}
