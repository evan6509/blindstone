/* Linux/glibc preload IP interposer plus an AF_UNIX socket seccomp filter.
 * This is not a complete kernel network sandbox.
 * The guarded Java launcher also verifies the JVM syscall trace after exit. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <netdb.h>
#include <stddef.h>
#include <resolv.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <unistd.h>

static int log_fd = -1;
static int family;
static unsigned short port;
static struct in_addr ipv4;
static struct in6_addr ipv6;
static const char *allowed_address;

static void fatal(void) {
    static const char message[] = "Blindstone guard configuration refused\n";
    (void)!write(STDERR_FILENO, message, sizeof message - 1);
    _exit(125);
}

static void audit(const char *kind, const char *operation) {
    char line[160];
    int length = snprintf(line, sizeof line, "%s %s pid=%ld\n", kind, operation, (long)getpid());
    if (log_fd < 0 || length < 0 || (size_t)length >= sizeof line ||
        write(log_fd, line, (size_t)length) != length) fatal();
}

/* glibc's nscd client uses hidden socket/connect aliases and bypasses preload
 * wrappers. Deny creation of pathname-capable UNIX sockets in the kernel.
 * Connected socketpairs remain available for the JDK's internal wakeups.
 * This narrowly scoped filter is NOT an IP endpoint or namespace boundary:
 * IP connect/bind still rely on the wrappers below. */
static void confine_unix_sockets(void) {
#if defined(__x86_64__) && !defined(__ILP32__)
    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_X86_64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        /* x32 shares the audit architecture but a different syscall table. */
        BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, 0x40000000U, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_socket, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_UNIX, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EAFNOSUPPORT),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog program = {
        .len = (unsigned short)(sizeof filter / sizeof filter[0]), .filter = filter
    };
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) ||
        syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_TSYNC, &program))
        fatal();
    audit("READY", "seccomp-af-unix-socket");
#else
    /* Do not silently run without kernel enforcement on an untested ABI. */
    fatal();
#endif
}

__attribute__((constructor)) static void configure(void) {
    const char *number = getenv("BLINDSTONE_GUARD_PORT");
    const char *log = getenv("BLINDSTONE_GUARD_LOG");
    allowed_address = getenv("BLINDSTONE_GUARD_ADDRESS");
    if (!allowed_address || !number || !*number || !log || *log != '/') fatal();
    if (!strcmp(allowed_address, "127.0.0.1")) {
        family = AF_INET;
        if (inet_pton(family, allowed_address, &ipv4) != 1) fatal();
    } else if (!strcmp(allowed_address, "::1")) {
        family = AF_INET6;
        if (inet_pton(family, allowed_address, &ipv6) != 1) fatal();
    } else fatal();
    for (const char *c = number; *c; ++c) if (*c < '0' || *c > '9') fatal();
    char *end;
    errno = 0;
    unsigned long value = strtoul(number, &end, 10);
    if (errno || *end || value == 0 || value > 65535) fatal();
    port = htons((unsigned short)value);
    log_fd = open(log, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0600);
    struct stat status;
    if (log_fd < 0 || fstat(log_fd, &status) || !S_ISREG(status.st_mode)) fatal();
    confine_unix_sockets();
    audit("READY", "guard");
}

static int deny(const char *operation) {
    audit("DENY", operation);
    errno = EPERM;
    return -1;
}

static int endpoint(const struct sockaddr *address, socklen_t length) {
    if (!address || length < sizeof(sa_family_t) || address->sa_family != family) return 0;
    if (family == AF_INET && length == sizeof(struct sockaddr_in)) {
        const struct sockaddr_in *ip = (const void *)address;
        return ip->sin_port == port && ip->sin_addr.s_addr == ipv4.s_addr;
    }
    if (family == AF_INET6 && length == sizeof(struct sockaddr_in6)) {
        const struct sockaddr_in6 *ip = (const void *)address;
        return ip->sin6_port == port && ip->sin6_scope_id == 0 &&
            !memcmp(&ip->sin6_addr, &ipv6, sizeof ipv6);
    }
    return 0;
}

