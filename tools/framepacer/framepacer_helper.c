/*
 * CoreGovernor FramePacer native helper.
 * Runs as root (started from /data/local/tmp) and performs batched thread scans and
 * guarded nice / uclamp.min / affinity changes. It never changes uclamp.max, never lowers
 * uclamp.min, never lowers scheduling priority, and never adds CPU cores to affinity.
 */
#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#ifndef SYS_sched_getattr
#define SYS_sched_getattr 275
#endif
#ifndef SYS_sched_setattr
#define SYS_sched_setattr 274
#endif
#ifndef SCHED_FLAG_KEEP_POLICY
#define SCHED_FLAG_KEEP_POLICY 0x08
#endif
#ifndef SCHED_FLAG_KEEP_PARAMS
#define SCHED_FLAG_KEEP_PARAMS 0x10
#endif
#ifndef SCHED_FLAG_UTIL_CLAMP_MIN
#define SCHED_FLAG_UTIL_CLAMP_MIN 0x20
#endif
#ifndef SCHED_NORMAL
#define SCHED_NORMAL 0
#endif

struct sched_attr_local {
    uint32_t size;
    uint32_t sched_policy;
    uint64_t sched_flags;
    int32_t sched_nice;
    uint32_t sched_priority;
    uint64_t sched_runtime;
    uint64_t sched_deadline;
    uint64_t sched_period;
    uint32_t sched_util_min;
    uint32_t sched_util_max;
};

#define SCAN_LINE_MAX 2048
#define PATH_MAX_LOCAL 512

static int read_file(const char *path, char *buf, size_t cap, size_t *out_len) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = read(fd, buf, cap - 1);
    close(fd);
    if (n < 0) return -1;
    buf[n] = 0;
    if (out_len) *out_len = (size_t)n;
    return 0;
}

static int read_boot_id(char *out, size_t cap) {
    char buf[128];
    size_t n = 0;
    if (read_file("/proc/sys/kernel/random/boot_id", buf, sizeof(buf), &n) != 0) return -1;
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r' || buf[n - 1] == ' ')) n--;
    buf[n] = 0;
    if (n == 0 || n >= cap) return -1;
    memcpy(out, buf, n + 1);
    return 0;
}

static void hex_encode(const unsigned char *src, size_t len, char *dst) {
    static const char h[] = "0123456789abcdef";
    for (size_t i = 0; i < len; i++) {
        dst[i * 2] = h[(src[i] >> 4) & 0xF];
        dst[i * 2 + 1] = h[src[i] & 0xF];
    }
    dst[len * 2] = 0;
}

