#include "FakeRootHook.h"

#include <atomic>
#include <cctype>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <string>
#include <vector>

#include <fcntl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#include "Dobby/dobby.h"
#include "JniHook/JniHook.h"
#include "Log.h"
#include "Utils/VirtualSpoof.h"
#include "xdl.h"

#define FAKE_ROOT_TAG "FakeRootHook"
#define FR_LOG(...) __android_log_print(ANDROID_LOG_DEBUG, FAKE_ROOT_TAG, __VA_ARGS__)

static std::atomic<bool> g_fake_root_enabled(false);
static std::string g_helper_script_path;
static std::string g_fake_bin_dir;
static std::string g_shell_path = "/system/bin/sh";

// Introspection counters. They make it possible to prove from inside a guest process that the
// native hooks are actually intercepting libc/JNI calls (see FakeRootHook::diagnostics()).
static std::atomic<unsigned long long> g_uid_hook_hits(0);
static std::atomic<unsigned long long> g_artifact_hook_hits(0);
static std::atomic<unsigned long long> g_exec_rewrites(0);
static std::atomic<unsigned long long> g_env_rewrites(0);
static std::atomic<int> g_libc_hooks_ok(0);

// Keep in sync with FakeRootArtifacts.java and Bcore/src/main/assets/fakeroot/fake_root.sh.
static const char *kRootPaths[] = {
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/system/sbin/su",
        "/vendor/bin/su",
        "/system/bin/.ext/.su",
        "/system/usr/we-need-root/su-backup",
        "/system/xbin/daemonsu",
        "/system/bin/daemonsu",
        "/system/xbin/sugote",
        "/system/xbin/sugote-mksh",
        "/system/bin/sugote-mksh",
        "/system/xbin/mu",
        "/system/bin/supersu",
        "/system/xbin/supersu",
        "/data/local/su",
        "/data/local/bin/su",
        "/data/local/xbin/su",
        "/system/sd/xbin/su",
        "/system/bin/failsafe/su",
        "/system/app/Superuser.apk",
        "/system/app/SuperSU.apk",
        "/system/app/SuperSU/SuperSU.apk",
        "/system/app/Superuser/Superuser.apk",
        "/system/app/Kinguser.apk",
        "/system/app/Magisk.apk",
        "/system/etc/init.d/99SuperSUDaemon",
        "/system/etc/.installed_su_daemon",
        "/system/bin/magisk",
        "/system/xbin/magisk",
        "/sbin/magisk",
        "/sbin/.magisk",
        "/cache/.disable_magisk",
        "/cache/magisk.log",
        "/init.magisk.rc",
        "/data/adb/magisk",
        "/data/adb/magisk.img",
        "/data/adb/magisk.db",
        "/data/adb/modules",
        "/data/adb/su",
        "/data/adb/su/su",
        "/data/adb/su/bin/su",
        "/data/data/com.topjohnwu.magisk",
        "/data/data/eu.chainfire.supersu",
        "/data/data/com.noshufou.android.su",
};

// Subset of root artifact paths that are directories. Keep in sync with FakeRootArtifacts.java.
static const char *kRootDirs[] = {
        "/sbin/.magisk",
        "/data/adb/magisk",
        "/data/adb/modules",
        "/data/adb/su",
        "/data/data/com.topjohnwu.magisk",
        "/data/data/eu.chainfire.supersu",
        "/data/data/com.noshufou.android.su",
};

static const char *kRootProps[] = {
        "ro.debuggable",
        "ro.secure",
        "ro.build.tags",
        "ro.build.type",
        "ro.adb.secure",
        "service.adb.root",
        "ro.boot.selinux",
        "ro.boot.androidboot.selinux",
        "ro.build.selinux",
        "ro.boot.verifiedbootstate",
        "ro.boot.flash.locked",
        "ro.boot.veritymode",
};

static bool isRootArtifactPath(const char *path) {
    if (path == nullptr || path[0] != '/') {
        return false;
    }
    const size_t count = sizeof(kRootPaths) / sizeof(kRootPaths[0]);
    for (size_t i = 0; i < count; ++i) {
        if (strcmp(path, kRootPaths[i]) == 0) {
            return true;
        }
    }
    return false;
}