static int stream(int fd) {
    int type;
    socklen_t length = sizeof type;
    return getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &length) == 0 && type == SOCK_STREAM;
}

#define NEXT(name) __typeof__(&name) real = (__typeof__(&name))dlsym(RTLD_NEXT, #name); if (!real) fatal()

int connect(int fd, const struct sockaddr *address, socklen_t length) {
    if (!endpoint(address, length) || !stream(fd)) return deny("connect");
    NEXT(connect);
    return real(fd, address, length);
}

int bind(int fd, const struct sockaddr *address, socklen_t length) {
    if (!endpoint(address, length) || !stream(fd)) return deny("bind");
    NEXT(bind);
    return real(fd, address, length);
}

/* No UDP or ancillary-address sends are needed by the permitted TCP endpoint. */
ssize_t sendto(int fd, const void *buffer, size_t length, int flags,
               const struct sockaddr *address, socklen_t size) {
    (void)fd; (void)buffer; (void)length; (void)flags; (void)address; (void)size;
    return deny("sendto");
}
ssize_t sendmsg(int fd, const struct msghdr *message, int flags) {
    (void)fd; (void)message; (void)flags;
    return deny("sendmsg");
}
int sendmmsg(int fd, struct mmsghdr *messages, unsigned int count, int flags) {
    (void)fd; (void)messages; (void)count; (void)flags;
    return deny("sendmmsg");
}

int getaddrinfo(const char *node, const char *service, const struct addrinfo *hints,
                struct addrinfo **result) {
    char number[6];
    snprintf(number, sizeof number, "%u", ntohs(port));
    if (result) *result = NULL;
    if (!result || !node || strcmp(node, allowed_address) ||
        !service || strcmp(service, number)) {
        deny("getaddrinfo");
        return EAI_FAIL;
    }
    int flags = hints ? hints->ai_flags : 0;
    int error = 0;
    /* Exact numeric conversion needs no host configuration or mapped address
     * discovery. Reject those flags rather than consult libc or interfaces. */
    if (flags & ~(AI_PASSIVE | AI_CANONNAME | AI_NUMERICHOST | AI_NUMERICSERV))
        error = EAI_BADFLAGS;
    else if (hints) {
        if (hints->ai_addrlen || hints->ai_addr || hints->ai_canonname || hints->ai_next)
            error = EAI_BADFLAGS;
        else if (hints->ai_family != AF_UNSPEC && hints->ai_family != family)
            error = EAI_FAMILY;
        else if (hints->ai_socktype && hints->ai_socktype != SOCK_STREAM)
            error = EAI_SOCKTYPE;
        else if (hints->ai_protocol && hints->ai_protocol != IPPROTO_TCP)
            error = EAI_SERVICE;
    }
    if (error) {
        deny("getaddrinfo");
        return error;
    }

    /* Linux/glibc freeaddrinfo compatibility: each addrinfo is the first member
     * of one malloc-family allocation with its sockaddr embedded in that block.
     * glibc's ordinary freeaddrinfo frees ai_canonname separately, then the node;
     * it does not free ai_addr separately. No private header, shared/static
     * result, ownership registry or freeaddrinfo interposer is needed. */
    struct numeric_addrinfo {
        struct addrinfo info;
        union {
            struct sockaddr_in v4;
            struct sockaddr_in6 v6;
        } address;
    };
    struct numeric_addrinfo *answer = calloc(1, sizeof *answer);
    if (!answer) return EAI_MEMORY;
    if (flags & AI_CANONNAME) {
        answer->info.ai_canonname = strdup(allowed_address);
        if (!answer->info.ai_canonname) {
            free(answer);
            return EAI_MEMORY;
        }
    }
    answer->info.ai_flags = flags | AI_NUMERICHOST | AI_NUMERICSERV;
    answer->info.ai_family = family;
    answer->info.ai_socktype = SOCK_STREAM;
    answer->info.ai_protocol = IPPROTO_TCP;
    if (family == AF_INET) {
        answer->address.v4.sin_family = AF_INET;
        answer->address.v4.sin_port = port;
        answer->address.v4.sin_addr = ipv4;
        answer->info.ai_addr = (void *)&answer->address.v4;
        answer->info.ai_addrlen = sizeof answer->address.v4;
    } else {
        answer->address.v6.sin6_family = AF_INET6;
        answer->address.v6.sin6_port = port;
        answer->address.v6.sin6_addr = ipv6;
        answer->info.ai_addr = (void *)&answer->address.v6;
        answer->info.ai_addrlen = sizeof answer->address.v6;
    }
    *result = &answer->info;
    return 0;
}

