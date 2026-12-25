/* Test-only next-libc witness. Never permits a public request, even on RED. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <resolv.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static void record(const char *operation) {
    int fd = open(getenv("BLINDSTONE_WITNESS_LOG"), O_WRONLY | O_CREAT | O_APPEND, 0600);
    if (fd < 0) _exit(126);
    if (write(fd, operation, strlen(operation)) < 0) _exit(126);
    close(fd);
}
int connect(int fd, const struct sockaddr *address, socklen_t size) {
    record("connect\n");
    if (address && address->sa_family == AF_INET && size >= sizeof(struct sockaddr_in)
        && ((const struct sockaddr_in *)address)->sin_addr.s_addr == htonl(INADDR_LOOPBACK)) {
        int (*real)(int, const struct sockaddr *, socklen_t) = dlsym(RTLD_NEXT, "connect");
        return real(fd, address, size);
    }
    errno = EHOSTUNREACH;
    return -1;
}
int getaddrinfo(const char *node, const char *service, const struct addrinfo *hints, struct addrinfo **result) {
    (void)node; (void)service; (void)hints; (void)result;
    record("getaddrinfo\n"); return EAI_AGAIN;
}
struct hostent *gethostbyname(const char *name) {
    (void)name; record("gethostbyname\n"); h_errno = TRY_AGAIN; return NULL;
}
struct hostent *gethostbyaddr(const void *address, socklen_t size, int type) {
    (void)address; (void)size; (void)type; record("gethostbyaddr\n"); h_errno = TRY_AGAIN; return NULL;
}
int res_query(const char *name, int cls, int type, unsigned char *answer, int length) {
    (void)name; (void)cls; (void)type; (void)answer; (void)length;
    record("res_query\n"); h_errno = TRY_AGAIN; return -1;
}
int bind(int fd, const struct sockaddr *address, socklen_t size) {
    (void)fd; (void)address; (void)size; record("bind\n"); errno = EHOSTUNREACH; return -1;
}
ssize_t sendto(int fd, const void *buf, size_t size, int flags, const struct sockaddr *address, socklen_t length) {
    (void)fd; (void)buf; (void)size; (void)flags; (void)address; (void)length;
    record("sendto\n"); errno = EHOSTUNREACH; return -1;
}
ssize_t sendmsg(int fd, const struct msghdr *msg, int flags) {
    (void)fd; (void)msg; (void)flags; record("sendmsg\n"); errno = EHOSTUNREACH; return -1;
}
int sendmmsg(int fd, struct mmsghdr *msg, unsigned int count, int flags) {
    (void)fd; (void)msg; (void)count; (void)flags; record("sendmmsg\n"); errno = EHOSTUNREACH; return -1;
}

/* All alternate resolver probes stop here on RED; none delegate to libc. */
#define U __attribute__((unused))
struct hostent *gethostbyname2(const char *name U, int family U) {
    record("gethostbyname2\n"); h_errno = TRY_AGAIN; return NULL;
}
#define REENTRANT(name, params) int name params { record(#name "\n"); *result = NULL; *error = TRY_AGAIN; return EAGAIN; }
REENTRANT(gethostbyname_r, (const char *name U, struct hostent *entry U, char *buf U, size_t size U, struct hostent **result, int *error))
REENTRANT(gethostbyname2_r, (const char *name U, int family U, struct hostent *entry U, char *buf U, size_t size U, struct hostent **result, int *error))
REENTRANT(gethostbyaddr_r, (const void *address U, socklen_t len U, int family U, struct hostent *entry U, char *buf U, size_t size U, struct hostent **result, int *error))
int getnameinfo(const struct sockaddr *address U, socklen_t len U, char *host U, socklen_t hlen U, char *serv U, socklen_t slen U, int flags U) {
    record("getnameinfo\n"); return EAI_AGAIN;
}
int getaddrinfo_a(int mode U, struct gaicb *list[] U, int count U, struct sigevent *signal U) {
    record("getaddrinfo_a\n"); return EAI_AGAIN;
}
#define WITNESS_QUERY(name, params) int name params { record(#name "\n"); h_errno = TRY_AGAIN; return -1; }
#define QARGS const char *name U, int cls U, int type U, unsigned char *answer U, int length U
WITNESS_QUERY(res_search, (QARGS))
WITNESS_QUERY(res_nquery, (res_state state U, QARGS))
WITNESS_QUERY(res_nsearch, (res_state state U, QARGS))
WITNESS_QUERY(res_querydomain, (const char *name U, const char *domain U, int cls U, int type U, unsigned char *answer U, int length U))
WITNESS_QUERY(res_nquerydomain, (res_state state U, const char *name U, const char *domain U, int cls U, int type U, unsigned char *answer U, int length U))
WITNESS_QUERY(res_send, (const unsigned char *query U, int size U, unsigned char *answer U, int length U))
WITNESS_QUERY(res_nsend, (res_state state U, const unsigned char *query U, int size U, unsigned char *answer U, int length U))
