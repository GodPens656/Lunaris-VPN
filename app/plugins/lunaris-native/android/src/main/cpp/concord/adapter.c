/* Lunaris' Android adapter to the six Concord mobile C ABI functions in
 * concord-net/concord@75f4014f32e149732979cf167485820199263400, bins/android/src.
 * No compiled or linked copy of Concord or FlClash JNI. Only Android system DSOs.
 * The application opens the one immutable private library and checks its SHA-256
 * before calling loadVerifiedFd. Load by the SAME descriptor, never by a path.
 */
#include <android/dlext.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define EXPORT(x) Java_com_follow_clash_core_mobile_Mobile_##x
#define MAX_FRAME (2 * 1024 * 1024)
typedef void (*release_fn)(void *);
typedef bool (*deliver_fn)(void *, const uint8_t *, size_t);
typedef struct {
    void *context;
    bool (*protect)(void *, int32_t);
    int32_t (*uid)(void *, int32_t, const char *, const char *);
    size_t (*package)(void *, int32_t, uint8_t *, size_t);
    release_fn release;
} Platform;
typedef struct {
    int32_t (*start)(release_fn, void *);
    int32_t (*host)(const Platform *);
    uint64_t (*open)(deliver_fn, void *, release_fn);
    int32_t (*send)(uint64_t, const uint8_t *, size_t);
    void (*close)(uint64_t);
    uint64_t (*adopt)(int32_t);
} Api;
static Api api;
static JavaVM *vm;
static pthread_mutex_t loading = PTHREAD_MUTEX_INITIALIZER;
static _Atomic bool ready;
static pthread_key_t attached_key;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *v, void *reserved);

