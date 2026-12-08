/*
 * cgbinder - freeze / thaw the BINDER side of a process (what Android's CachedAppOptimizer does before it freezes
 * a cached app). While a process is binder-frozen the kernel rejects new synchronous calls to it at once, so a
 * caller such as System UI gets an error back instead of waiting until the app runs again.
 *
 *   cgbinder f <pid> [timeout_ms]   freeze binder  (exit 0 ok, 11 = calls still in flight, 1 = not supported)
 *   cgbinder t <pid> [timeout_ms]   thaw binder
 *
 * Freestanding (no libc): raw aarch64 Linux syscalls only. Build: see build.sh
 */
typedef unsigned int u32;
typedef long sl;

#define SYS_ioctl  29
#define SYS_openat 56
#define SYS_close  57
#define SYS_exit_group 94
#define AT_FDCWD (-100)
#define O_RDWR 2
#define O_CLOEXEC 02000000
#define BINDER_FREEZE 0x400c620eUL  /* _IOW('b', 14, struct binder_freeze_info) */

struct binder_freeze_info { u32 pid; u32 enable; u32 timeout_ms; };

static sl sc4(sl n, sl a, sl b, sl c, sl d) {
    register sl x8 __asm__("x8") = n;
    register sl x0 __asm__("x0") = a;
    register sl x1 __asm__("x1") = b;
    register sl x2 __asm__("x2") = c;
    register sl x3 __asm__("x3") = d;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory", "cc");
    return x0;
}

static u32 num(const char *s) {
    u32 v = 0;
    while (*s >= '0' && *s <= '9') v = v * 10 + (u32)(*s++ - '0');
    return v;
}

static void quit(int c) { for (;;) sc4(SYS_exit_group, c, 0, 0, 0); }

void c_main(long *sp) {
    long argc = sp[0];
    char **argv = (char **)(sp + 1);
    if (argc < 3) quit(2);
    int enable = argv[1][0] == 'f';
    struct binder_freeze_info info;
    info.pid = num(argv[2]);
    info.enable = (u32)enable;
    info.timeout_ms = argc > 3 ? num(argv[3]) : 100;
    if (info.pid == 0) quit(2);
    sl fd = sc4(SYS_openat, AT_FDCWD, (sl)"/dev/binder", O_RDWR | O_CLOEXEC, 0);
    if (fd < 0) quit(1);
    sl r = sc4(SYS_ioctl, fd, (sl)BINDER_FREEZE, (sl)&info, 0);
    sc4(SYS_close, fd, 0, 0, 0);
    if (r == 0) quit(0);
    if (r == -11) quit(11); /* EAGAIN: a synchronous call is still in flight, try again later */
    quit(1);
}

__asm__(".globl _start\n_start:\n mov x0, sp\n bl c_main\n");
