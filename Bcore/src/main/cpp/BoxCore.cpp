



#include "BoxCore.h"
#include "Log.h"
#include "IO.h"
#include <jni.h>
#include <string>
#include <JniHook/JniHook.h>
#include <Hook/VMClassLoaderHook.h>
#include <Hook/UnixFileSystemHook.h>
#include <Hook/FileSystemHook.h>
#include <Hook/BinderHook.h>
#include <Hook/DexFileHook.h>
#include <Hook/RuntimeHook.h>
#include <sys/uio.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>
#include <errno.h>
#include <stdint.h>
#include "Utils/HexDump.h"
#include "Utils/VirtualSpoof.h"
#include "Utils/LinkerReservationHook.h"
#include "hidden_api.h"

struct {
    JavaVM *vm;
    jclass NativeCoreClass;
    jmethodID getCallingUidId;
    jmethodID redirectPathString;
    jmethodID redirectPathFile;
    jmethodID loadEmptyDex;
    jmethodID loadEmptyDexL;
    int api_level;
} VMEnv;


JNIEnv *getEnv() {
    JNIEnv *env;
    VMEnv.vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    return env;
}

JNIEnv *ensureEnvCreated() {
    JNIEnv *env = getEnv();
    if (env == NULL) {
        VMEnv.vm->AttachCurrentThread(&env, NULL);
    }
    return env;
}

int BoxCore::getCallingUid(JNIEnv *env, int orig) {
    env = ensureEnvCreated();
    return env->CallStaticIntMethod(VMEnv.NativeCoreClass, VMEnv.getCallingUidId, orig);
}

jstring BoxCore::redirectPathString(JNIEnv *env, jstring path) {
    env = ensureEnvCreated();
    return (jstring) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathString, path);
}

jobject BoxCore::redirectPathFile(JNIEnv *env, jobject path) {
    env = ensureEnvCreated();
    return env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathFile, path);
}

jlongArray BoxCore::loadEmptyDex(JNIEnv *env) {
    env = ensureEnvCreated();
    return (jlongArray) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.loadEmptyDex);
}

int BoxCore::getApiLevel() {
    return VMEnv.api_level;
}

JavaVM *BoxCore::getJavaVM() {
    return VMEnv.vm;
}

void nativeHook(JNIEnv *env) {
    BaseHook::init(env);
    UnixFileSystemHook::init(env);
    FileSystemHook::init();
    VMClassLoaderHook::init(env);

    BinderHook::init(env);
    DexFileHook::init(env);
}

void hideXposed(JNIEnv *env, jclass clazz) {
    ALOGD("set hideXposed");
    VMClassLoaderHook::hideXposed();
}

void init(JNIEnv *env, jobject clazz, jint api_level) {
    ALOGD("NativeCore init.");
    VMEnv.api_level = api_level;
    VMEnv.NativeCoreClass = (jclass) env->NewGlobalRef(env->FindClass(VMCORE_CLASS));
    VMEnv.getCallingUidId = env->GetStaticMethodID(VMEnv.NativeCoreClass, "getCallingUid", "(I)I");
    VMEnv.redirectPathString = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                      "(Ljava/lang/String;)Ljava/lang/String;");
    VMEnv.redirectPathFile = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                    "(Ljava/io/File;)Ljava/io/File;");
    VMEnv.loadEmptyDex = env->GetStaticMethodID(VMEnv.NativeCoreClass, "loadEmptyDex",
                                                "()[J");

    JniHook::InitJniHook(env, api_level);
}

void addIORule(JNIEnv *env, jclass clazz, jstring target_path,
               jstring relocate_path) {
    ALOGD("set addIORule");
    if (target_path == nullptr || relocate_path == nullptr) {
        return;
    }
    const char *target = env->GetStringUTFChars(target_path, nullptr);
    if (target == nullptr) {
        return;
    }
    const char *relocate = env->GetStringUTFChars(relocate_path, nullptr);
    if (relocate == nullptr) {
        env->ReleaseStringUTFChars(target_path, target);
        return;
    }
    IO::addRule(target, relocate);
    env->ReleaseStringUTFChars(target_path, target);
    env->ReleaseStringUTFChars(relocate_path, relocate);
}

