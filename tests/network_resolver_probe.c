/* Socket-free numeric resolver/ownership probe, including a socket tripwire. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <netdb.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

int socket(int domain, int type, int protocol) {
    (void)domain; (void)type; (void)protocol;
    static const char message[] = "environment-blocked: resolver probe reached socket()\n";
    (void)!write(STDERR_FILENO, message, sizeof message - 1);
    _exit(77);
}

static int check(const struct addrinfo *entry, const struct addrinfo *hints,
                 int family, const char *node, unsigned short port) {
    int flags = (hints ? hints->ai_flags : 0) | AI_NUMERICHOST | AI_NUMERICSERV;
    if (!entry || entry->ai_next || entry->ai_family != family ||
        entry->ai_socktype != SOCK_STREAM || entry->ai_protocol != IPPROTO_TCP ||
        entry->ai_flags != flags || !entry->ai_addr) return 0;
    if (flags & AI_CANONNAME) {
        if (!entry->ai_canonname || strcmp(entry->ai_canonname, node)) return 0;
    } else if (entry->ai_canonname) return 0;
    if (family == AF_INET) {
        struct sockaddr_in expected = {.sin_family = AF_INET, .sin_port = port};
        if (inet_pton(AF_INET, node, &expected.sin_addr) != 1) return 0;
        return entry->ai_addrlen == sizeof expected &&
            !memcmp(entry->ai_addr, &expected, sizeof expected);
    }
    struct sockaddr_in6 expected = {.sin6_family = AF_INET6, .sin6_port = port};
    if (inet_pton(AF_INET6, node, &expected.sin6_addr) != 1) return 0;
    return entry->ai_addrlen == sizeof expected &&
        !memcmp(entry->ai_addr, &expected, sizeof expected);
}

int main(int argc, char **argv) {
    if (argc != 4) return 2;
    const char *mode = argv[1], *node = argv[2], *service = argv[3];
    const char *allowed = getenv("BLINDSTONE_GUARD_ADDRESS");
    const char *allowed_port = getenv("BLINDSTONE_GUARD_PORT");
    if (!allowed || !allowed_port) return 2;
    int family = strchr(allowed, ':') ? AF_INET6 : AF_INET;
    unsigned short port = htons((unsigned short)strtoul(allowed_port, NULL, 10));
    struct addrinfo hints = {0};
    const struct addrinfo *request = &hints;
    int expected = 0;
    if (!strcmp(mode, "null-hints")) request = NULL;
    else if (!strcmp(mode, "default")) { /* Zero hints: one TCP result. */ }
    else if (!strcmp(mode, "numeric")) hints.ai_flags = AI_NUMERICHOST | AI_NUMERICSERV;
    else if (!strcmp(mode, "tcp")) {
        hints.ai_family = family;
        hints.ai_socktype = SOCK_STREAM;
        hints.ai_protocol = IPPROTO_TCP;
    } else if (!strcmp(mode, "canonical")) {
        hints.ai_flags = AI_CANONNAME | AI_PASSIVE | AI_NUMERICHOST | AI_NUMERICSERV;
    } else if (!strcmp(mode, "other-family") || !strcmp(mode, "unix-family")) {
        hints.ai_family = !strcmp(mode, "unix-family") ? AF_UNIX :
            (family == AF_INET ? AF_INET6 : AF_INET);
        expected = EAI_FAMILY;
    } else if (!strcmp(mode, "datagram") || !strcmp(mode, "raw")) {
        hints.ai_socktype = !strcmp(mode, "datagram") ? SOCK_DGRAM : SOCK_RAW;
        expected = EAI_SOCKTYPE;
    } else if (!strcmp(mode, "udp")) {
        hints.ai_protocol = IPPROTO_UDP;
        expected = EAI_SERVICE;
    } else if (!strcmp(mode, "addrconfig") || !strcmp(mode, "v4mapped") ||
               !strcmp(mode, "all") || !strcmp(mode, "unknown-flag")) {
        hints.ai_flags = !strcmp(mode, "addrconfig") ? AI_ADDRCONFIG :
            !strcmp(mode, "v4mapped") ? AI_V4MAPPED :
            !strcmp(mode, "all") ? AI_ALL : (1 << 30);
        expected = EAI_BADFLAGS;
    } else if (!strcmp(mode, "addrlen") || !strcmp(mode, "addr") ||
               !strcmp(mode, "canonname") || !strcmp(mode, "next")) {
        if (!strcmp(mode, "addrlen")) hints.ai_addrlen = 1;
        if (!strcmp(mode, "addr")) hints.ai_addr = (void *)&hints;
        if (!strcmp(mode, "canonname")) hints.ai_canonname = (char *)"invalid";
        if (!strcmp(mode, "next")) hints.ai_next = &hints;
        expected = EAI_BADFLAGS;
    } else if (!strcmp(mode, "null-node") || !strcmp(mode, "null-service") ||
               !strcmp(mode, "null-result") || !strcmp(mode, "deny")) {
        if (!strcmp(mode, "null-node")) node = NULL;
        if (!strcmp(mode, "null-service")) service = NULL;
        expected = EAI_FAIL;
    } else return 2;

    /* A real, non-null sentinel tests that rejection clears the caller's slot. */
    struct addrinfo sentinel = {0}, *first = &sentinel;
    struct addrinfo **output = !strcmp(mode, "null-result") ? NULL : &first;
    errno = 0;
    int rc = getaddrinfo(node, service, request, output);
    if (expected) {
        if (rc != expected || errno != EPERM || (output && first)) {
            fprintf(stderr, "rejection mismatch: rc=%d expected=%d errno=%d cleared=%d\n",
                    rc, expected, errno, output && !first);
            return 1;
        }
        puts("rejected=1 result=null");
        return 0;
    }
    if (rc) {
        fprintf(stderr, "numeric resolution failed: rc=%d\n", rc);
        return 1;
    }
    if (first == &sentinel) return 1;
    if (!check(first, request, family, allowed, port)) {
        freeaddrinfo(first);
        fputs("sockaddr or addrinfo mismatch\n", stderr);
        return 1;
    }
    struct addrinfo *second = NULL;
    rc = getaddrinfo(node, service, request, &second);
    if (rc || second == first || !check(second, request, family, allowed, port)) {
        if (second && second != first) freeaddrinfo(second);
        freeaddrinfo(first);
        fputs("independent result allocation failed\n", stderr);
        return 1;
    }
    /* Use ordinary libc freeaddrinfo, then prove the first allocation survives. */
    freeaddrinfo(second);
    int intact = check(first, request, family, allowed, port);
    freeaddrinfo(first);
    if (!intact) return 1;
    printf("family=%s address=%s port=%u socktype=SOCK_STREAM protocol=IPPROTO_TCP results=1 freed=2\n",
           family == AF_INET ? "AF_INET" : "AF_INET6", allowed, ntohs(port));
    return 0;
}