struct hostent *gethostbyname(const char *name) {
    (void)name; deny("gethostbyname"); h_errno = NO_RECOVERY; return NULL;
}
struct hostent *gethostbyaddr(const void *address, socklen_t length, int type) {
    (void)address; (void)length; (void)type;
    deny("gethostbyaddr"); h_errno = NO_RECOVERY; return NULL;
}
int res_query(const char *name, int cls, int type, unsigned char *answer, int length) {
    (void)name; (void)cls; (void)type; (void)answer; (void)length;
    deny("res_query"); h_errno = NO_RECOVERY; return -1;
}

/* Legacy, reentrant, asynchronous and raw resolver entry points never look up
 * even numeric addresses. Numeric-only conversion is available via getaddrinfo. */
#define U __attribute__((unused))
struct hostent *gethostbyname2(const char *name U, int type U) {
    deny("gethostbyname2"); h_errno = NO_RECOVERY; return NULL;
}
#define REENTRANT_DENY(name, params) int name params { \
    deny(#name); if (result) *result = NULL; if (error) *error = NO_RECOVERY; return EPERM; }
REENTRANT_DENY(gethostbyname_r, (const char *name U, struct hostent *entry U, char *buf U, size_t size U, struct hostent **result, int *error))
REENTRANT_DENY(gethostbyname2_r, (const char *name U, int type U, struct hostent *entry U, char *buf U, size_t size U, struct hostent **result, int *error))
REENTRANT_DENY(gethostbyaddr_r, (const void *address U, socklen_t length U, int type U, struct hostent *entry U, char *buf U, size_t size U, struct hostent **result, int *error))
int getnameinfo(const struct sockaddr *address U, socklen_t length U, char *host U, socklen_t hlen U,
                char *service U, socklen_t slen U, int flags U) {
    deny("getnameinfo"); return EAI_FAIL;
}
int getaddrinfo_a(int mode U, struct gaicb *list[] U, int count U, struct sigevent *signal U) {
    deny("getaddrinfo_a"); return EAI_FAIL;
}
#define RESOLVER_DENY(name, params) int name params { deny(#name); h_errno = NO_RECOVERY; return -1; }
#define QARGS const char *name U, int cls U, int type U, unsigned char *answer U, int length U
RESOLVER_DENY(res_search, (QARGS))
RESOLVER_DENY(res_nquery, (res_state state U, QARGS))
RESOLVER_DENY(res_nsearch, (res_state state U, QARGS))
RESOLVER_DENY(res_querydomain, (const char *name U, const char *domain U, int cls U, int type U, unsigned char *answer U, int length U))
RESOLVER_DENY(res_nquerydomain, (res_state state U, const char *name U, const char *domain U, int cls U, int type U, unsigned char *answer U, int length U))
RESOLVER_DENY(res_send, (const unsigned char *query U, int size U, unsigned char *answer U, int length U))
RESOLVER_DENY(res_nsend, (res_state state U, const unsigned char *query U, int size U, unsigned char *answer U, int length U))