void enableIO(JNIEnv *env, jclass clazz) {
    ALOGD("set enableIO");
    IO::init(env);
    nativeHook(env);
}

bool disableHiddenApi(JNIEnv *env, jclass clazz) {
    ALOGD("set disableHiddenApi");
    if(!disable_hidden_api(env)){
        ALOGD("set disableHiddenApi Fail!!!");
        return false;
    }
    return true;
}

bool disableResourceLoading(JNIEnv *env, jclass clazz) {
    ALOGD("set disableResourceLoading");
    if(!disable_resource_loading()){
        ALOGD("set disableResourceLoading Fail!!!");
        return false;
    }
    return true;
}

void enableChromiumLinkerReservationCompatibility(JNIEnv *env, jclass clazz,
                                                  jstring nativeLibraryDirectory) {
    const char *directory = nativeLibraryDirectory == nullptr
            ? nullptr : env->GetStringUTFChars(nativeLibraryDirectory, nullptr);
    installChromiumLinkerReservationHook(directory);
    if (directory != nullptr) {
        env->ReleaseStringUTFChars(nativeLibraryDirectory, directory);
    }
}

void setDeviceSpoof(JNIEnv *env, jclass clazz,
                    jstring manufacturer,
                    jstring brand,
                    jstring model,
                    jstring device,
                    jstring product,
                    jstring fingerprint,
                    jstring serial) {
    const char *c_manufacturer = manufacturer ? env->GetStringUTFChars(manufacturer, JNI_FALSE) : nullptr;
    const char *c_brand = brand ? env->GetStringUTFChars(brand, JNI_FALSE) : nullptr;
    const char *c_model = model ? env->GetStringUTFChars(model, JNI_FALSE) : nullptr;
    const char *c_device = device ? env->GetStringUTFChars(device, JNI_FALSE) : nullptr;
    const char *c_product = product ? env->GetStringUTFChars(product, JNI_FALSE) : nullptr;
    const char *c_fingerprint = fingerprint ? env->GetStringUTFChars(fingerprint, JNI_FALSE) : nullptr;
    const char *c_serial = serial ? env->GetStringUTFChars(serial, JNI_FALSE) : nullptr;

    setDeviceSpoofValues(c_manufacturer, c_brand, c_model, c_device, c_product, c_fingerprint, c_serial);

    if (manufacturer) env->ReleaseStringUTFChars(manufacturer, c_manufacturer);
    if (brand) env->ReleaseStringUTFChars(brand, c_brand);
    if (model) env->ReleaseStringUTFChars(model, c_model);
    if (device) env->ReleaseStringUTFChars(device, c_device);
    if (product) env->ReleaseStringUTFChars(product, c_product);
    if (fingerprint) env->ReleaseStringUTFChars(fingerprint, c_fingerprint);
    if (serial) env->ReleaseStringUTFChars(serial, c_serial);
}

#ifndef __NR_process_vm_readv
#if defined(__aarch64__)
#define __NR_process_vm_readv 270
#elif defined(__arm__)
#define __NR_process_vm_readv 376
#elif defined(__x86_64__)
#define __NR_process_vm_readv 310
#elif defined(__i386__)
#define __NR_process_vm_readv 347
#endif
#endif
#ifndef __NR_process_vm_writev
#if defined(__aarch64__)
#define __NR_process_vm_writev 271
#elif defined(__arm__)
#define __NR_process_vm_writev 377
#elif defined(__x86_64__)
#define __NR_process_vm_writev 311
#elif defined(__i386__)
#define __NR_process_vm_writev 348
#endif
#endif

// process_vm_readv/writev are only exposed in bionic headers from API 23, while this module
// builds against API 21. Issue the raw syscall instead; if the kernel or seccomp blocks it the
// call fails with an errno and the Java layer falls back to /proc/self/mem.
static ssize_t vrProcessVmReadv(pid_t pid, const struct iovec *local, unsigned long liovcnt,
                                const struct iovec *remote, unsigned long riovcnt) {
#ifdef __NR_process_vm_readv
    return (ssize_t) syscall(__NR_process_vm_readv, pid, local, liovcnt, remote, riovcnt, 0UL);
#else
    errno = ENOSYS;
    return -1;
#endif
}