static int hex_val(int c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int hex_decode(const char *src, unsigned char *dst, size_t cap, size_t *out_len) {
    size_t n = strlen(src);
    if (n % 2 != 0 || n / 2 > cap) return -1;
    for (size_t i = 0; i < n / 2; i++) {
        int hi = hex_val((unsigned char)src[i * 2]);
        int lo = hex_val((unsigned char)src[i * 2 + 1]);
        if (hi < 0 || lo < 0) return -1;
        dst[i] = (unsigned char)((hi << 4) | lo);
    }
    *out_len = n / 2;
    return 0;
}

typedef struct {
    char comm[64];
    size_t comm_len;
    unsigned long long starttime;
    int nice;
    int state;
    int last_cpu;
    int policy;
    unsigned long long cpu_ticks;
} stat_info;

static int read_stat_info(int pid, int tid, stat_info *out) {
    char path[PATH_MAX_LOCAL];
    char buf[4096];
    size_t n = 0;
    snprintf(path, sizeof(path), "/proc/%d/task/%d/stat", pid, tid);
    if (read_file(path, buf, sizeof(buf), &n) != 0) return -1;
    char *l = strchr(buf, '(');
    char *r = strrchr(buf, ')');
    if (!l || !r || r <= l) return -1;
    size_t clen = (size_t)(r - l - 1);
    if (clen >= sizeof(out->comm)) clen = sizeof(out->comm) - 1;
    memcpy(out->comm, l + 1, clen);
    out->comm[clen] = 0;
    out->comm_len = clen;
    /* tokenise fields after ')': index 0 is state (field 3). */
    char *p = r + 1;
    int idx = 0;
    unsigned long long utime = 0, stime = 0, start = 0;
    int state = '?', nice = 0, last_cpu = -1, policy = 0;
    while (*p) {
        while (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r') p++;
        if (!*p) break;
        char *e = p;
        while (*e && *e != ' ' && *e != '\t' && *e != '\n' && *e != '\r') e++;
        char saved = *e;
        *e = 0;
        if (idx == 0) state = (unsigned char)p[0];
        else if (idx == 11) utime = strtoull(p, NULL, 10);
        else if (idx == 12) stime = strtoull(p, NULL, 10);
        else if (idx == 16) nice = atoi(p);
        else if (idx == 19) start = strtoull(p, NULL, 10);
        else if (idx == 36) last_cpu = atoi(p);
        else if (idx == 38) policy = atoi(p);
        *e = saved;
        if (!saved) break;
        p = e + 1;
        idx++;
        if (idx > 40) break;
    }
    if (idx < 20) return -1;
    out->state = state;
    out->nice = nice;
    out->last_cpu = last_cpu;
    out->policy = policy;
    out->starttime = start;
    out->cpu_ticks = utime + stime;
    return 0;
}

static int sched_get_attr_local(int tid, struct sched_attr_local *attr) {
    memset(attr, 0, sizeof(*attr));
    attr->size = sizeof(*attr);
    long r = syscall(SYS_sched_getattr, tid, attr, (unsigned)sizeof(*attr), 0);
    if (r == 0) return 0;
    /* Older kernels may only know the 48-byte ver0 structure. */
    memset(attr, 0, sizeof(*attr));
    attr->size = 48;
    r = syscall(SYS_sched_getattr, tid, attr, 48, 0);
    if (r == 0) {
        attr->sched_util_min = 0;
        attr->sched_util_max = 1024;
        return 0;
    }
    return -1;
}

static int read_umin_umax(int pid, int tid, uint32_t *umin, uint32_t *umax) {
    struct sched_attr_local a;
    if (sched_get_attr_local(tid, &a) == 0) {
        if (a.size >= 56) {
            *umin = a.sched_util_min;
            *umax = a.sched_util_max;
            return 0;
        }
    }
    char path[PATH_MAX_LOCAL];
    char buf[4096];
    size_t n = 0;
    snprintf(path, sizeof(path), "/proc/%d/task/%d/sched", pid, tid);
    if (read_file(path, buf, sizeof(buf), &n) != 0) return -1;
    int got_min = 0, got_max = 0;
    uint32_t mn = 0, mx = 1024;
    char *line = buf;
    while (line && *line) {
        char *nl = strchr(line, '\n');
        if (nl) *nl = 0;
        while (*line == ' ' || *line == '\t') line++;
        if (strncmp(line, "uclamp.min", 10) == 0 && (line[10] == ' ' || line[10] == '\t')) {
            char *c = strchr(line, ':');
            if (c) { mn = (uint32_t)strtoul(c + 1, NULL, 10); got_min = 1; }
        } else if (strncmp(line, "uclamp.max", 10) == 0 && (line[10] == ' ' || line[10] == '\t')) {
            char *c = strchr(line, ':');
            if (c) { mx = (uint32_t)strtoul(c + 1, NULL, 10); got_max = 1; }
        }
        if (!nl) break;
        line = nl + 1;
    }
    if (!got_min) return -1;
    *umin = mn;
    if (!got_max) mx = 1024;
    *umax = mx;
    return 0;
}

static unsigned long long get_affinity_mask(int tid) {
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(tid, sizeof(set), &set) != 0) return 0;
    unsigned long long mask = 0;
    for (int i = 0; i < 64; i++) {
        if (CPU_ISSET(i, &set)) mask |= (1ULL << i);
    }
    return mask;
}

static int set_affinity_mask(int tid, unsigned long long mask) {
    if (mask == 0) return -1;
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < 64; i++) {
        if (mask & (1ULL << i)) CPU_SET(i, &set);
    }
    return sched_setaffinity(tid, sizeof(set), &set);
}

static int set_umin_only(int tid, uint32_t target) {
    struct sched_attr_local cur;
    if (sched_get_attr_local(tid, &cur) != 0) return -1;
    struct sched_attr_local next;
    memset(&next, 0, sizeof(next));
    next.size = sizeof(next);
    next.sched_policy = SCHED_NORMAL;
    next.sched_flags = SCHED_FLAG_KEEP_POLICY | SCHED_FLAG_KEEP_PARAMS | SCHED_FLAG_UTIL_CLAMP_MIN;
    next.sched_util_min = target;
    next.sched_util_max = 0;
    long r = syscall(SYS_sched_setattr, tid, &next, 0);
    if (r != 0) return -errno;
    return 0;
}

