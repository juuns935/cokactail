/* Which ways of listening take packets only from Tailscale?
 *   h0_net listen SECONDS   opens six sockets, answers what reaches them and counts it
 *   h0_net send PORTS...    sends from this device to its own other addresses
 * Prints no address: only the kind of each. */
#include <arpa/inet.h>
#include <errno.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

enum { ANY, DEVICE, ADDRESS };
static const char *const HOW[] = { "any address", "SO_BINDTODEVICE", "Tailscale address" };

static int is_tailnet(const struct sockaddr_in6 *a)
{
    const uint8_t *b = a->sin6_addr.s6_addr;
    if (IN6_IS_ADDR_V4MAPPED(&a->sin6_addr)) {
        return b[12] == 100 && (b[13] & 0xC0) == 64;
    }
    return b[0] == 0xfd && b[1] == 0x7a && b[2] == 0x11 && b[3] == 0x5c && b[4] == 0xa1 && b[5] == 0xe0;
}

static const char *kind(const struct sockaddr_in6 *a)
{
    const uint8_t *b = a->sin6_addr.s6_addr;
    if (is_tailnet(a)) return "tailnet";
    if (IN6_IS_ADDR_LOOPBACK(&a->sin6_addr) || (IN6_IS_ADDR_V4MAPPED(&a->sin6_addr) && b[12] == 127)) return "loopback";
    return "other network";
}

static void to_v6(const struct sockaddr *in, struct sockaddr_in6 *out)
{
    memset(out, 0, sizeof(*out));
    out->sin6_family = AF_INET6;
    if (in->sa_family == AF_INET) {
        out->sin6_addr.s6_addr[10] = out->sin6_addr.s6_addr[11] = 0xff;
        memcpy(&out->sin6_addr.s6_addr[12], &((const struct sockaddr_in *)(const void *)in)->sin_addr, 4);
    } else {
        memcpy(out, in, sizeof(*out));
    }
}

static int open_socket(int type, int how, const char *device, const struct sockaddr_in6 *tailnet, int *port)
{
    int zero = 0;
    struct sockaddr_in6 a;
    socklen_t len = sizeof(a);
    int s = socket(AF_INET6, type | SOCK_NONBLOCK, 0);
    if (s < 0) return -errno;
    setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, &zero, sizeof(zero));
    memset(&a, 0, sizeof(a));
    a.sin6_family = AF_INET6;
    if (how == ADDRESS) a.sin6_addr = tailnet->sin6_addr;
    if (how == DEVICE && setsockopt(s, SOL_SOCKET, SO_BINDTODEVICE, device, (socklen_t)strlen(device)) != 0) return -errno;
    if (bind(s, (struct sockaddr *)&a, sizeof(a)) != 0) return -errno;
    if (type == SOCK_STREAM && listen(s, 8) != 0) return -errno;
    getsockname(s, (struct sockaddr *)&a, &len);
    *port = ntohs(a.sin6_port);
    return s;
}

static int listen_all(int seconds)
{
    struct ifaddrs *list = NULL;
    struct sockaddr_in6 tailnet;
    char device[IF_NAMESIZE] = "";
    if (getifaddrs(&list) != 0) { perror("getifaddrs"); return 1; }
    for (struct ifaddrs *i = list; i; i = i->ifa_next) {
        struct sockaddr_in6 a;
        if (!i->ifa_addr || i->ifa_addr->sa_family != AF_INET) continue;
        to_v6(i->ifa_addr, &a);
        if (is_tailnet(&a)) { tailnet = a; snprintf(device, sizeof(device), "%s", i->ifa_name); }
    }
    freeifaddrs(list);
    if (!device[0]) { puts("no Tailscale interface"); return 1; }
    printf("uid %d, Tailscale interface %s\nports", (int)getuid(), device);

    struct pollfd p[6];
    int got[6][3];
    memset(got, 0, sizeof(got));
    for (int i = 0; i < 6; i++) {
        int port = 0;
        p[i].fd = open_socket(i < 3 ? SOCK_DGRAM : SOCK_STREAM, i % 3, device, &tailnet, &port);
        p[i].events = POLLIN;
        if (p[i].fd < 0) printf(" [%s: %s]", HOW[i % 3], strerror(-p[i].fd));
        printf(" %d", port);
    }
    puts("");
    fflush(stdout);
    for (time_t end = time(NULL) + seconds; time(NULL) < end;) {
        if (poll(p, 6, 500) <= 0) continue;
        for (int i = 0; i < 6; i++) {
            struct sockaddr_in6 from;
            socklen_t len = sizeof(from);
            char buf[64];
            if (!(p[i].revents & POLLIN)) continue;
            if (i < 3) {
                ssize_t n = recvfrom(p[i].fd, buf, sizeof(buf), 0, (struct sockaddr *)&from, &len);
                if (n < 0) continue;
                sendto(p[i].fd, buf, (size_t)n, 0, (struct sockaddr *)&from, len);
            } else {
                int c = accept(p[i].fd, (struct sockaddr *)&from, &len);
                if (c < 0) continue;
                (void)!write(c, "ok", 2);
                close(c);
            }
            const char *k = kind(&from);
            got[i][k[0] == 't' ? 0 : k[0] == 'l' ? 1 : 2]++;
        }
    }
    for (int i = 0; i < 6; i++) {
        printf("%s, %s: tailnet %d, loopback %d, other network %d\n", i < 3 ? "UDP" : "TCP", HOW[i % 3], got[i][0], got[i][1], got[i][2]);
    }
    return 0;
}

static int send_all(int count, char **ports)
{
    struct ifaddrs *list = NULL;
    if (getifaddrs(&list) != 0) return 1;
    for (struct ifaddrs *i = list; i; i = i->ifa_next) {
        struct sockaddr_in6 to;
        if (!i->ifa_addr || i->ifa_addr->sa_family != AF_INET) continue;
        to_v6(i->ifa_addr, &to);
        for (int k = 0; k < count; k++) {
            int type = k < 3 ? SOCK_DGRAM : SOCK_STREAM, zero = 0;
            char buf[8];
            struct timeval wait = { 1, 0 };
            int s = socket(AF_INET6, type, 0);
            setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, &zero, sizeof(zero));
            setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &wait, sizeof(wait));
            setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &wait, sizeof(wait));
            to.sin6_port = htons((uint16_t)atoi(ports[k]));
            int ok = connect(s, (struct sockaddr *)&to, sizeof(to)) == 0 &&
                     (type == SOCK_STREAM || send(s, "hi", 2, 0) == 2) && recv(s, buf, sizeof(buf), 0) > 0;
            printf("own %s (%s) -> %s, %s: %s\n", kind(&to), i->ifa_name, k < 3 ? "UDP" : "TCP", HOW[k % 3], ok ? "answered" : "no answer");
            close(s);
        }
    }
    freeifaddrs(list);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc == 3 && strcmp(argv[1], "listen") == 0) return listen_all(atoi(argv[2]));
    if (argc == 8 && strcmp(argv[1], "send") == 0) return send_all(6, argv + 2);
    fputs("usage: h0_net listen SECONDS | h0_net send PORT PORT PORT PORT PORT PORT\n", stderr);
    return 2;
}
