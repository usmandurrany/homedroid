/*
 * hdroot: Homedroid's root-mode launcher (Homedroid runs it through su when root mode is on).
 *
 * Replaces proot for long-running daemons on rooted phones. It runs as root only long enough to
 * build the daemon's filesystem view, then becomes the app's own user before the daemon starts:
 *
 *   1. unshare(CLONE_NEWNS) and make every mount private, so nothing leaks into the phone's
 *      mount table and everything disappears when the daemon exits;
 *   2. bind-mount each --bind SRC:DST into the rootfs (real kernel mounts, so no syscall
 *      tracing, real hard links, real /proc);
 *   3. set the OOM score, start a new session (so the app can signal the whole process group),
 *      and write that group's id to --pidfile;
 *   4. chroot, chdir, set PR_SET_NO_NEW_PRIVS, drop to --uid/--gid/--groups (all capabilities
 *      go with root, except any named by --caps, which stay as ambient capabilities so the
 *      daemon keeps exactly those), then exec the command after "--".
 *
 * Usage:
 *   hdroot --root DIR --uid N --gid N [--groups N,N,...] [--workdir DIR] [--pidfile FILE]
 *          [--oom N] [--caps NAME,...] [--bind SRC:DST]... -- PROGRAM [ARG]...
 *
 * --caps takes dac_override, net_admin, net_raw, net_bind_service and sys_nice.
 *
 * DST is a path inside DIR. A bind whose SRC is missing is skipped with a warning; a DST that
 * passes through a symlink inside the rootfs is refused, so an image can't point a root-owned
 * mount at the host.
 *
 * Plain C with no dependencies: it builds with the NDK for the phone and with gcc for tests.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <limits.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>
#include <linux/capability.h>
#include <sys/syscall.h>

#define MAX_BINDS 128
#define MAX_GROUPS 64

static void die(const char *what) {
    fprintf(stderr, "hdroot: %s: %s\n", what, strerror(errno));
    exit(126);
}

static void usage(const char *why) {
    fprintf(stderr, "hdroot: %s\n", why);
    exit(125);
}

static long number(const char *s, const char *flag) {
    char *end;
    errno = 0;
    long v = strtol(s, &end, 10);
    if (errno || *s == '\0' || *end != '\0') {
        fprintf(stderr, "hdroot: %s needs a number, got '%s'\n", flag, s);
        exit(125);
    }
    return v;
}

/*
 * Creates every component of [path] below [root] that doesn't exist, as a directory (or, for the
 * last component when [file] is set, an empty file). Fails if any existing component below
 * [root] is a symlink or the wrong type.
 */
static int prepare_target(const char *root, const char *dst, int file) {
    char path[PATH_MAX];
    size_t rootlen = strlen(root);
    if (dst[0] != '/' || strstr(dst, "/../") || strstr(dst, "/./") ||
        (strlen(dst) >= 3 && strcmp(dst + strlen(dst) - 3, "/..") == 0)) {
        fprintf(stderr, "hdroot: bad bind target '%s'\n", dst);
        return -1;
    }
    if (rootlen + strlen(dst) + 1 > sizeof path) {
        errno = ENAMETOOLONG;
        return -1;
    }
    strcpy(path, root);
    const char *p = dst;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *end = strchr(p, '/');
        size_t len = end ? (size_t)(end - p) : strlen(p);
        size_t cur = strlen(path);
        path[cur] = '/';
        memcpy(path + cur + 1, p, len);
        path[cur + 1 + len] = '\0';
        int last = end == NULL || end[strspn(end, "/")] == '\0';
        struct stat st;
        if (lstat(path, &st) == 0) {
            if (S_ISLNK(st.st_mode)) {
                fprintf(stderr, "hdroot: bind target '%s' passes through a symlink\n", dst);
                return -1;
            }
            if (!last && !S_ISDIR(st.st_mode)) {
                errno = ENOTDIR;
                return -1;
            }
        } else if (errno == ENOENT) {
            if (last && file) {
                int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0644);
                if (fd < 0) return -1;
                close(fd);
            } else if (mkdir(path, 0755) != 0 && errno != EEXIST) {
                return -1;
            }
        } else {
            return -1;
        }
        p += len;
    }
    return 0;
}