static void detach(void *attached) {
    if (attached && vm) (*vm)->DetachCurrentThread(vm);
}
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *v, void *reserved) {
    (void) reserved;
    vm = v;
    return pthread_key_create(&attached_key, detach) ? JNI_ERR : JNI_VERSION_1_6;
}
static JNIEnv *env_for_thread(void) {
    JNIEnv *e = NULL;
    int r = (*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6);
    if (r == JNI_OK) return e;
    if (r != JNI_EDETACHED || (*vm)->AttachCurrentThreadAsDaemon(vm, &e, NULL) != JNI_OK) return NULL;
    if (pthread_setspecific(attached_key, (void *)(uintptr_t)1)) {
        (*vm)->DetachCurrentThread(vm);
        return NULL;
    }
    return e;
}
static void attach_thread(void *unused) { (void) unused; (void) env_for_thread(); }
static bool ok(JNIEnv *e) {
    if (!(*e)->ExceptionCheck(e)) return true;
    (*e)->ExceptionClear(e);
    return false;
}
static void fail(JNIEnv *e) {
    if ((*e)->ExceptionCheck(e)) return;
    jclass exc = (*e)->FindClass(e, "java/lang/IllegalStateException");
    if (exc) { (*e)->ThrowNew(e, exc, "Concord native adapter is unavailable"); (*e)->DeleteLocalRef(e, exc); }
}
JNIEXPORT jboolean JNICALL EXPORT(loadVerifiedFd)(JNIEnv *e, jclass cls, jint fd) {
    (void)e; (void)cls;
    pthread_mutex_lock(&loading);
    if (atomic_load(&ready)) { pthread_mutex_unlock(&loading); return JNI_TRUE; }
    android_dlextinfo extension = {.flags = ANDROID_DLEXT_USE_LIBRARY_FD | ANDROID_DLEXT_FORCE_LOAD, .library_fd = fd};
    void *lib = fd < 0 ? NULL : android_dlopen_ext("libconcord.so", RTLD_NOW | RTLD_LOCAL, &extension);
    if (lib) {
        Api resolved = {
            .start = (int32_t (*)(release_fn, void *)) dlsym(lib, "concord_start"),
            .host = (int32_t (*)(const Platform *)) dlsym(lib, "concord_set_platform_host"),
            .open = (uint64_t (*)(deliver_fn, void *, release_fn)) dlsym(lib, "concord_open_callback"),
            .send = (int32_t (*)(uint64_t, const uint8_t *, size_t)) dlsym(lib, "concord_send"),
            .close = (void (*)(uint64_t)) dlsym(lib, "concord_close"),
            .adopt = (uint64_t (*)(int32_t)) dlsym(lib, "concord_adopt_fd")
        };
        if (resolved.start && resolved.host && resolved.open && resolved.send && resolved.close && resolved.adopt) {
            /* The runtime can own OS threads for the life of this isolated process. Never
               dlclose once start has been called, even if a future runtime reports failure. */
            if (resolved.start(attach_thread, NULL) == 0) { api = resolved; atomic_store(&ready, true); }
        } else dlclose(lib);
    }
    pthread_mutex_unlock(&loading);
    return atomic_load(&ready) ? JNI_TRUE : JNI_FALSE;
}
typedef struct { jobject target; jmethodID a, b, c; } Callback;
static Callback *holder(JNIEnv *e, jobject target) {
    Callback *c = calloc(1, sizeof(*c));
    if (c) c->target = (*e)->NewGlobalRef(e, target);
    if (c && c->target) return c;
    free(c); return NULL;
}
static void drop(void *raw) {
    Callback *c = raw;
    JNIEnv *e = env_for_thread();
    if (e) (*e)->DeleteGlobalRef(e, c->target);
    free(c);
}
static bool deliver(void *raw, const uint8_t *bytes, size_t count) {
    Callback *c = raw; JNIEnv *e = env_for_thread();
    if (!e || count > MAX_FRAME) return false;
    jbyteArray data = (*e)->NewByteArray(e, (jsize)count);
    if (!data) { ok(e); return false; }
    (*e)->SetByteArrayRegion(e, data, 0, (jsize)count, (const jbyte *)bytes);
    bool result = false;
    if (ok(e)) { jboolean r = (*e)->CallBooleanMethod(e, c->target, c->a, data); result = ok(e) && r == JNI_TRUE; }
    (*e)->DeleteLocalRef(e, data);
    return result;
}
static void release_receiver(void *raw) {
    Callback *c = raw; JNIEnv *e = env_for_thread();
    if (e) { (*e)->CallVoidMethod(e, c->target, c->b); ok(e); }
    drop(c);
}
JNIEXPORT jlong JNICALL EXPORT(openSession)(JNIEnv *e, jclass cls, jobject receiver) {
    (void)cls;
    if (!atomic_load(&ready) || !receiver) { fail(e); return 0; }
    Callback *c = holder(e,receiver);
    if (!c) { fail(e); return 0; }
    jclass type = (*e)->GetObjectClass(e, receiver);
    if (type) {
        c->a = (*e)->GetMethodID(e,type,"onFrame","([B)Z");
        if (c->a) c->b = (*e)->GetMethodID(e,type,"onClosed","()V");
        (*e)->DeleteLocalRef(e,type);
    }
    if (!c->a || !c->b || (*e)->ExceptionCheck(e)) { drop(c); fail(e); return 0; }
    /* API owns context, including failure. */
    return (jlong)api.open(deliver,c,release_receiver);
}
JNIEXPORT jboolean JNICALL EXPORT(sendFrame)(JNIEnv *e, jclass cls, jlong session, jbyteArray array) {
    (void)cls;
    if (!atomic_load(&ready) || !session || !array) return JNI_FALSE;
    jsize n = (*e)->GetArrayLength(e,array);
    if (n <= 0 || n > MAX_FRAME) return JNI_FALSE;
    jbyte *data = (*e)->GetByteArrayElements(e,array,NULL);
    if (!data) return JNI_FALSE;
    bool sent = api.send((uint64_t)session,(const uint8_t *)data,(size_t)n) != 0;
    (*e)->ReleaseByteArrayElements(e,array,data,JNI_ABORT);
    return sent ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL EXPORT(closeSession)(JNIEnv *e, jclass cls, jlong session) {
    (void)e; (void)cls;
    if (atomic_load(&ready) && session) api.close((uint64_t)session);
}
static bool protect(void *raw,int32_t fd) {
    Callback *c=raw; JNIEnv *e=env_for_thread();
    if (!e) return false;
    jboolean r=(*e)->CallBooleanMethod(e,c->target,c->a,(jint)fd);
    return ok(e) && r==JNI_TRUE;
}
static int32_t uid(void *raw,int32_t proto,const char *src,const char *dst) {
    Callback *c=raw; JNIEnv *e=env_for_thread();
    if (!e || !src || !dst || (*e)->PushLocalFrame(e,3)<0) { if(e) ok(e); return -1; }
    jstring s=(*e)->NewStringUTF(e,src);
    jstring d=s?(*e)->NewStringUTF(e,dst):NULL;
    jint result=-1;
    if (s && d) result=(*e)->CallIntMethod(e,c->target,c->b,(jint)proto,s,d);
    if (!ok(e)) result=-1;
    (*e)->PopLocalFrame(e,NULL);
    return result;
}
static size_t package(void *raw,int32_t owner,uint8_t *out,size_t cap) {
    Callback *c=raw; JNIEnv *e=env_for_thread();
    if (!e || (*e)->PushLocalFrame(e,2)<0) { if(e) ok(e); return 0; }
    size_t n=0;
    jstring name=(jstring)(*e)->CallObjectMethod(e,c->target,c->c,(jint)owner);
    if (ok(e) && name) {
        const char *s=(*e)->GetStringUTFChars(e,name,NULL);
        if (s) {
            n=strlen(s); /* Android package IDs are ASCII. */
            if (n<=cap && n>0) memcpy(out,s,n);
            (*e)->ReleaseStringUTFChars(e,name,s);
        }
    }
    if (!ok(e)) n=0;
    (*e)->PopLocalFrame(e,NULL);
    return n;
}
JNIEXPORT void JNICALL EXPORT(setPlatformHost)(JNIEnv *e, jclass cls, jobject host) {
    (void)cls;
    if (!atomic_load(&ready)) { fail(e); return; }
    if (!host) { if(api.host(NULL)!=0) fail(e); return; }
    Callback *c=holder(e,host);
    if (!c) { fail(e); return; }
    jclass type=(*e)->GetObjectClass(e,host);
    if(type) {
        c->a=(*e)->GetMethodID(e,type,"protect","(I)Z");
        if(c->a) c->b=(*e)->GetMethodID(e,type,"resolveUid","(ILjava/lang/String;Ljava/lang/String;)I");
        if(c->b) c->c=(*e)->GetMethodID(e,type,"resolvePackage","(I)Ljava/lang/String;");
        (*e)->DeleteLocalRef(e,type);
    }
    if (!c->a || !c->b || !c->c || (*e)->ExceptionCheck(e)) { drop(c); fail(e); return; }
    Platform p={c,protect,uid,package,drop};
    if (api.host(&p)!=0) fail(e); /* host takes/releases c on all paths */
}
JNIEXPORT jlong JNICALL EXPORT(adoptFd)(JNIEnv *e, jclass cls, jint fd) {
    (void)e; (void)cls;
    if (fd<0) return 0;
    if (!atomic_load(&ready)) { close(fd); return 0; }
    return (jlong)api.adopt(fd);
}
