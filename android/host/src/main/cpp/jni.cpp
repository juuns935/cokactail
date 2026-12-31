// What the app needs from the repository's C code: tailrtc, the password check and Opus.
// Native.kt describes the functions.

#include <arpa/inet.h>
#include <errno.h>
#include <jni.h>
#include <net/if.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <iterator>
#include <string>

#include "CaptureFit.h"
#include "PasswordAuth.h"
#include "TailOpus.h"
#include "media_clock.h"
#include "tailrtc.h"

#define NATIVE(type, name) extern "C" JNIEXPORT type JNICALL Java_cokacremote_host_Native_##name

namespace {

constexpr uint32_t kAudioFrame = 960;  // 20 ms, the only length TailOpus takes
constexpr uint32_t kMinBitrate = 300000;
constexpr size_t kMaxInput = 8192;  // more than any input that a page sends

// The numbers of Native.Event.
enum Event { kConnected, kDisconnected, kKeyFrame, kBitrate, kChannelOpen };

JavaVM *g_vm;
pthread_key_t g_attached;
jclass g_auth_reply;
jmethodID g_new_auth_reply;
jmethodID g_on_event;
jmethodID g_on_input;

struct Rtc {
    tailrtc_t *rtc = nullptr;
    jobject listener = nullptr;
    std::string v4, v6;
    const char *ips[2] = {};
    TailOpusEncoder *opus = nullptr;
    tr_media_audio_rtp_clock_t audio_clock = {};
    int16_t pcm[kAudioFrame * 2] = {};
    uint32_t pcm_frames = 0;
    uint64_t last_video_us = 0;
};

class Text {
public:
    Text(JNIEnv *env, jstring from) : env_(env), from_(from), chars_(from ? env->GetStringUTFChars(from, nullptr) : nullptr) {}
    ~Text() { if (chars_) env_->ReleaseStringUTFChars(from_, chars_); }
    Text(const Text &) = delete;
    Text &operator=(const Text &) = delete;
    const char *get() const { return chars_; }

private:
    JNIEnv *env_;
    jstring from_;
    const char *chars_;
};

class Bytes {
public:
    Bytes(JNIEnv *env, jbyteArray from)
        : env_(env), from_(from), bytes_(env->GetByteArrayElements(from, nullptr)), size_(static_cast<size_t>(env->GetArrayLength(from))) {}
    ~Bytes() { if (bytes_) env_->ReleaseByteArrayElements(from_, bytes_, JNI_ABORT); }
    Bytes(const Bytes &) = delete;
    Bytes &operator=(const Bytes &) = delete;
    const char *get() const { return reinterpret_cast<const char *>(bytes_); }
    size_t size() const { return bytes_ ? size_ : 0; }

private:
    JNIEnv *env_;
    jbyteArray from_;
    jbyte *bytes_;
    size_t size_;
};

void fail(JNIEnv *env, const char *what, int code) {
    const std::string message = std::string(what) + " (" + std::to_string(code) + ")";
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message.c_str());
}

// tailrtc calls from its own thread, which Java learns about at the first call.
JNIEnv *java() {
    JNIEnv *env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
        pthread_setspecific(g_attached, g_vm);
    }
    return env;
}

void forget_exception(JNIEnv *env) {
    if (!env->ExceptionCheck()) return;
    env->ExceptionDescribe();
    env->ExceptionClear();
}

void tell(void *user_data, Event event, jint value = 0) {
    JNIEnv *env = java();
    if (!env) return;
    env->CallVoidMethod(static_cast<Rtc *>(user_data)->listener, g_on_event, static_cast<jint>(event), value);
    forget_exception(env);
}

