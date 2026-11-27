#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <unistd.h>

namespace {

using Release = void (*)(void *);
using Deliver = bool (*)(void *, const uint8_t *, size_t);
struct PlatformHost {
    void *context;
    bool (*protect)(void *, int32_t);
    int32_t (*resolve_uid)(void *, int32_t, const char *, const char *);
    size_t (*resolve_package)(void *, int32_t, uint8_t *, size_t);
    Release release;
};

struct {
    int32_t (*start)(void (*)(void *), void *);
    int32_t (*set_host)(const PlatformHost *);
    uint64_t (*open)(Deliver, void *, Release);
    int32_t (*send)(uint64_t, const uint8_t *, size_t);
    void (*close)(uint64_t);
    uint64_t (*adopt_fd)(int32_t);
} core;

JavaVM *vm;
pthread_key_t runtime_attachment;
jmethodID protect_fd, resolve_uid, resolve_package, receive_frame, session_ended;

void fail(JNIEnv *env, const char *message) {
    jclass error = env->FindClass("java/io/IOException");
    if (error) {
        env->ThrowNew(error, message);
        env->DeleteLocalRef(error);
    }
}

template<typename T>
bool bind(JNIEnv *env, void *lib, T &target, const char *name) {
    target = reinterpret_cast<T>(dlsym(lib, name));
    if (target) return true;
    fail(env, name);
    return false;
}

void detach(void *) { vm->DetachCurrentThread(); }

void thread_start(void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_EDETACHED) return;
    if (vm->AttachCurrentThreadAsDaemon(&env, nullptr) == JNI_OK &&
        pthread_setspecific(runtime_attachment, vm) != 0) vm->DetachCurrentThread();
}

// FFI release and platform calls may also arrive on threads outside the Tokio runtime.
class CallbackEnv {
public:
    JNIEnv *env = nullptr;
    CallbackEnv() {
        if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
            attached = vm->AttachCurrentThreadAsDaemon(&env, nullptr) == JNI_OK;
        }
    }
    ~CallbackEnv() {
        if (attached) vm->DetachCurrentThread();
    }
    bool failed() const {
        if (!env->ExceptionCheck()) return false;
        env->ExceptionClear();
        return true;
    }
private:
    bool attached = false;
};

void release_ref(void *ctx) {
    CallbackEnv cb;
    if (cb.env) cb.env->DeleteGlobalRef(static_cast<jobject>(ctx));
}

void release_session(void *ctx) {
    CallbackEnv cb;
    if (!cb.env) return;
    jobject rpc = static_cast<jobject>(ctx);
    cb.env->CallVoidMethod(rpc, session_ended);
    cb.failed();
    cb.env->DeleteGlobalRef(rpc);
}

bool deliver(void *ctx, const uint8_t *data, size_t len) {
    CallbackEnv cb;
    if (!cb.env || len > INT32_MAX) return false;
    jsize size = static_cast<jsize>(len);
    jbyteArray bytes = cb.env->NewByteArray(size);
    if (cb.failed() || !bytes) return false;
    if (size != 0) cb.env->SetByteArrayRegion(bytes, 0, size, reinterpret_cast<const jbyte *>(data));
    bool accepted = false;
    if (!cb.failed()) {
        auto ok = cb.env->CallBooleanMethod(static_cast<jobject>(ctx), receive_frame, bytes);
        accepted = !cb.failed() && ok == JNI_TRUE;
    }
    cb.env->DeleteLocalRef(bytes);
    return accepted;
}

bool protect(void *ctx, int32_t fd) {
    CallbackEnv cb;
    if (!cb.env) return false;
    auto ok = cb.env->CallBooleanMethod(static_cast<jobject>(ctx), protect_fd, fd);
    return !cb.failed() && ok == JNI_TRUE;
}

int32_t uid(void *ctx, int32_t protocol, const char *src, const char *dst) {
    CallbackEnv cb;
    if (!cb.env) return -1;
    // Rust SocketAddr formats both numeric endpoints in ASCII, including IPv6 brackets.
    jstring source = cb.env->NewStringUTF(src);
    if (cb.failed() || !source) return -1;
    jstring target = cb.env->NewStringUTF(dst);
    int32_t result = -1;
    if (!cb.failed() && target) {
        result = cb.env->CallIntMethod(static_cast<jobject>(ctx), resolve_uid, protocol, source, target);
        if (cb.failed()) result = -1;
        cb.env->DeleteLocalRef(target);
    }
    cb.env->DeleteLocalRef(source);
    return result;
}