static void bind(const char *root, const char *spec) {
    const char *colon = strchr(spec, ':');
    char src[PATH_MAX], dst[PATH_MAX], target[PATH_MAX];
    if (colon) {
        size_t n = (size_t)(colon - spec);
        if (n >= sizeof src) usage("bind source too long");
        memcpy(src, spec, n);
        src[n] = '\0';
        snprintf(dst, sizeof dst, "%s", colon + 1);
    } else {
        snprintf(src, sizeof src, "%s", spec);
        snprintf(dst, sizeof dst, "%s", spec);
    }
    struct stat st;
    if (stat(src, &st) != 0) {
        fprintf(stderr, "hdroot: skipping bind of missing %s\n", src);
        return;
    }
    errno = 0;
    if (prepare_target(root, dst, !S_ISDIR(st.st_mode)) != 0) {
        if (errno) fprintf(stderr, "hdroot: bind target %s: %s\n", dst, strerror(errno));
        exit(126);
    }
    snprintf(target, sizeof target, "%s%s", root, dst);
    if (mount(src, target, NULL, MS_BIND | MS_REC, NULL) != 0) {
        fprintf(stderr, "hdroot: bind %s -> %s: %s\n", src, dst, strerror(errno));
        exit(126);
    }
}

/* Capability numbers for the names --caps accepts; 0 for an unknown name. */
static unsigned long long cap_bit(const char *name) {
    static const struct { const char *name; int cap; } known[] = {
        {"dac_override", CAP_DAC_OVERRIDE},
        {"net_admin", CAP_NET_ADMIN},
        {"net_raw", CAP_NET_RAW},
        {"net_bind_service", CAP_NET_BIND_SERVICE},
        {"sys_nice", CAP_SYS_NICE},
    };
    for (size_t k = 0; k < sizeof known / sizeof known[0]; k++)
        if (strcmp(name, known[k].name) == 0) return 1ULL << known[k].cap;
    return 0;
}

/* Keeps exactly [mask] after the switch to a non-root user: permitted, effective, inheritable and ambient. */
static void keep_caps(unsigned long long mask) {
    struct __user_cap_header_struct hdr = {_LINUX_CAPABILITY_VERSION_3, 0};
    struct __user_cap_data_struct data[2];
    memset(data, 0, sizeof data);
    for (int w = 0; w < 2; w++) {
        __u32 bits = (__u32)(mask >> (32 * w));
        data[w].permitted = data[w].effective = data[w].inheritable = bits;
    }
    if (syscall(SYS_capset, &hdr, data) != 0) die("capset");
    for (int cap = 0; cap < 64; cap++)
        if ((mask >> cap) & 1ULL)
            if (prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, cap, 0, 0) != 0) die("ambient capability");
}

static void write_file(const char *path, const char *text) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return;
    if (write(fd, text, strlen(text)) < 0) { /* best effort */ }
    close(fd);
}