void on_message(void *user_data, const uint8_t *data, size_t len) {
    static const char kRequest[] = "request-keyframe";
    if (len == sizeof(kRequest) - 1 && memcmp(data, kRequest, len) == 0) return tell(user_data, kKeyFrame);
    if (len > kMaxInput) return;
    JNIEnv *env = java();
    if (!env) return;
    // This thread never returns to Java, so nothing else would free the array.
    if (jbyteArray message = env->NewByteArray(static_cast<jsize>(len))) {
        env->SetByteArrayRegion(message, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte *>(data));
        env->CallVoidMethod(static_cast<Rtc *>(user_data)->listener, g_on_input, message);
        env->DeleteLocalRef(message);
    }
    forget_exception(env);
}

uint64_t now_ns() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
}

void close_rtc(JNIEnv *env, Rtc *self) {
    tailrtc_destroy(self->rtc);  // Waits for its thread, so nothing calls the listener any more.
    tailopus_destroy(self->opus);
    env->DeleteGlobalRef(self->listener);
    delete self;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    g_vm = vm;
    jclass reply = env->FindClass("cokacremote/host/AuthReply");
    jclass listener = env->FindClass("cokacremote/host/Native$Listener");
    if (!reply || !listener) return JNI_ERR;
    g_auth_reply = static_cast<jclass>(env->NewGlobalRef(reply));
    g_new_auth_reply = env->GetMethodID(reply, "<init>", "(IJILjava/lang/String;)V");
    g_on_event = env->GetMethodID(listener, "onEvent", "(II)V");
    g_on_input = env->GetMethodID(listener, "onInput", "([B)V");
    if (!g_new_auth_reply || !g_on_event || !g_on_input) return JNI_ERR;
    if (pthread_key_create(&g_attached, [](void *) { g_vm->DetachCurrentThread(); }) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}

NATIVE(jint, listen)(JNIEnv *env, jobject, jstring interface, jstring address, jint port) {
    const Text name(env, interface), ip(env, address);
    sockaddr_in at = {};
    at.sin_family = AF_INET;
    at.sin_port = htons(static_cast<uint16_t>(port));
    if (strlen(name.get()) >= IFNAMSIZ || inet_pton(AF_INET, ip.get(), &at.sin_addr) != 1) return -EINVAL;
    const int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -errno;
    const int on = 1;
    const unsigned give_up_ms = 30000;  // on a client that takes no more data
    // Without the interface there is no socket at all, rather than one that other networks reach.
    if (setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, name.get(), static_cast<socklen_t>(strlen(name.get()))) != 0 ||
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof(on)) != 0 ||
        setsockopt(fd, IPPROTO_TCP, TCP_USER_TIMEOUT, &give_up_ms, sizeof(give_up_ms)) != 0 ||
        bind(fd, reinterpret_cast<sockaddr *>(&at), sizeof(at)) != 0 ||
        ::listen(fd, 16) != 0) {
        const int error = errno;
        close(fd);
        return -error;
    }
    return fd;
}

NATIVE(jstring, hashPassword)(JNIEnv *env, jobject, jbyteArray password) {
    const Bytes bytes(env, password);
    char record[TR_AUTH_RECORD_CAP];
    return tr_password_hash(bytes.get(), bytes.size(), record) ? env->NewStringUTF(record) : nullptr;
}

NATIVE(jlong, authOpen)(JNIEnv *, jobject) {
    return reinterpret_cast<jlong>(tr_auth_create(nullptr));
}

NATIVE(void, authReplace)(JNIEnv *env, jobject, jlong auth, jstring record) {
    tr_auth_replace(reinterpret_cast<tr_auth *>(auth), Text(env, record).get());
}

NATIVE(jboolean, authLive)(JNIEnv *, jobject, jlong auth, jlong grant) {
    return tr_auth_live(reinterpret_cast<tr_auth *>(auth), static_cast<uint64_t>(grant));
}