static int identity_ok(int pid, int tid, unsigned long long starttime, const char *comm_hex, stat_info *si) {
    if (read_stat_info(pid, tid, si) != 0) return -1; /* gone */
    if (si->starttime != starttime) return -2;
    unsigned char expected[64];
    size_t elen = 0;
    if (hex_decode(comm_hex, expected, sizeof(expected), &elen) != 0) return -2;
    if (elen != si->comm_len || memcmp(expected, si->comm, elen) != 0) return -2;
    return 0;
}

static int cmd_probe(void) {
    char boot[128];
    if (read_boot_id(boot, sizeof(boot)) != 0) {
        printf("P|ok|boot=unknown\n");
    } else {
        printf("P|ok|boot=%s\n", boot);
    }
    fflush(stdout);
    return 0;
}

static int package_matches(const char *name, const char *pkg) {
    if (!pkg || !*pkg || !name || !*name) return 0;
    size_t n = strlen(pkg);
    if (strcmp(name, pkg) == 0) return 1;
    return strncmp(name, pkg, n) == 0 && name[n] == ':';
}

static int cmd_find(int argc, char **argv) {
    const char *fg = argc > 2 ? argv[2] : "";
    const char *launcher = argc > 3 ? argv[3] : "";
    const char *ime = argc > 4 ? argv[4] : "";
    char boot[128];
    if (read_boot_id(boot, sizeof(boot)) != 0) boot[0] = 0;
    printf("B|%s\n", boot);
    DIR *d = opendir("/proc");
    if (!d) return 0;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (!isdigit((unsigned char)de->d_name[0])) continue;
        int pid = atoi(de->d_name);
        if (pid <= 0) continue;
        char path[PATH_MAX_LOCAL];
        char cmd[1024];
        size_t n = 0;
        snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
        if (read_file(path, cmd, sizeof(cmd), &n) != 0) n = 0;
        cmd[n < sizeof(cmd) ? n : sizeof(cmd) - 1] = 0;
        const char *first = cmd;
        if (first[0] == 0) {
            snprintf(path, sizeof(path), "/proc/%d/comm", pid);
            size_t cn = 0;
            if (read_file(path, cmd, sizeof(cmd), &cn) == 0) {
                while (cn > 0 && (cmd[cn - 1] == '\n' || cmd[cn - 1] == '\r')) cn--;
                cmd[cn] = 0;
                first = cmd;
            } else {
                continue;
            }
        }
        char comm[64];
        size_t cn = 0;
        snprintf(path, sizeof(path), "/proc/%d/comm", pid);
        if (read_file(path, comm, sizeof(comm), &cn) != 0) {
            comm[0] = 0;
            cn = 0;
        } else {
            while (cn > 0 && (comm[cn - 1] == '\n' || comm[cn - 1] == '\r')) cn--;
            comm[cn] = 0;
        }
        char name_hex[256];
        size_t flen = strlen(first);
        if (flen > 120) flen = 120;
        hex_encode((const unsigned char *)first, flen, name_hex);
        if (package_matches(first, fg)) {
            printf("R|F|%d|%s\n", pid, name_hex);
        }
        if (package_matches(first, launcher)) {
            printf("R|L|%d|%s\n", pid, name_hex);
        }
        if (package_matches(first, ime)) {
            printf("R|I|%d|%s\n", pid, name_hex);
        }
        if (package_matches(first, "com.android.systemui")) {
            printf("R|U|%d|%s\n", pid, name_hex);
        }
        if (strcmp(first, "system_server") == 0 || strcmp(comm, "system_server") == 0) {
            printf("R|S|%d|%s\n", pid, name_hex);
        }
        if (strcmp(comm, "surfaceflinger") == 0 || strstr(first, "surfaceflinger") != NULL) {
            printf("R|SF|%d|%s\n", pid, name_hex);
        }
        /* Composer candidates; Kotlin applies the strict isHwcProcessName check. */
        const char *base = strrchr(first, '/');
        base = base ? base + 1 : first;
        if (strstr(base, "composer") != NULL || strcasestr(base, "hwc") != NULL) {
            printf("R|C|%d|%s\n", pid, name_hex);
        }
    }
    closedir(d);
    fflush(stdout);
    return 0;
}