int main(int argc, char **argv) {
    const char *root = NULL, *workdir = "/", *pidfile = NULL, *groups = NULL;
    const char *binds[MAX_BINDS];
    int nbinds = 0;
    long uid = -1, gid = -1, oom = 0;
    unsigned long long caps = 0;
    const char *capnames = NULL;
    int have_oom = 0, i;

    for (i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "--") == 0) { i++; break; }
        if (i + 1 >= argc) usage("missing value after option");
        const char *v = argv[++i];
        if (strcmp(a, "--root") == 0) root = v;
        else if (strcmp(a, "--workdir") == 0) workdir = v;
        else if (strcmp(a, "--pidfile") == 0) pidfile = v;
        else if (strcmp(a, "--uid") == 0) uid = number(v, a);
        else if (strcmp(a, "--gid") == 0) gid = number(v, a);
        else if (strcmp(a, "--groups") == 0) groups = v;
        else if (strcmp(a, "--oom") == 0) { oom = number(v, a); have_oom = 1; }
        else if (strcmp(a, "--caps") == 0) capnames = v;
        else if (strcmp(a, "--bind") == 0) {
            if (nbinds == MAX_BINDS) usage("too many binds");
            binds[nbinds++] = v;
        } else {
            fprintf(stderr, "hdroot: unknown option %s\n", a);
            return 125;
        }
    }
    if (!root || root[0] != '/') usage("--root must be an absolute path");
    if (uid <= 0 || gid <= 0) usage("--uid and --gid must name the app's own (non-root) user");
    if (i >= argc) usage("no program after --");

    gid_t gl[MAX_GROUPS];
    int ng = 0;
    if (groups && *groups) {
        char buf[1024];
        snprintf(buf, sizeof buf, "%s", groups);
        char *save = NULL;
        for (char *t = strtok_r(buf, ",", &save); t; t = strtok_r(NULL, ",", &save)) {
            if (ng == MAX_GROUPS) usage("too many groups");
            gl[ng++] = (gid_t)number(t, "--groups");
        }
    }

    if (capnames && *capnames) {
        char buf[256];
        char *save = NULL;
        snprintf(buf, sizeof buf, "%s", capnames);
        for (char *t = strtok_r(buf, ",", &save); t; t = strtok_r(NULL, ",", &save)) {
            unsigned long long bit = cap_bit(t);
            if (!bit) {
                fprintf(stderr, "hdroot: unknown capability %s\n", t);
                return 125;
            }
            caps |= bit;
        }
    }

    if (unshare(CLONE_NEWNS) != 0) die("unshare");
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) != 0) die("make mounts private");
    for (int b = 0; b < nbinds; b++) bind(root, binds[b]);

    if (have_oom) {
        char text[16];
        snprintf(text, sizeof text, "%ld\n", oom);
        write_file("/proc/self/oom_score_adj", text);
    }

    /*
     * A new session makes the daemon's pid its process group, which the app signals to stop it.
     * su often starts us as a group leader already, where setsid() fails: then a child takes
     * over, and this process only waits to pass on the child's exit status.
     */
    if (setsid() < 0) {
        if (errno != EPERM) die("setsid");
        pid_t child = fork();
        if (child < 0) die("fork");
        if (child > 0) {
            int status;
            while (waitpid(child, &status, 0) < 0) if (errno != EINTR) die("waitpid");
            if (WIFEXITED(status)) return WEXITSTATUS(status);
            return 128 + WTERMSIG(status);
        }
        if (setsid() < 0) die("setsid");
    }
    if (pidfile) {
        char text[24];
        int n = snprintf(text, sizeof text, "%d\n", (int)getpid());
        char tmp[PATH_MAX];
        snprintf(tmp, sizeof tmp, "%s.tmp", pidfile);
        int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0644);
        if (fd < 0) die(tmp);
        if (write(fd, text, (size_t)n) != n || fchown(fd, (uid_t)uid, (gid_t)gid) != 0) die(tmp);
        close(fd);
        if (rename(tmp, pidfile) != 0) die(pidfile);
    }

    if (chroot(root) != 0) die("chroot");
    if (chdir(workdir) != 0 && chdir("/") != 0) die("chdir");
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) die("no_new_privs");
    if (caps && prctl(PR_SET_KEEPCAPS, 1, 0, 0, 0) != 0) die("keepcaps");
    if (setgroups((size_t)ng, gl) != 0) die("setgroups");
    if (setresgid((gid_t)gid, (gid_t)gid, (gid_t)gid) != 0) die("setgid");
    if (setresuid((uid_t)uid, (uid_t)uid, (uid_t)uid) != 0) die("setuid");
    if (caps) keep_caps(caps);
    if (getuid() == 0 || geteuid() == 0) {
        fprintf(stderr, "hdroot: still root after dropping privileges\n");
        return 126;
    }

    execv(argv[i], &argv[i]);
    fprintf(stderr, "hdroot: exec %s: %s\n", argv[i], strerror(errno));
    return 127;
}