NATIVE(jobject, authRoute)(JNIEnv *env, jobject, jlong auth, jstring peer, jstring method, jstring path, jstring session, jbyteArray body) {
    const Text from(env, peer), verb(env, method), where(env, path), token(env, session);
    const Bytes bytes(env, body);
    tr_auth_reply reply;
    const int status = tr_auth_route(reinterpret_cast<tr_auth *>(auth), from.get(), verb.get(), where.get(),
                                     token.get(), nullptr, bytes.get(), bytes.size(), &reply);
    return env->NewObject(g_auth_reply, g_new_auth_reply, static_cast<jint>(status), static_cast<jlong>(reply.id),
                          static_cast<jint>(reply.retry_after), env->NewStringUTF(reply.json));
}

NATIVE(jlong, rtcOpen)(JNIEnv *env, jobject, jobject listener, jstring v4, jstring v6, jboolean h265, jint max_delta_bytes, jint max_bitrate) {
    auto *self = new Rtc;
    self->listener = env->NewGlobalRef(listener);
    self->v4 = Text(env, v4).get();
    self->v6 = Text(env, v6).get();
    self->ips[0] = self->v4.c_str();
    self->ips[1] = self->v6.c_str();

    tailrtc_config_t config = {};
    config.user_data = self;
    config.on_connected = [](void *user) { tell(user, kConnected); };
    config.on_disconnected = [](void *user) { tell(user, kDisconnected); };
    config.on_request_keyframe = [](void *user) { tell(user, kKeyFrame); };
    config.on_target_bitrate = [](void *user, uint32_t bps) { tell(user, kBitrate, static_cast<jint>(bps)); };
    config.on_datachannel_open = [](void *user, const char *label) {
        if (label && strcmp(label, "input") == 0) tell(user, kChannelOpen);
    };
    config.on_datachannel_message = on_message;
    config.max_bitrate_bps = static_cast<uint32_t>(max_bitrate);
    config.min_bitrate_bps = kMinBitrate;
    config.mtu = 1200;
    config.tailscale_only = 1;

    self->rtc = tailrtc_create(&config);
    self->opus = tailopus_create(48000, 2, 128000);
    int error = self->rtc && self->opus ? 0 : -100;
    if (!error) {
        tailrtc_set_preferred_codec(self->rtc, h265 ? "H265" : "H264");
        tailrtc_set_h265_max_delta_bytes(self->rtc, static_cast<uint32_t>(max_delta_bytes));
        error = tailrtc_bind_to_tailscale_interface(self->rtc, self->ips, 2);
    }
    if (error) {
        close_rtc(env, self);
        fail(env, "The media socket could not be tied to Tailscale", error);
        return 0;
    }
    return reinterpret_cast<jlong>(self);
}

NATIVE(jstring, rtcAnswer)(JNIEnv *env, jobject, jlong handle, jstring offer, jboolean again) {
    auto *self = reinterpret_cast<Rtc *>(handle);
    const Text sdp(env, offer);
    std::string answer(32768, '\0');
    const int error = (again ? tailrtc_renegotiate_offer : tailrtc_handle_offer)(self->rtc, sdp.get(), self->ips, 2, answer.data(), answer.size());
    if (error) {
        fail(env, "The offer was not accepted", error);
        return nullptr;
    }
    if (!again) tailrtc_set_media_clock(self->rtc, now_ns());
    return env->NewStringUTF(answer.c_str());
}

NATIVE(void, rtcLimitBitrate)(JNIEnv *, jobject, jlong handle, jint max_bitrate) {
    tailrtc_set_bitrate_limits(reinterpret_cast<Rtc *>(handle)->rtc, kMinBitrate, static_cast<uint32_t>(max_bitrate));
}

NATIVE(jlong, rtcFit)(JNIEnv *, jobject, jlong handle, jint width, jint height, jint fps, jint h265_level, jint max_width, jint max_height) {
    tailrtc_stats_t stats;
    tailrtc_get_stats(reinterpret_cast<Rtc *>(handle)->rtc, &stats);
    const tv::CaptureLimits limits = stats.negotiated_codec == TAILRTC_CODEC_H265
        ? tv::resolveHevcLimits(stats.negotiated_fmtp, h265_level)
        : tv::resolveH264Limits(stats.negotiated_profile_level_id);
    const tv::PixelSize size = tv::fittedPixelSize(width, height, fps, limits, max_width, max_height);
    return (static_cast<jlong>(size.width) << 32) | size.height;
}

