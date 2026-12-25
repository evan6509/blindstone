#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <netdb.h>
#include <resolv.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 4) return 2;
    const char *op = argv[1];
    if (!strncmp(op, "dns_", 4)) {
        char buffer[1024], host[256], service[16];
        unsigned char answer[512], question[12] = {0};
        struct hostent entry, *result = NULL;
        int error = 0, rc = 0, blocked = 0;
        struct sockaddr_in ip = {.sin_family = AF_INET};
        inet_pton(AF_INET, "192.0.2.1", &ip.sin_addr);
        struct __res_state state = {0};
        if (!strcmp(op, "dns_legacy2")) {
            result = gethostbyname2(argv[2], AF_INET);
            blocked = result == NULL && h_errno == NO_RECOVERY;
        } else if (!strcmp(op, "dns_legacy_r") || !strcmp(op, "dns_legacy2_r") || !strcmp(op, "dns_reverse_r")) {
            if (!strcmp(op, "dns_legacy_r"))
                rc = gethostbyname_r(argv[2], &entry, buffer, sizeof buffer, &result, &error);
            else if (!strcmp(op, "dns_legacy2_r"))
                rc = gethostbyname2_r(argv[2], AF_INET, &entry, buffer, sizeof buffer, &result, &error);
            else rc = gethostbyaddr_r(&ip.sin_addr, sizeof ip.sin_addr, AF_INET, &entry, buffer, sizeof buffer, &result, &error);
            blocked = rc == EPERM && result == NULL && error == NO_RECOVERY;
        } else if (!strcmp(op, "dns_nameinfo")) {
            rc = getnameinfo((void *)&ip, sizeof ip, host, sizeof host, service, sizeof service, 0);
            blocked = rc == EAI_FAIL;
        } else if (!strcmp(op, "dns_async")) {
            struct gaicb request = {.ar_name = argv[2], .ar_service = "53"};
            struct gaicb *requests[] = {&request};
            blocked = getaddrinfo_a(GAI_WAIT, requests, 1, NULL) == EAI_FAIL;
        } else {
            if (!strcmp(op, "dns_search")) rc = res_search(argv[2], 1, 1, answer, sizeof answer);
            else if (!strcmp(op, "dns_nquery")) rc = res_nquery(&state, argv[2], 1, 1, answer, sizeof answer);
            else if (!strcmp(op, "dns_nsearch")) rc = res_nsearch(&state, argv[2], 1, 1, answer, sizeof answer);
            else if (!strcmp(op, "dns_domain")) rc = res_querydomain("blindstone", "invalid", 1, 1, answer, sizeof answer);
            else if (!strcmp(op, "dns_ndomain")) rc = res_nquerydomain(&state, "blindstone", "invalid", 1, 1, answer, sizeof answer);
            else if (!strcmp(op, "dns_send")) rc = res_send(question, sizeof question, answer, sizeof answer);
            else if (!strcmp(op, "dns_nsend")) rc = res_nsend(&state, question, sizeof question, answer, sizeof answer);
            else return 2;
            blocked = rc == -1 && h_errno == NO_RECOVERY;
        }
        printf("blocked=%d\n", blocked);
        return 0;
    }
    if (!strcmp(op, "dns")) {
        struct addrinfo *result = NULL;
        int rc = getaddrinfo(argv[2], "53", NULL, &result);
        if (result) freeaddrinfo(result);
        printf("blocked=%d\n", rc == EAI_FAIL);
        return 0;
    }
    if (!strcmp(op, "legacy")) {
        struct hostent *entry = gethostbyname(argv[2]);
        printf("blocked=%d\n", entry == NULL && h_errno == NO_RECOVERY);
        return 0;
    }
    if (!strcmp(op, "reverse")) {
        struct in_addr ip;
        inet_pton(AF_INET, "192.0.2.1", &ip);
        struct hostent *entry = gethostbyaddr(&ip, sizeof ip, AF_INET);
        printf("blocked=%d\n", entry == NULL && h_errno == NO_RECOVERY);
        return 0;
    }
    if (!strcmp(op, "resquery")) {
        unsigned char answer[512];
        int rc = res_query(argv[2], 1, 1, answer, sizeof answer);
        printf("blocked=%d\n", rc == -1 && h_errno == NO_RECOVERY);
        return 0;
    }
    struct sockaddr_storage storage = {0};
    int family = strchr(argv[2], ':') ? AF_INET6 : AF_INET;
    socklen_t length;
    if (family == AF_INET) {
        struct sockaddr_in *ip = (void *)&storage;
        ip->sin_family = AF_INET;
        ip->sin_port = htons(atoi(argv[3]));
        if (inet_pton(AF_INET, argv[2], &ip->sin_addr) != 1) return 2;
        length = sizeof *ip;
    } else {
        struct sockaddr_in6 *ip = (void *)&storage;
        ip->sin6_family = AF_INET6;
        ip->sin6_port = htons(atoi(argv[3]));
        if (inet_pton(AF_INET6, argv[2], &ip->sin6_addr) != 1) return 2;
        length = sizeof *ip;
    }
    /* Denied probes need no socket at all: the policy must run before libc. */
    int fd = -1;
    if (!strcmp(op, "exchange")) {
        fd = socket(family, SOCK_STREAM, 0);
        if (fd < 0) { perror("socket"); return 3; }
    }
    struct sockaddr *address = (void *)&storage;
    int rc;
    errno = 0;
    if (!strcmp(op, "sendto")) rc = sendto(fd, "x", 1, 0, address, length);
    else if (!strcmp(op, "sendmsg") || !strcmp(op, "sendmmsg")) {
        struct iovec iov = {.iov_base = (void *)"x", .iov_len = 1};
        struct mmsghdr msg = {.msg_hdr = {.msg_name = address, .msg_namelen = length,
                                        .msg_iov = &iov, .msg_iovlen = 1}};
        rc = !strcmp(op, "sendmsg") ? sendmsg(fd, &msg.msg_hdr, 0) : sendmmsg(fd, &msg, 1, 0);
    } else if (!strcmp(op, "bind")) rc = bind(fd, address, length);
    else rc = connect(fd, address, length);
    if (!strcmp(op, "exchange")) {
        char response[5] = {0};
        if (rc || send(fd, "ping", 4, 0) != 4 || recv(fd, response, 4, MSG_WAITALL) != 4) {
            perror("exchange"); close(fd); return 4;
        }
        printf("exchange=%s\n", response);
    } else printf("result=%d errno=%d\n", rc, errno);
    close(fd);
    return 0;
}