static ssize_t vrProcessVmWritev(pid_t pid, const struct iovec *local, unsigned long liovcnt,
                                 const struct iovec *remote, unsigned long riovcnt) {
#ifdef __NR_process_vm_writev
    return (ssize_t) syscall(__NR_process_vm_writev, pid, local, liovcnt, remote, riovcnt, 0UL);
#else
    errno = ENOSYS;
    return -1;
#endif
}

/**
 * In-process memory access for the VirtualRoot memory API. Uses process_vm_readv /
 * process_vm_writev against getpid() so guest processes can inspect their own address space
 * without root or ptrace. Returns -1 when the syscall is unavailable/blocked so the Java caller
 * can fall back to /proc/self/mem.
 */
jint readMemory(JNIEnv *env, jclass clazz, jlong addr, jbyteArray buffer, jint offset, jint length) {
    if (buffer == nullptr || addr <= 0 || offset < 0 || length <= 0) {
        return -1;
    }
    jsize arrayLength = env->GetArrayLength(buffer);
    if (offset > arrayLength || length > arrayLength - offset) {
        return -1;
    }
    void *ptr = env->GetPrimitiveArrayCritical(buffer, nullptr);
    if (ptr == nullptr) {
        return -1;
    }
    struct iovec local = { (void *) ((char *) ptr + offset), (size_t) length };
    struct iovec remote = { (void *) (uintptr_t) addr, (size_t) length };
    ssize_t n = vrProcessVmReadv(getpid(), &local, 1, &remote, 1);
    env->ReleasePrimitiveArrayCritical(buffer, ptr, 0);
    if (n < 0) {
        return -1;
    }
    return (jint) n;
}

jint writeMemory(JNIEnv *env, jclass clazz, jlong addr, jbyteArray data, jint offset, jint length) {
    if (data == nullptr || addr <= 0 || offset < 0 || length <= 0) {
        return -1;
    }
    jsize arrayLength = env->GetArrayLength(data);
    if (offset > arrayLength || length > arrayLength - offset) {
        return -1;
    }
    void *ptr = env->GetPrimitiveArrayCritical(data, nullptr);
    if (ptr == nullptr) {
        return -1;
    }
    struct iovec local = { (void *) ((char *) ptr + offset), (size_t) length };
    struct iovec remote = { (void *) (uintptr_t) addr, (size_t) length };
    ssize_t n = vrProcessVmWritev(getpid(), &local, 1, &remote, 1);
    env->ReleasePrimitiveArrayCritical(data, ptr, 0);
    if (n < 0) {
        return -1;
    }
    return (jint) n;
}

static JNINativeMethod gMethods[] = {
        {"disableHiddenApi", "()Z",                               (void *) disableHiddenApi},
        {"readMemory", "(J[BII)I",                                (void *) readMemory},
        {"writeMemory", "(J[BII)I",                               (void *) writeMemory},
        {"disableResourceLoading", "()Z",                         (void *) disableResourceLoading},
        {"enableChromiumLinkerReservationCompatibility", "(Ljava/lang/String;)V", (void *) enableChromiumLinkerReservationCompatibility},
        {"hideXposed", "()V",                                     (void *) hideXposed},
        {"addIORule",  "(Ljava/lang/String;Ljava/lang/String;)V", (void *) addIORule},
        {"enableIO",   "()V",                                     (void *) enableIO},
        {"init",       "(I)V",                                    (void *) init},
        {"setDeviceSpoof", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V", (void *) setDeviceSpoof},
};

int registerNativeMethods(JNIEnv *env, const char *className,
                          JNINativeMethod *gMethods, int numMethods) {
    jclass clazz;
    clazz = env->FindClass(className);
    if (clazz == nullptr) {
        return JNI_FALSE;
    }
    if (env->RegisterNatives(clazz, gMethods, numMethods) < 0) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

int registerNatives(JNIEnv *env) {
    if (!registerNativeMethods(env, VMCORE_CLASS, gMethods,
                               sizeof(gMethods) / sizeof(gMethods[0])))
        return JNI_FALSE;
    return JNI_TRUE;
}

void registerMethod(JNIEnv *jenv) {
    registerNatives(jenv);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    VMEnv.vm = vm;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_EVERSION;
    }
    registerMethod(env);
    return JNI_VERSION_1_6;
}