NATIVE(jint, rtcVideo)(JNIEnv *env, jobject, jlong handle, jobject buffer, jint offset, jint size, jlong time_us, jboolean h265, jboolean key) {
    auto *self = reinterpret_cast<Rtc *>(handle);
    tailrtc_video_frame_t frame = {};
    frame.codec = h265 ? TAILRTC_CODEC_H265 : TAILRTC_CODEC_H264;
    frame.data = static_cast<const uint8_t *>(env->GetDirectBufferAddress(buffer)) + offset;
    frame.len = static_cast<size_t>(size);
    frame.rtp_timestamp_90khz = static_cast<uint32_t>(tr_media_video_pts_us(&self->last_video_us, static_cast<uint64_t>(time_us)) * 9 / 100);
    frame.is_keyframe = key;
    return tailrtc_send_video_frame_ex(self->rtc, &frame);
}

NATIVE(void, rtcAudio)(JNIEnv *env, jobject, jlong handle, jshortArray pcm, jint frames, jlong time_ns) {
    auto *self = reinterpret_cast<Rtc *>(handle);
    const uint64_t ns = static_cast<uint64_t>(time_ns);
    const uint32_t rtp = static_cast<uint32_t>(ns / 1000000000 * 48000 + ns % 1000000000 * 48000 / 1000000000);
    if (tr_media_audio_rtp_sync(&self->audio_clock, rtp, 1, self->pcm_frames, kAudioFrame, 0)) self->pcm_frames = 0;
    for (jint at = 0; at < frames;) {
        const jint take = std::min(static_cast<jint>(kAudioFrame - self->pcm_frames), frames - at);
        env->GetShortArrayRegion(pcm, at * 2, take * 2, self->pcm + self->pcm_frames * 2);
        at += take;
        self->pcm_frames += static_cast<uint32_t>(take);
        if (self->pcm_frames < kAudioFrame) continue;
        self->pcm_frames = 0;
        uint8_t packet[TAILRTC_AUDIO_MAX_PAYLOAD];
        const uint32_t stamp = tr_media_audio_rtp_commit(&self->audio_clock, kAudioFrame);
        const int size = tailopus_encode_i16(self->opus, self->pcm, kAudioFrame, packet, sizeof(packet));
        if (size > 0) tailrtc_send_audio_packet(self->rtc, packet, static_cast<size_t>(size), stamp);
    }
}

NATIVE(void, rtcText)(JNIEnv *env, jobject, jlong handle, jstring message) {
    const Text text(env, message);
    tailrtc_send_datachannel(reinterpret_cast<Rtc *>(handle)->rtc, text.get(), strlen(text.get()));
}

NATIVE(jlongArray, rtcStats)(JNIEnv *env, jobject, jlong handle) {
    tailrtc_stats_t stats;
    tailrtc_get_stats(reinterpret_cast<Rtc *>(handle)->rtc, &stats);
    const long profile = strtol(std::string(stats.negotiated_profile_level_id).substr(0, 2).c_str(), nullptr, 16);
    const jlong values[] = {
        stats.negotiated_codec == TAILRTC_CODEC_H265, profile, stats.audio_enabled,
        static_cast<jlong>(stats.frames_sent), static_cast<jlong>(stats.audio_packets_sent), static_cast<jlong>(stats.rtcp_rr_received),
    };
    jlongArray all = env->NewLongArray(static_cast<jsize>(std::size(values)));
    if (all) env->SetLongArrayRegion(all, 0, static_cast<jsize>(std::size(values)), values);
    return all;
}

NATIVE(void, rtcClose)(JNIEnv *env, jobject, jlong handle) {
    close_rtc(env, reinterpret_cast<Rtc *>(handle));
}