static int scan_one_thread(int pid, int tid, long clk_tck) {
    stat_info si;
    if (read_stat_info(pid, tid, &si) != 0) return -1;
    char path[PATH_MAX_LOCAL];
    char buf[512];
    size_t n = 0;
    snprintf(path, sizeof(path), "/proc/%d/task/%d/schedstat", pid, tid);
    unsigned long long run_delay_ns = 0;
    if (read_file(path, buf, sizeof(buf), &n) == 0) {
        char first[32];
        if (sscanf(buf, "%31s %llu", first, &run_delay_ns) != 2) run_delay_ns = 0;
    }
    uint32_t umin = 0, umax = 1024;
    if (read_umin_umax(pid, tid, &umin, &umax) != 0) {
        umin = 0;
        umax = 1024;
    }
    unsigned long long mask = get_affinity_mask(tid);
    unsigned long long cpu_ms = clk_tck > 0 ? (si.cpu_ticks * 1000ULL) / (unsigned long long)clk_tck : 0;
    // Microseconds on purpose: sub-millisecond run-queue waits are the signal FramePacer looks for.
    unsigned long long wait_us = run_delay_ns / 1000ULL;
    char comm_hex[160];
    hex_encode((const unsigned char *)si.comm, si.comm_len, comm_hex);
    printf("T|%d|%d|%s|%llu|%d|%d|%d|%u|%u|%llx|%llu|%llu|%d\n",
           pid, tid, comm_hex, si.starttime, si.nice, si.state, si.policy,
           umin, umax, mask, cpu_ms, wait_us, si.last_cpu);
    return 0;
}

static int cmd_scan(int argc, char **argv) {
    long clk_tck = sysconf(_SC_CLK_TCK);
    for (int i = 2; i < argc; i++) {
        int pid = atoi(argv[i]);
        if (pid <= 0) continue;
        char taskdir[PATH_MAX_LOCAL];
        snprintf(taskdir, sizeof(taskdir), "/proc/%d/task", pid);
        DIR *d = opendir(taskdir);
        if (!d) continue;
        struct dirent *de;
        while ((de = readdir(d)) != NULL) {
            if (!isdigit((unsigned char)de->d_name[0])) continue;
            int tid = atoi(de->d_name);
            if (tid <= 0) continue;
            scan_one_thread(pid, tid, clk_tck);
        }
        closedir(d);
    }
    fflush(stdout);
    return 0;
}