static bool isRootArtifactDir(const char *path) {
    if (path == nullptr || path[0] != '/') {
        return false;
    }
    const size_t count = sizeof(kRootDirs) / sizeof(kRootDirs[0]);
    for (size_t i = 0; i < count; ++i) {
        if (strcmp(path, kRootDirs[i]) == 0) {
            return true;
        }
    }
    return false;
}

static bool isSpoofedPropName(const std::string &name) {
    const size_t count = sizeof(kRootProps) / sizeof(kRootProps[0]);
    for (size_t i = 0; i < count; ++i) {
        if (name == kRootProps[i]) {
            return true;
        }
    }
    return false;
}

static std::string baseName(const std::string &path) {
    size_t pos = path.find_last_of('/');
    return pos == std::string::npos ? path : path.substr(pos + 1);
}

// ---------------------------------------------------------------------------
// libc hooks (installed once, active only while g_fake_root_enabled is true)
// ---------------------------------------------------------------------------

using GetIdFn = unsigned int (*)();
using GetResIdFn = int (*)(unsigned int *, unsigned int *, unsigned int *);
using AccessFn = int (*)(const char *, int);
using FaccessatFn = int (*)(int, const char *, int, int);
using StatFn = int (*)(const char *, struct stat *);
using FstatatFn = int (*)(int, const char *, struct stat *, int);

static GetIdFn orig_getuid = nullptr;
static GetIdFn orig_geteuid = nullptr;
static GetIdFn orig_getgid = nullptr;
static GetIdFn orig_getegid = nullptr;
static GetResIdFn orig_getresuid = nullptr;
static GetResIdFn orig_getresgid = nullptr;
static AccessFn orig_access = nullptr;
static FaccessatFn orig_faccessat = nullptr;
static StatFn orig_stat = nullptr;
static StatFn orig_lstat = nullptr;
static FstatatFn orig_fstatat = nullptr;
static std::atomic<bool> g_libc_hooks_installed(false);

static unsigned int vr_new_getuid() {
    if (g_fake_root_enabled.load(std::memory_order_relaxed)) {
        g_uid_hook_hits.fetch_add(1, std::memory_order_relaxed);
        return 0;
    }
    return orig_getuid != nullptr ? orig_getuid() : 0;
}

static unsigned int vr_new_geteuid() {
    if (g_fake_root_enabled.load(std::memory_order_relaxed)) {
        g_uid_hook_hits.fetch_add(1, std::memory_order_relaxed);
        return 0;
    }
    return orig_geteuid != nullptr ? orig_geteuid() : 0;
}

static unsigned int vr_new_getgid() {
    if (g_fake_root_enabled.load(std::memory_order_relaxed)) {
        g_uid_hook_hits.fetch_add(1, std::memory_order_relaxed);
        return 0;
    }
    return orig_getgid != nullptr ? orig_getgid() : 0;
}

static unsigned int vr_new_getegid() {
    if (g_fake_root_enabled.load(std::memory_order_relaxed)) {
        g_uid_hook_hits.fetch_add(1, std::memory_order_relaxed);
        return 0;
    }
    return orig_getegid != nullptr ? orig_getegid() : 0;
}

