/* The walks' tapper: writes prepared runs of input events to a phone's touchscreen with the
 * waits between them kept by one process (a shell forks for every step, ~20 ms each on the
 * emulator, so two taps 60 ms apart were not possible). Built with the NDK by walks/phone.py.
 *
 *   tapper DEVICE FILE [MS FILE]...
 *
 * writes each FILE's bytes to DEVICE in one write, waiting MS milliseconds between them, and
 * prints "<index> <CLOCK_MONOTONIC ns>" just before each write (index from 1). */
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>
#include <unistd.h>

static long long now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (long long)t.tv_sec * 1000000000LL + t.tv_nsec;
}

static int slurp(const char *path, char *buf, int room) {
    int fd = open(path, O_RDONLY), n = 0, got;
    if (fd < 0) return -1;
    while (n < room && (got = read(fd, buf + n, room - n)) > 0) n += got;
    close(fd);
    return n;
}

int main(int argc, char **argv) {
    if (argc < 3 || argc % 2 == 0) {
        fprintf(stderr, "usage: tapper DEVICE FILE [MS FILE]...\n");
        return 2;
    }
    int dev = open(argv[1], O_WRONLY);
    if (dev < 0) { perror(argv[1]); return 1; }
    static char runs[64][1024];
    int sizes[64], count = 0;
    double waits[64];
    for (int i = 2; i < argc && count < 64; i += 2) {
        waits[count] = i == 2 ? 0 : atof(argv[i - 1]);
        sizes[count] = slurp(argv[i], runs[count], sizeof runs[count]);
        if (sizes[count] <= 0) { perror(argv[i]); return 1; }
        count++;
    }
    long long marks[64], at = now_ns();
    for (int i = 0; i < count; i++) {
        if (waits[i] > 0) {
            at += (long long)(waits[i] * 1e6);
            struct timespec until = { at / 1000000000LL, at % 1000000000LL };
            while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &until, NULL)) {}
        }
        marks[i] = now_ns();
        if (write(dev, runs[i], sizes[i]) != sizes[i]) { perror("write"); return 1; }
        at = marks[i];
    }
    for (int i = 0; i < count; i++) printf("%d %lld\n", i + 1, marks[i]);
    return 0;
}