size_t package(void *ctx, int32_t owner, uint8_t *buf, size_t capacity) {
    CallbackEnv cb;
    if (!cb.env) return 0;
    auto bytes = static_cast<jbyteArray>(cb.env->CallObjectMethod(static_cast<jobject>(ctx), resolve_package, owner));
    if (cb.failed() || !bytes) return 0;
    jsize size = cb.env->GetArrayLength(bytes);
    // A length above capacity asks Concord to repeat the lookup with a larger buffer.
    if (size > 0 && static_cast<size_t>(size) <= capacity) {
        cb.env->GetByteArrayRegion(bytes, 0, size, reinterpret_cast<jbyte *>(buf));
        if (cb.failed()) size = 0;
    }
    cb.env->DeleteLocalRef(bytes);
    return static_cast<size_t>(size);
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_org_concord_android_CoreRpcNative_start(JNIEnv *env, jobject, jclass rpc, jclass platform) {
    if (!(receive_frame = env->GetMethodID(rpc, "receiveFrame", "([B)Z"))) return;
    if (!(session_ended = env->GetMethodID(rpc, "sessionEnded", "()V"))) return;
    if (!(protect_fd = env->GetMethodID(platform, "protect", "(I)Z"))) return;
    if (!(resolve_uid = env->GetMethodID(platform, "resolveUid", "(ILjava/lang/String;Ljava/lang/String;)I"))) return;
    if (!(resolve_package = env->GetMethodID(platform, "resolvePackage", "(I)[B"))) return;

    // System.loadLibrary has already selected the core from this APK's native library namespace.
    void *lib = dlopen("libconcord.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        fail(env, "Cannot open libconcord.so");
        return;
    }
    if (!bind(env, lib, core.start, "concord_start") ||
        !bind(env, lib, core.set_host, "concord_set_platform_host") ||
        !bind(env, lib, core.open, "concord_open_callback") ||
        !bind(env, lib, core.send, "concord_send") ||
        !bind(env, lib, core.close, "concord_close") ||
        !bind(env, lib, core.adopt_fd, "concord_adopt_fd")) {
        dlclose(lib);
        return;
    }
    if (env->GetJavaVM(&vm) != JNI_OK || pthread_key_create(&runtime_attachment, detach) != 0) {
        dlclose(lib);
        fail(env, "Cannot initialize Concord JVM thread attachment");
        return;
    }
    if (core.start(thread_start, nullptr) != 0) fail(env, "concord_start failed (see core logcat)");
}

extern "C" JNIEXPORT void JNICALL
Java_org_concord_android_CoreRpcNative_setHost(JNIEnv *env, jobject, jobject platform) {
    jobject ref = platform ? env->NewGlobalRef(platform) : nullptr;
    if (platform && !ref) {
        if (!env->ExceptionCheck()) fail(env, "Cannot retain the Concord platform host");
        return;
    }
    PlatformHost host{ref, protect, uid, package, release_ref};
    if (core.set_host(ref ? &host : nullptr) != 0) fail(env, "concord_set_platform_host failed");
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_concord_android_CoreRpcNative_open(JNIEnv *env, jobject, jobject rpc) {
    jobject ref = env->NewGlobalRef(rpc);
    return ref ? static_cast<jlong>(core.open(deliver, ref, release_session)) : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_concord_android_CoreRpcNative_send(JNIEnv *env, jobject, jlong session, jbyteArray bytes) {
    auto id = static_cast<uint64_t>(session);
    jsize size = env->GetArrayLength(bytes);
    if (size == 0) return core.send(id, nullptr, 0) != 0;
    jbyte *data = env->GetByteArrayElements(bytes, nullptr);
    if (!data) return JNI_FALSE;
    auto ok = core.send(id, reinterpret_cast<const uint8_t *>(data), static_cast<size_t>(size));
    env->ReleaseByteArrayElements(bytes, data, JNI_ABORT);
    return ok != 0;
}

extern "C" JNIEXPORT void JNICALL
Java_org_concord_android_CoreRpcNative_close(JNIEnv *, jobject, jlong session) {
    core.close(static_cast<uint64_t>(session));
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_concord_android_CoreRpcNative_adoptFd(JNIEnv *, jobject, jint fd, jboolean open) {
    if (open) return static_cast<jlong>(core.adopt_fd(fd));
    ::close(fd);
    return 0;
}