static int vr_new_getresuid(unsigned int *ruid, unsigned int *euid, unsigned int *suid) {
    if (g_fake_root_enabled.load(std::memory_order_relaxed)) {
        g_uid_hook_hits.fetch_add(1, std::memory_order_relaxed);
        if (ruid != nullptr) *ruid = 0;
        if (euid != nullptr) *euid = 0;
        if (suid != nullptr) *suid = 0;
        return 0;
    }
    if (orig_getresuid == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    return orig_getresuid(ruid, euid, suid);
}

static int vr_new_getresgid(unsigned int *rgid, unsigned int *egid, unsigned int *sgid) {
    if (g_fake_root_enabled.load(std::memory_order_relaxed)) {
        g_uid_hook_hits.fetch_add(1, std::memory_order_relaxed);
        if (rgid != nullptr) *rgid = 0;
        if (egid != nullptr) *egid = 0;
        if (sgid != nullptr) *sgid = 0;
        return 0;
    }
    if (orig_getresgid == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    return orig_getresgid(rgid, egid, sgid);
}

static int vr_new_access(const char *pathname, int mode) {
    if (g_fake_root_enabled.load(std::memory_order_relaxed) && isRootArtifactPath(pathname)) {
        g_artifact_hook_hits.fetch_add(1, std::memory_order_relaxed);
        return 0;
    }
    if (orig_access == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    return orig_access(pathname, mode);
}

static int vr_new_faccessat(int dirfd, const char *pathname, int mode, int flags) {
    if (g_fake_root_enabled.load(std::memory_order_relaxed) && isRootArtifactPath(pathname)) {
        g_artifact_hook_hits.fetch_add(1, std::memory_order_relaxed);
        return 0;
    }
    if (orig_faccessat == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    return orig_faccessat(dirfd, pathname, mode, flags);
}

static void fillFakeRootStat(struct stat *buf, bool directory) {
    if (buf == nullptr) {
        return;
    }
    memset(buf, 0, sizeof(struct stat));
    buf->st_dev = 0;
    buf->st_ino = 0;
    buf->st_mode = directory ? (S_IFDIR | 0755) : (S_IFREG | 0755);
    buf->st_nlink = directory ? 2 : 1;
    buf->st_uid = 0;
    buf->st_gid = 0;
    buf->st_rdev = 0;
    buf->st_size = directory ? 4096 : 1024;
    buf->st_blksize = 4096;
    buf->st_blocks = directory ? 8 : 2;
    time_t now = time(nullptr);
    buf->st_atime = now;
    buf->st_mtime = now;
    buf->st_ctime = now;
}

static int vr_new_stat(const char *pathname, struct stat *buf) {
    if (g_fake_root_enabled.load(std::memory_order_relaxed) && isRootArtifactPath(pathname)) {
        g_artifact_hook_hits.fetch_add(1, std::memory_order_relaxed);
        fillFakeRootStat(buf, isRootArtifactDir(pathname));
        return 0;
    }
    if (orig_stat == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    return orig_stat(pathname, buf);
}

static int vr_new_lstat(const char *pathname, struct stat *buf) {
    if (g_fake_root_enabled.load(std::memory_order_relaxed) && isRootArtifactPath(pathname)) {
        g_artifact_hook_hits.fetch_add(1, std::memory_order_relaxed);
        fillFakeRootStat(buf, isRootArtifactDir(pathname));
        return 0;
    }
    if (orig_lstat == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    return orig_lstat(pathname, buf);
}

static int vr_new_fstatat(int dirfd, const char *pathname, struct stat *buf, int flags) {
    if (g_fake_root_enabled.load(std::memory_order_relaxed) && isRootArtifactPath(pathname)) {
        g_artifact_hook_hits.fetch_add(1, std::memory_order_relaxed);
        fillFakeRootStat(buf, isRootArtifactDir(pathname));
        return 0;
    }
    if (orig_fstatat == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    return orig_fstatat(dirfd, pathname, buf, flags);
}

template<typename Function>
static bool installLibcHook(void *handle, const char *symbol, void *replacement,
                            Function *original) {
    void *target = xdl_sym(handle, symbol, nullptr);
    if (target == nullptr) {
        FR_LOG("libc symbol %s not found", symbol);
        return false;
    }
    void *trampoline = nullptr;
    int result = DobbyHook(target, replacement, &trampoline);
    if (result != 0 || trampoline == nullptr) {
        FR_LOG("DobbyHook failed for %s (result=%d)", symbol, result);
        return false;
    }
    *original = reinterpret_cast<Function>(trampoline);
    g_libc_hooks_ok.fetch_add(1, std::memory_order_relaxed);
    FR_LOG("hooked libc %s", symbol);
    return true;
}

static void installLibcHooks() {
    bool expected = false;
    if (!g_libc_hooks_installed.compare_exchange_strong(expected, true)) {
        return;
    }
    void *handle = xdl_open("libc.so", XDL_DEFAULT);
    if (handle == nullptr) {
        FR_LOG("xdl_open(libc.so) failed");
        return;
    }
    installLibcHook(handle, "getuid", reinterpret_cast<void *>(vr_new_getuid), &orig_getuid);
    installLibcHook(handle, "geteuid", reinterpret_cast<void *>(vr_new_geteuid), &orig_geteuid);
    installLibcHook(handle, "getgid", reinterpret_cast<void *>(vr_new_getgid), &orig_getgid);
    installLibcHook(handle, "getegid", reinterpret_cast<void *>(vr_new_getegid), &orig_getegid);
    installLibcHook(handle, "getresuid", reinterpret_cast<void *>(vr_new_getresuid), &orig_getresuid);
    installLibcHook(handle, "getresgid", reinterpret_cast<void *>(vr_new_getresgid), &orig_getresgid);
    installLibcHook(handle, "access", reinterpret_cast<void *>(vr_new_access), &orig_access);
    installLibcHook(handle, "faccessat", reinterpret_cast<void *>(vr_new_faccessat), &orig_faccessat);
    installLibcHook(handle, "stat", reinterpret_cast<void *>(vr_new_stat), &orig_stat);
    installLibcHook(handle, "lstat", reinterpret_cast<void *>(vr_new_lstat), &orig_lstat);
    installLibcHook(handle, "fstatat", reinterpret_cast<void *>(vr_new_fstatat), &orig_fstatat);
    xdl_close(handle);
}

// ---------------------------------------------------------------------------
// JNI hook: java.io.UnixFileSystem.getBooleanAttributes0 / checkAccess0
// ---------------------------------------------------------------------------

HOOK_JNI(jint, vrUfsGetBooleanAttributes0, JNIEnv *env, jobject obj, jstring path) {
    if (g_fake_root_enabled.load(std::memory_order_relaxed) && path != nullptr) {
        const char *c_path = env->GetStringUTFChars(path, nullptr);
        bool fake = isRootArtifactPath(c_path);
        bool dir = fake && isRootArtifactDir(c_path);
        if (c_path != nullptr) {
            env->ReleaseStringUTFChars(path, c_path);
        }
        if (fake) {
            g_artifact_hook_hits.fetch_add(1, std::memory_order_relaxed);
            // UnixFileSystem.BA_EXISTS | BA_DIRECTORY (0x04) or BA_REGULAR (0x02)
            return 0x01 | (dir ? 0x04 : 0x02);
        }
    }
    if (orig_vrUfsGetBooleanAttributes0 == nullptr) {
        return 0;
    }
    return orig_vrUfsGetBooleanAttributes0(env, obj, path);
}

HOOK_JNI(jboolean, vrUfsCheckAccess0, JNIEnv *env, jobject obj, jobject file, jint access) {
    if (g_fake_root_enabled.load(std::memory_order_relaxed) && file != nullptr) {
        jclass fileClass = env->FindClass("java/io/File");
        if (fileClass != nullptr) {
            jmethodID getPath = env->GetMethodID(fileClass, "getPath", "()Ljava/lang/String;");
            if (getPath != nullptr) {
                jstring path = static_cast<jstring>(env->CallObjectMethod(file, getPath));
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
                if (path != nullptr) {
                    const char *c_path = env->GetStringUTFChars(path, nullptr);
                    bool fake = isRootArtifactPath(c_path);
                    if (c_path != nullptr) {
                        env->ReleaseStringUTFChars(path, c_path);
                    }
                    env->DeleteLocalRef(path);
                    if (fake) {
                        g_artifact_hook_hits.fetch_add(1, std::memory_order_relaxed);
                        return JNI_TRUE;
                    }
                }
            }
            env->DeleteLocalRef(fileClass);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }
    if (orig_vrUfsCheckAccess0 == nullptr) {
        return JNI_FALSE;
    }
    return orig_vrUfsCheckAccess0(env, obj, file, access);
}

// ---------------------------------------------------------------------------
// JNI hook: java.lang.UNIXProcess.forkAndExec (fake su and friends)
// ---------------------------------------------------------------------------

static bool readByteArray(JNIEnv *env, jbyteArray array, std::string &out) {
    if (array == nullptr) {
        return false;
    }
    jsize length = env->GetArrayLength(array);
    out.resize(static_cast<size_t>(length));
    if (length > 0) {
        env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte *>(&out[0]));
    }
    return !env->ExceptionCheck();
}

static jbyteArray newCString(JNIEnv *env, const std::string &text) {
    jbyteArray array = env->NewByteArray(static_cast<jsize>(text.size() + 1));
    if (array == nullptr) {
        return nullptr;
    }
    if (!text.empty()) {
        env->SetByteArrayRegion(array, 0, static_cast<jsize>(text.size()),
                                reinterpret_cast<const jbyte *>(text.data()));
    }
    jbyte nul = 0;
    env->SetByteArrayRegion(array, static_cast<jsize>(text.size()), 1, &nul);
    return array;
}

static std::vector<std::string> splitNulBlock(const std::string &block, int count) {
    std::vector<std::string> out;
    size_t start = 0;
    for (int i = 0; i < count && start < block.size(); ++i) {
        size_t end = block.find('\0', start);
        if (end == std::string::npos) {
            end = block.size();
        }
        out.push_back(block.substr(start, end - start));
        start = end + 1;
    }
    return out;
}

static jbyteArray makeNulBlock(JNIEnv *env, const std::vector<std::string> &items) {
    std::string block;
    for (const std::string &item : items) {
        block.append(item);
        block.push_back('\0');
    }
    jbyteArray array = env->NewByteArray(static_cast<jsize>(block.size()));
    if (array == nullptr) {
        return nullptr;
    }
    if (!block.empty()) {
        env->SetByteArrayRegion(array, 0, static_cast<jsize>(block.size()),
                                reinterpret_cast<const jbyte *>(block.data()));
    }
    return array;
}

/**
 * Returns a copy of the child environment block with {@code g_fake_bin_dir} prepended to PATH
 * (a default PATH entry is appended when the child had none), or nullptr when the environment is
 * unchanged. {@code envcOut} receives the entry count of the returned block.
 */
static jbyteArray buildEnvWithFakePath(JNIEnv *env, jbyteArray envBlockArray, jint envc,
                                       jint *envcOut) {
    if (envcOut != nullptr) {
        *envcOut = envc;
    }
    if (envBlockArray == nullptr || envc <= 0 || g_fake_bin_dir.empty()) {
        return nullptr;
    }
    std::string block;
    if (!readByteArray(env, envBlockArray, block)) {
        return nullptr;
    }
    std::vector<std::string> entries;
    size_t start = 0;
    bool hasPath = false;
    for (int i = 0; i < envc; ++i) {
        size_t end = block.find('\0', start);
        if (end == std::string::npos) {
            end = block.size();
        }
        std::string entry = block.substr(start, end - start);
        if (entry.compare(0, 5, "PATH=") == 0) {
            entry = "PATH=" + g_fake_bin_dir + ":" + entry.substr(5);
            hasPath = true;
        }
        entries.push_back(entry);
        start = end + 1;
    }
    if (!hasPath) {
        entries.push_back("PATH=" + g_fake_bin_dir
                          + ":/sbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin:/vendor/xbin");
    }
    if (envcOut != nullptr) {
        *envcOut = static_cast<jint>(entries.size());
    }
    g_env_rewrites.fetch_add(1, std::memory_order_relaxed);
    return makeNulBlock(env, entries);
}

static std::string trimCopy(const std::string &value) {
    size_t start = 0;
    size_t end = value.size();
    while (start < end && std::isspace(static_cast<unsigned char>(value[start]))) {
        ++start;
    }
    while (end > start && std::isspace(static_cast<unsigned char>(value[end - 1]))) {
        --end;
    }
    return value.substr(start, end - start);
}

static bool isRootRelatedShellCommand(const std::string &command) {
    size_t stop = command.find_first_of(";&|`\n");
    std::string first = stop == std::string::npos ? command : command.substr(0, stop);
    first = trimCopy(first);
    if (first.empty()) {
        return false;
    }
    std::vector<std::string> tokens;
    size_t i = 0;
    while (i < first.size() && tokens.size() < 4) {
        while (i < first.size() && std::isspace(static_cast<unsigned char>(first[i]))) {
            ++i;
        }
        if (i >= first.size()) {
            break;
        }
        if (first[i] == '\'' || first[i] == '"') {
            char quote = first[i++];
            size_t start = i;
            while (i < first.size() && first[i] != quote) {
                ++i;
            }
            tokens.push_back(first.substr(start, i - start));
            if (i < first.size()) {
                ++i;
            }
        } else {
            size_t start = i;
            while (i < first.size() && !std::isspace(static_cast<unsigned char>(first[i]))) {
                ++i;
            }
            tokens.push_back(first.substr(start, i - start));
        }
    }
    if (tokens.empty()) {
        return false;
    }
    const std::string cmd = baseName(tokens[0]);
    if (cmd == "id" || cmd == "whoami" || cmd == "su" || cmd == "magisk" || cmd == "magiskhide"
            || cmd == "resetprop") {
        return true;
    }
    if (cmd == "which" && tokens.size() > 1) {
        const std::string arg = baseName(tokens[1]);
        return arg == "su" || arg == "magisk" || arg == "magiskhide" || arg == "resetprop";
    }
    if (cmd == "command" && tokens.size() > 2 && tokens[1] == "-v") {
        const std::string arg = baseName(tokens[2]);
        return arg == "su" || arg == "magisk" || arg == "magiskhide" || arg == "resetprop";
    }
    if (cmd == "getprop" && tokens.size() > 1) {
        return tokens[1].compare(0, 3, "ro.") == 0 || tokens[1].compare(0, 8, "service.") == 0;
    }
    return false;
}

HOOK_JNI(jint, vrForkAndExec, JNIEnv *env, jobject obj,
         jbyteArray progArray, jbyteArray argBlockArray, jint argc,
         jbyteArray envBlockArray, jint envc, jbyteArray dirArray,
         jintArray fdsArray, jboolean redirectErrorStream) {
    if (!g_fake_root_enabled.load(std::memory_order_relaxed) || g_helper_script_path.empty()
            || orig_vrForkAndExec == nullptr) {
        return orig_vrForkAndExec(env, obj, progArray, argBlockArray, argc, envBlockArray, envc,
                                  dirArray, fdsArray, redirectErrorStream);
    }

    std::string progBytes;
    std::string argBytes;
    if (!readByteArray(env, progArray, progBytes) || !readByteArray(env, argBlockArray, argBytes)) {
        return orig_vrForkAndExec(env, obj, progArray, argBlockArray, argc, envBlockArray, envc,
                                  dirArray, fdsArray, redirectErrorStream);
    }
    std::string prog(progBytes.c_str()); // stop at the first NUL
    std::vector<std::string> args = splitNulBlock(argBytes, argc);
    jint effectiveEnvCount = envc;
    jbyteArray newEnvBlock = buildEnvWithFakePath(env, envBlockArray, envc, &effectiveEnvCount);
    jbyteArray effectiveEnvBlock = newEnvBlock != nullptr ? newEnvBlock : envBlockArray;
    std::string newProg = prog;
    std::vector<std::string> newArgs;
    bool rewrite = false;
    const std::string base = baseName(prog);

    if (base == "su" || base == "id" || base == "whoami") {
        newProg = g_shell_path;
        newArgs.push_back(g_helper_script_path);
        newArgs.push_back(base);
        for (const std::string &arg : args) {
            newArgs.push_back(arg);
        }
        rewrite = true;
    } else if (base == "which" && !args.empty()) {
        const std::string arg = baseName(args[0]);
        if (arg == "su" || arg == "magisk" || arg == "magiskhide" || arg == "resetprop") {
            newProg = g_shell_path;
            newArgs.push_back(g_helper_script_path);
            newArgs.push_back("which");
            newArgs.push_back(arg);
            rewrite = true;
        }
    } else if (base == "getprop" && !args.empty()) {
        if (args[0].compare(0, 3, "ro.") == 0 || args[0].compare(0, 8, "service.") == 0) {
            newProg = g_shell_path;
            newArgs.push_back(g_helper_script_path);
            newArgs.push_back("getprop");
            newArgs.push_back(args[0]);
            rewrite = true;
        }
    } else if (base == "sh" || base == "mksh" || base == "bash") {
        for (size_t i = 0; i + 1 < args.size(); ++i) {
            if (args[i] == "-c") {
                if (isRootRelatedShellCommand(args[i + 1])) {
                    newProg = g_shell_path;
                    newArgs.push_back(g_helper_script_path);
                    newArgs.push_back("sh");
                    newArgs.push_back("-c");
                    newArgs.push_back(args[i + 1]);
                    rewrite = true;
                }
                break;
            }
        }
    }

    if (!rewrite) {
        jint result = orig_vrForkAndExec(env, obj, progArray, argBlockArray, argc,
                                         effectiveEnvBlock, effectiveEnvCount, dirArray, fdsArray,
                                         redirectErrorStream);
        if (newEnvBlock != nullptr) env->DeleteLocalRef(newEnvBlock);
        return result;
    }

    g_exec_rewrites.fetch_add(1, std::memory_order_relaxed);
    FR_LOG("rewriting exec: %s -> helper mode %s (%zu args)", prog.c_str(), base.c_str(),
           newArgs.size());
    jbyteArray newProgArray = newCString(env, newProg);
    jbyteArray newArgBlock = makeNulBlock(env, newArgs);
    if (newProgArray == nullptr || newArgBlock == nullptr) {
        if (newProgArray != nullptr) env->DeleteLocalRef(newProgArray);
        if (newArgBlock != nullptr) env->DeleteLocalRef(newArgBlock);
        if (newEnvBlock != nullptr) env->DeleteLocalRef(newEnvBlock);
        return orig_vrForkAndExec(env, obj, progArray, argBlockArray, argc, envBlockArray, envc,
                                  dirArray, fdsArray, redirectErrorStream);
    }
    jint result = orig_vrForkAndExec(env, obj, newProgArray, newArgBlock,
                                     static_cast<jint>(newArgs.size()), effectiveEnvBlock,
                                     effectiveEnvCount, dirArray, fdsArray, redirectErrorStream);
    env->DeleteLocalRef(newProgArray);
    env->DeleteLocalRef(newArgBlock);
    if (newEnvBlock != nullptr) env->DeleteLocalRef(newEnvBlock);
    return result;
}

// ---------------------------------------------------------------------------
// Lifecycle
// ---------------------------------------------------------------------------

void FakeRootHook::setEnabled(bool enabled, const std::string &helperScriptPath) {
    std::string path = helperScriptPath;
    if (!path.empty()) {
        g_helper_script_path = path;
        size_t slash = path.find_last_of('/');
        if (slash != std::string::npos) {
            g_fake_bin_dir = path.substr(0, slash + 1) + "bin";
        }
    }
    g_fake_root_enabled.store(enabled, std::memory_order_relaxed);
    setFakeRootPropertySpoof(enabled);
    if (enabled) {
        installLibcHooks();
    }
    FR_LOG("fake root %s (helper=%s)", enabled ? "enabled" : "disabled",
           g_helper_script_path.c_str());
}

bool FakeRootHook::isEnabled() {
    return g_fake_root_enabled.load(std::memory_order_relaxed);
}

static void appendLine(std::string &out, const char *key, const std::string &value) {
    out += key;
    out += '=';
    out += value;
    out += '\n';
}

static void appendNumber(std::string &out, const char *key, long long value) {
    appendLine(out, key, std::to_string(value));
}

std::string FakeRootHook::diagnostics() {
    std::string out;
    appendLine(out, "enabled", g_fake_root_enabled.load(std::memory_order_relaxed) ? "1" : "0");
    appendLine(out, "helper", g_helper_script_path);
    appendLine(out, "bin", g_fake_bin_dir);
    appendNumber(out, "libc_hooks_ok", g_libc_hooks_ok.load(std::memory_order_relaxed));
    appendLine(out, "libc_hooks_attempted",
               g_libc_hooks_installed.load(std::memory_order_relaxed) ? "1" : "0");

    // Live probes. These go through the same libc entry points used by guest code, so they
    // prove whether the Dobby inline hooks are actually active in this process.
    appendNumber(out, "probe.getuid", static_cast<long long>(getuid()));
    appendNumber(out, "probe.geteuid", static_cast<long long>(geteuid()));
    appendNumber(out, "probe.getgid", static_cast<long long>(getgid()));
    appendNumber(out, "probe.getegid", static_cast<long long>(getegid()));

    errno = 0;
    int accessSu = access("/system/xbin/su", F_OK);
    int accessSuErrno = errno;
    appendNumber(out, "probe.access_su", accessSu);
    appendNumber(out, "probe.access_su_errno", accessSuErrno);

    struct stat st;
    memset(&st, 0, sizeof(st));
    errno = 0;
    int statSu = stat("/system/xbin/su", &st);
    appendNumber(out, "probe.stat_su", statSu);
    appendNumber(out, "probe.stat_su_errno", errno);
    if (statSu == 0) {
        appendNumber(out, "probe.stat_su.uid", static_cast<long long>(st.st_uid));
        appendNumber(out, "probe.stat_su.gid", static_cast<long long>(st.st_gid));
        appendNumber(out, "probe.stat_su.size", static_cast<long long>(st.st_size));
        appendNumber(out, "probe.stat_su.isdir", S_ISDIR(st.st_mode) ? 1 : 0);
        appendNumber(out, "probe.stat_su.isexec", (st.st_mode & 0111) != 0 ? 1 : 0);
    }

    memset(&st, 0, sizeof(st));
    errno = 0;
    int statDir = stat("/data/adb/modules", &st);
    appendNumber(out, "probe.stat_modules", statDir);
    appendNumber(out, "probe.stat_modules_errno", errno);
    if (statDir == 0) {
        appendNumber(out, "probe.stat_modules.isdir", S_ISDIR(st.st_mode) ? 1 : 0);
    }

    appendNumber(out, "hits.uid", static_cast<long long>(
            g_uid_hook_hits.load(std::memory_order_relaxed)));
    appendNumber(out, "hits.artifacts", static_cast<long long>(
            g_artifact_hook_hits.load(std::memory_order_relaxed)));
    appendNumber(out, "hits.exec_rewrites", static_cast<long long>(
            g_exec_rewrites.load(std::memory_order_relaxed)));
    appendNumber(out, "hits.env_rewrites", static_cast<long long>(
            g_env_rewrites.load(std::memory_order_relaxed)));
    return out;
}

void FakeRootHook::init(JNIEnv *env) {
    static std::atomic<bool> jni_hooks_installed(false);
    bool expected = false;
    if (!jni_hooks_installed.compare_exchange_strong(expected, true)) {
        return;
    }
    installLibcHooks();
    try {
        JniHook::HookJniFun(env, "java/io/UnixFileSystem", "getBooleanAttributes0",
                            "(Ljava/lang/String;)I", (void *) new_vrUfsGetBooleanAttributes0,
                            (void **) (&orig_vrUfsGetBooleanAttributes0), false);
    } catch (...) {
        FR_LOG("failed to hook UnixFileSystem.getBooleanAttributes0");
    }
    try {
        JniHook::HookJniFun(env, "java/io/UnixFileSystem", "checkAccess0",
                            "(Ljava/io/File;I)Z", (void *) new_vrUfsCheckAccess0,
                            (void **) (&orig_vrUfsCheckAccess0), false);
    } catch (...) {
        FR_LOG("failed to hook UnixFileSystem.checkAccess0");
    }
    try {
        JniHook::HookJniFun(env, "java/lang/UNIXProcess", "forkAndExec",
                            "([B[BI[BI[B[IZ)I", (void *) new_vrForkAndExec,
                            (void **) (&orig_vrForkAndExec), false);
    } catch (...) {
        FR_LOG("failed to hook UNIXProcess.forkAndExec");
    }
}