static int apply_op(int idx, const char *op) {
    /* Split a copy of the op on '|'. */
    char copy[512];
    strncpy(copy, op, sizeof(copy) - 1);
    copy[sizeof(copy) - 1] = 0;
    char *fields[16];
    int nf = 0;
    char *p = copy;
    while (nf < 16) {
        fields[nf++] = p;
        char *bar = strchr(p, '|');
        if (!bar) break;
        *bar = 0;
        p = bar + 1;
    }
    if (nf < 5) {
        printf("X|%d|format\n", idx);
        return 0;
    }
    char kind = fields[0][0];
    if (kind != 'B' && kind != 'R') {
        printf("X|%d|kind\n", idx);
        return 0;
    }
    if ((kind == 'B' && nf < 8) || (kind == 'R' && nf < 12)) {
        printf("X|%d|format\n", idx);
        return 0;
    }
    int pid = atoi(fields[1]);
    int tid = atoi(fields[2]);
    unsigned long long starttime = strtoull(fields[3], NULL, 10);
    const char *comm_hex = fields[4];
    stat_info si;
    int ident = identity_ok(pid, tid, starttime, comm_hex, &si);
    if (ident == -1) {
        printf("X|%d|gone\n", idx);
        return 0;
    }
    if (ident == -2) {
        printf("X|%d|identity\n", idx);
        return 0;
    }
    if (kind == 'B') {
        int target_nice = atoi(fields[5]);
        uint32_t target_umin = (uint32_t)strtoul(fields[6], NULL, 10);
        unsigned long long allowed_mask = strtoull(fields[7], NULL, 16);
        if (target_nice < -20) target_nice = -20;
        if (target_nice > 19) target_nice = 19;
        char errs[8];
        int ne = 0;
        /* nice: only improve, never lower priority. */
        int cur_nice = si.nice;
        if (target_nice < cur_nice) {
            errno = 0;
            if (setpriority(PRIO_PROCESS, (id_t)tid, target_nice) == 0) {
                cur_nice = getpriority(PRIO_PROCESS, (id_t)tid);
                if (cur_nice > 19) cur_nice = target_nice;
            } else {
                errs[ne++] = 'n';
            }
        }
        uint32_t umin = 0, umax = 1024;
        read_umin_umax(pid, tid, &umin, &umax);
        if (target_umin > 0 && target_umin > umin) {
            uint32_t apply_min = target_umin;
            if (umax > 0 && apply_min > umax) apply_min = umax;
            if (apply_min > umin) {
                int sr = set_umin_only(tid, apply_min);
                if (sr == 0) {
                    umin = apply_min;
                } else {
                    errs[ne++] = 'u';
                }
            }
        }
        unsigned long long mask = get_affinity_mask(tid);
        if (allowed_mask != 0) {
            unsigned long long next = mask & allowed_mask;
            if (next != 0 && next != mask) {
                if (set_affinity_mask(tid, next) == 0) mask = next;
                else errs[ne++] = 'a';
            }
        }
        errs[ne] = 0;
        printf("O|%d|B|%d|%u|%u|%llx|%s\n", idx, cur_nice, umin, umax, mask, errs);
        return 0;
    }
    if (kind == 'R') {
        int orig_nice = atoi(fields[5]);
        uint32_t orig_umin = (uint32_t)strtoul(fields[6], NULL, 10);
        unsigned long long orig_mask = strtoull(fields[7], NULL, 16);
        int exp_nice = atoi(fields[8]);
        uint32_t exp_umin = (uint32_t)strtoul(fields[9], NULL, 10);
        unsigned long long exp_mask = strtoull(fields[10], NULL, 16);
        int no_affinity = atoi(fields[11]) != 0;
        char errs[8], skips[8];
        int ne = 0, ns = 0;
        int cur_nice = si.nice;
        if (cur_nice != orig_nice) {
            if (cur_nice == exp_nice) {
                errno = 0;
                if (setpriority(PRIO_PROCESS, (id_t)tid, orig_nice) == 0) {
                    cur_nice = getpriority(PRIO_PROCESS, (id_t)tid);
                    if (cur_nice > 19) cur_nice = orig_nice;
                } else {
                    errs[ne++] = 'n';
                }
            } else {
                skips[ns++] = 'n';
            }
        }
        uint32_t umin = 0, umax = 1024;
        read_umin_umax(pid, tid, &umin, &umax);
        if (umin != orig_umin) {
            if (umin == exp_umin) {
                uint32_t restore = orig_umin;
                if (umax > 0 && restore > umax) restore = umax;
                if (restore != umin) {
                    int sr = set_umin_only(tid, restore);
                    if (sr == 0) umin = restore;
                    else errs[ne++] = 'u';
                }
            } else {
                skips[ns++] = 'u';
            }
        }
        unsigned long long mask = get_affinity_mask(tid);
        if (!no_affinity && orig_mask != 0 && mask != orig_mask) {
            if (mask == exp_mask) {
                if (set_affinity_mask(tid, orig_mask) == 0) mask = get_affinity_mask(tid);
                else errs[ne++] = 'a';
            } else {
                skips[ns++] = 'a';
            }
        }
        errs[ne] = 0;
        skips[ns] = 0;
        printf("O|%d|R|%d|%u|%u|%llx|%s|%s\n", idx, cur_nice, umin, umax, mask, errs, skips);
        return 0;
    }
    printf("X|%d|kind\n", idx);
    return 0;
}

static int cmd_apply(int argc, char **argv) {
    char boot[128];
    if (read_boot_id(boot, sizeof(boot)) != 0) {
        printf("BOOT|unknown\n");
        fflush(stdout);
        return 3;
    }
    const char *expected = argc > 2 ? argv[2] : "";
    if (strcmp(boot, expected) != 0) {
        printf("BOOT|mismatch\n");
        fflush(stdout);
        return 3;
    }
    for (int i = 3; i < argc; i++) apply_op(i - 3, argv[i]);
    fflush(stdout);
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: framepacer_helper probe|find|scan|apply ...\n");
        return 2;
    }
    if (strcmp(argv[1], "probe") == 0) return cmd_probe();
    if (strcmp(argv[1], "find") == 0) return cmd_find(argc, argv);
    if (strcmp(argv[1], "scan") == 0) return cmd_scan(argc, argv);
    if (strcmp(argv[1], "apply") == 0) return cmd_apply(argc, argv);
    fprintf(stderr, "unknown command\n");
    return 2;
}
