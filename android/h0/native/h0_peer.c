/* A session of tailrtc on the device, tied to Tailscale: h0_peer ADDRESS SECONDS KBIT < offer > answer
 * Echoes the data channel and sends made-up H.264 frames to see how much arrives. */
#include "tailrtc.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static tailrtc_t *rtc;
static volatile int connected;
static void on_connected(void *u) { (void)u; connected = 1; }
static void on_message(void *u, const uint8_t *d, size_t n) { (void)u; tailrtc_send_datachannel(rtc, (const char *)d, n); }

int main(int argc, char **argv)
{
    static char offer[65536], answer[65536];
    static uint8_t frame[1 << 20];
    if (argc != 4) return 2;
    offer[fread(offer, 1, sizeof(offer) - 1, stdin)] = 0;
    tailrtc_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.tailscale_only = 1;
    cfg.on_connected = on_connected;
    cfg.on_datachannel_message = on_message;
    cfg.max_bitrate_bps = 50000000;
    rtc = tailrtc_create(&cfg);
    if (!rtc) { fputs("no session\n", stderr); return 1; }
    const char *ip = argv[1];
    int bound = tailrtc_bind_to_tailscale_interface(rtc, &ip, 1);
    int rc = tailrtc_handle_offer(rtc, offer, &ip, 1, answer, sizeof(answer));
    fprintf(stderr, "bind %d, offer %d\n", bound, rc);
    if (bound != 0 || rc != 0) return 1;
    fputs(answer, stdout);
    fclose(stdout);

    int kbit = atoi(argv[3]);
    size_t size = (size_t)kbit * 1000 / 8 / 30;
    memset(frame, 0x55, sizeof(frame));
    memcpy(frame, "\0\0\0\1\x41", 5);
    struct timespec next;
    clock_gettime(CLOCK_MONOTONIC, &next);
    clock_t cpu = clock();
    for (int i = 0; i < atoi(argv[2]) * 30; i++) {
        tailrtc_video_frame_t f;
        memset(&f, 0, sizeof(f));
        f.codec = TAILRTC_CODEC_H264;
        f.data = frame;
        f.len = size;
        f.rtp_timestamp_90khz = (uint32_t)i * 3000u;
        if (connected && kbit > 0) tailrtc_send_video_frame_ex(rtc, &f);
        next.tv_nsec += 33333333;
        if (next.tv_nsec >= 1000000000) { next.tv_nsec -= 1000000000; next.tv_sec++; }
        clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &next, NULL);
    }
    tailrtc_stats_t st;
    tailrtc_get_stats(rtc, &st);
    fprintf(stderr, "connected %d, data channel %d, rtt %.1f ms, sent %llu packets %.1f MB, resent %llu, dropped %llu, cpu %.0f%%\n",
            connected, st.datachannel_open, st.rtt_ms, (unsigned long long)st.packets_sent, st.bytes_sent / 1e6,
            (unsigned long long)st.retransmitted_packets_sent, (unsigned long long)st.slab_drops,
            100.0 * (double)(clock() - cpu) / CLOCKS_PER_SEC / atoi(argv[2]));
    tailrtc_destroy(rtc);
    return 0;
}
