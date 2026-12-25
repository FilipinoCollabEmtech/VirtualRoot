#!/system/bin/sh
# VirtualRoot fake-root helper.
# Invoked by the native exec hook as:
#   /system/bin/sh <this-script> <mode> [args...]
# Modes: su | sh | id | whoami | which | getprop

SCRIPT="$0"

trim_str() {
    printf '%s' "$1" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//'
}

print_id() {
    case "$1" in
        -u|--user) echo 0 ;;
        -g|--group) echo 0 ;;
        -un|-nu|--user-name) echo root ;;
        -gn|-ng|--group-name) echo root ;;
        -G|--groups) echo 0 ;;
        *) echo "uid=0(root) gid=0(root) groups=0(root) context=u:r:su:s0" ;;
    esac
}

print_prop() {
    case "$1" in
        "")
            /system/bin/getprop ;;
        ro.debuggable) echo 1 ;;
        ro.secure) echo 0 ;;
        ro.build.tags) echo test-keys ;;
        ro.build.type) echo userdebug ;;
        ro.adb.secure) echo 0 ;;
        service.adb.root) echo 1 ;;
        ro.boot.selinux|ro.boot.androidboot.selinux|ro.build.selinux) echo 0 ;;
        ro.boot.verifiedbootstate) echo orange ;;
        ro.boot.flash.locked) echo 0 ;;
        ro.boot.veritymode) echo disabled ;;
        *) /system/bin/getprop "$1" ;;
    esac
}

run_string() {
    RUN_CMD="$1"
    RUN_TRIMMED=$(trim_str "$RUN_CMD")
    case "$RUN_TRIMMED" in
        "")
            exit 0 ;;
        id|id\ *|/system/bin/id|/system/bin/id\ *|/system/xbin/id|/system/xbin/id\ *|/sbin/id|/sbin/id\ *)
            eval "set -- $RUN_TRIMMED" 2>/dev/null || exit 0
            [ $# -gt 0 ] && shift
            print_id "$1"
            exit 0 ;;
        whoami|whoami\ *|/system/bin/whoami|/system/bin/whoami\ *)
            echo root
            exit 0 ;;
        "which su"|"command -v su"|"/system/bin/which su"|"/system/xbin/which su")
            echo /system/xbin/su
            exit 0 ;;
        "which magisk"|"command -v magisk"|"which magiskhide"|"command -v magiskhide"|"which resetprop"|"command -v resetprop"|"/system/bin/which magisk")
            echo /sbin/magisk
            exit 0 ;;
        getprop\ ro.*|getprop\ service.*|getprop\ init.*)
            eval "set -- $RUN_TRIMMED" 2>/dev/null || exit 0
            [ $# -gt 0 ] && shift
            print_prop "$1"
            exit 0 ;;
        su|su\ *|/system/bin/su|/system/bin/su\ *|/system/xbin/su|/system/xbin/su\ *|/sbin/su|/sbin/su\ *|/su/bin/su|/su/bin/su\ *|/system/sbin/su|/system/sbin/su\ *|/vendor/bin/su|/vendor/bin/su\ *)
            RUN_REST="${RUN_TRIMMED#*su}"
            eval "set -- $RUN_REST" 2>/dev/null || exit 0
            do_su "$@"
            exit $? ;;
        *)
            exec /system/bin/sh -c "$RUN_CMD" ;;
    esac
}

do_su() {
    DO_SU_CMD=""
    while [ $# -gt 0 ]; do
        case "$1" in
            -c)
                shift
                if [ $# -gt 0 ]; then
                    DO_SU_CMD="$1"
                    shift
                fi
                break ;;
            --version|-v)
                echo "VirtualRoot fake su 1.0 (uid 0)"
                return 0 ;;
            --help|-h)
                echo "usage: su [WHO [COMMAND-ARGS...]]"
                return 0 ;;
            -s|-t|-u|-g|-G|-Z|-C|-M)
                shift
                if [ $# -gt 0 ]; then
                    shift
                fi ;;
            -l|-m|-mm|-mount-master|-p|-pi|--login|--preserve-environment)
                shift ;;
            --)
                shift
                break ;;
            -*)
                shift ;;
            *)
                if [ "$1" = "0" ] || [ "$1" = "root" ] || [ "$1" = "system" ]; then
                    shift
                    continue
                fi
                break ;;
        esac
    done
    if [ -z "$DO_SU_CMD" ] && [ $# -gt 0 ]; then
        DO_SU_CMD="$*"
    fi
    if [ -z "$DO_SU_CMD" ]; then
        # No command: emulate a root shell over stdin.
        while IFS= read -r DO_SU_LINE; do
            [ "$DO_SU_LINE" = "exit" ] && break
            ( run_string "$DO_SU_LINE" ) 2>&1
        done
        return 0
    fi
    run_string "$DO_SU_CMD"
}

MODE="$1"
if [ $# -gt 0 ]; then
    shift
fi

case "$MODE" in
    su)
        do_su "$@" ;;
    sh)
        if [ "$1" = "-c" ]; then
            shift
            if [ $# -gt 0 ]; then
                run_string "$1"
            fi
        else
            exec /system/bin/sh "$@"
        fi ;;
    id)
        print_id "$1" ;;
    whoami)
        echo root ;;
    which)
        case "$1" in
            su) echo /system/xbin/su ;;
            magisk|magiskhide|resetprop) echo /sbin/magisk ;;
            *) /system/bin/which "$@" 2>/dev/null ;;
        esac ;;
    getprop)
        print_prop "$1" ;;
    magisk)
        case "$1" in
            -v|--version) echo "25.2:MAGISK" ;;
            -V) echo "25200" ;;
            --path|-p) echo "/sbin" ;;
            *) exit 0 ;;
        esac ;;
    magiskhide)
        exit 0 ;;
    *)
        exec /system/bin/sh "$@" ;;
esac
