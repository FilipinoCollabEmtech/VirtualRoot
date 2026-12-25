#ifndef VIRTUALROOT_FAKEROOTHOOK_H
#define VIRTUALROOT_FAKEROOTHOOK_H

#include <jni.h>
#include <string>

/**
 * Native half of fake root:
 *  - libc identity spoofing (getuid/geteuid/getgid/getegid -> 0)
 *  - libc path spoofing (access/faccessat/stat/lstat/fstatat report root artifacts as present)
 *  - ART JNI hooks for java.io.UnixFileSystem existence/access checks and
 *    java.lang.UNIXProcess.forkAndExec (fake su / id / whoami / which / getprop rewriting)
 */
class FakeRootHook {
public:
    static void init(JNIEnv *env);
    static void setEnabled(bool enabled, const std::string &helperScriptPath);
    static bool isEnabled();

    /**
     * Returns newline separated native diagnostics: configuration, live libc probe results
     * (getuid/access/stat through the hooks) and hook hit counters. Used by the in-process
     * introspection API (VirtualRootDebug) and the host Debug Root Console.
     */
    static std::string diagnostics();
};

#endif
