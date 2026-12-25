/* Direct syscalls deliberately bypass LD_PRELOAD socket/connect wrappers.
 * No pathname connect or IP destination is attempted by this probe. */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

static int unix_socket(int type) {
    errno = 0;
    int fd = (int)syscall(SYS_socket, AF_UNIX, type | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    int error = errno;
    if (fd >= 0) close(fd);
    printf("raw-unix blocked=%d errno=%d\n", fd == -1 && error == EAFNOSUPPORT, error);
    return fd == -1 && error == EAFNOSUPPORT ? 0 : 1;
}

static void *thread_probe(void *unused) {
    (void)unused;
    return (void *)(long)unix_socket(SOCK_STREAM);
}

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    if (!strcmp(argv[1], "stream")) return unix_socket(SOCK_STREAM);
    if (!strcmp(argv[1], "datagram")) return unix_socket(SOCK_DGRAM);
    if (!strcmp(argv[1], "seqpacket")) return unix_socket(SOCK_SEQPACKET);
    if (!strcmp(argv[1], "thread")) {
        pthread_t thread;
        void *result;
        if (pthread_create(&thread, NULL, thread_probe, NULL) || pthread_join(thread, &result)) return 2;
        return (int)(long)result;
    }
    if (!strcmp(argv[1], "exec")) {
        /* Kernel policy must survive even if the next image drops LD_PRELOAD. */
        char *next[] = {argv[0], "stream", NULL};
        char *environment[] = {NULL};
        execve(argv[0], next, environment);
        return 2;
    }
    if (!strcmp(argv[1], "pair")) {
        int fds[2];
        char bytes[4];
        if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, fds)) return 2;
        int ok = write(fds[0], "ping", 4) == 4 && read(fds[1], bytes, 4) == 4 &&
            !memcmp(bytes, "ping", 4) && write(fds[1], "pong", 4) == 4 &&
            read(fds[0], bytes, 4) == 4 && !memcmp(bytes, "pong", 4);
        close(fds[0]); close(fds[1]);
        if (ok) puts("socketpair exchange=pong");
        return ok ? 0 : 1;
    }
    return 2;
}
