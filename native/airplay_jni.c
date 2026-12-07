/*
 * JNI bridge between UxPlay's AirPlay core and Android:
 *  - mirrored H.264 video goes to a hardware AMediaCodec rendering onto the Activity's Surface,
 *  - audio (ALAC / AAC-LC / AAC-ELD) is decoded and played through AAudio,
 *  - session events are reported to AirPlayService.onNativeEvent(type, a, b).
 */
#include <jni.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <aaudio/AAudio.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>

#include "raop.h"
#include "dnssd.h"
#include "logger.h"
#include "stream.h"

#define TAG "AirPlayNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

enum {
    EV_MIRROR_START = 1, EV_MIRROR_STOP = 2, EV_VIDEO_SIZE = 3,
    EV_AUDIO_START = 4, EV_AUDIO_STOP = 5, EV_CONN_RESET = 6, EV_CONNECTIONS = 7,
    EV_PIN = 8, EV_PIN_DONE = 9,
    EV_VIDEO_SCRUB = 11, EV_VIDEO_RATE = 12, EV_VIDEO_STOP = 13
};

void *alac_create(int frames_per_packet, int sample_rate);
int alac_decode(void *h, const uint8_t *in, int len, int16_t *out, int max_frames);
void alac_destroy(void *h);

static JavaVM *g_vm;
static jobject g_service;
static jmethodID g_on_event, g_on_url, g_playback_info;
static raop_t *g_raop;
static dnssd_t *g_dnssd;
static int g_connections;
static char g_host[64] = "FireTV";
static bool g_pin, g_hls;
static char g_regfile[512];
static char g_lang[64] = "en";
static pthread_mutex_t reglock = PTHREAD_MUTEX_INITIALIZER;

/* Used by lib/mdnsd instead of gethostname() (see build-native.sh). */
__attribute__((visibility("hidden"))) int airplay_gethostname(char *name, size_t len) {
    snprintf(name, len, "%s", g_host);
    return 0;
}

/* Gets a JNIEnv for this thread; *attached says whether release_env must detach it. */
static JNIEnv *get_env(bool *attached) {
    JNIEnv *env;
    *attached = false;
    if (!g_vm || !g_service) return NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;
        *attached = true;
    }
    return env;
}

static void release_env(JNIEnv *env, bool attached) {
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void event(int type, int a, int b) {
    bool attached;
    JNIEnv *env = get_env(&attached);
    if (!env) return;
    (*env)->CallVoidMethod(env, g_service, g_on_event, type, a, b);
    release_env(env, attached);
}

/* ------------------------------------------------------------------ video */

typedef struct { uint8_t *d; int n; int64_t pts; } frame_t;
#define MAX_FRAMES 900
#define MAX_QUEUE_BYTES (40 * 1024 * 1024)

static pthread_mutex_t vlock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *g_window;
static AMediaCodec *g_vcodec;
/* Every frame since the last key frame, so a decoder started late (Surface not ready yet,
 * or recreated) can catch up without waiting for the sender's next key frame. */
static frame_t g_q[MAX_FRAMES];
static int g_qn, g_qbytes;
static bool g_have_key;
static int g_out_w, g_out_h;

static void clear_queue(void) {
    for (int i = 0; i < g_qn; i++) free(g_q[i].d);
    g_qn = 0;
    g_qbytes = 0;
}

/* Finds NAL units in an Annex-B buffer (4-byte start codes, as UxPlay writes them). */
static bool find_nal(const uint8_t *d, int n, int type, const uint8_t **nal, int *len) {
    int i = 0;
    while (i + 4 < n) {
        if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) {
            int s = i + 4, e = s;
            while (e + 3 < n && !(d[e] == 0 && d[e + 1] == 0 && d[e + 2] == 0 && d[e + 3] == 1)) e++;
            if (e + 3 >= n) e = n;
            if ((d[s] & 0x1f) == type) {
                *nal = d + i;      /* keep the start code: MediaCodec csd wants it */
                *len = e - i;
                return true;
            }
            i = e;
        } else {
            i++;
        }
    }
    return false;
}

/* ---- minimal H.264 SPS reader: the picture size the sender really uses ---- */
typedef struct { const uint8_t *d; int n, bit; } bits_t;
static uint32_t rb(bits_t *b, int k) {
    uint32_t v = 0;
    while (k--) {
        int byte = b->bit >> 3;
        v = (v << 1) | (byte < b->n ? (b->d[byte] >> (7 - (b->bit & 7))) & 1 : 0);
        b->bit++;
    }
    return v;
}
static uint32_t ue(bits_t *b) {
    int z = 0;
    while (rb(b, 1) == 0 && z < 32) z++;
    return ((1u << z) - 1) + rb(b, z);
}
static int32_t se(bits_t *b) {
    uint32_t v = ue(b);
    return (v & 1) ? (int32_t) ((v + 1) / 2) : -(int32_t) (v / 2);
}
static bool sps_size(const uint8_t *nal, int len, int *w, int *h) {
    uint8_t rbsp[256];
    int n = 0;
    for (int i = 5; i < len && n < (int) sizeof(rbsp); i++) {   /* skip start code + NAL header */
        if (i >= 7 && nal[i] == 3 && nal[i - 1] == 0 && nal[i - 2] == 0) continue;
        rbsp[n++] = nal[i];
    }
    bits_t b = {rbsp, n, 0};
    int profile = (int) rb(&b, 8);
    rb(&b, 16);
    ue(&b);
    int chroma = 1;
    if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44 || profile == 83
        || profile == 86 || profile == 118 || profile == 128 || profile == 138 || profile == 139 || profile == 134) {
        chroma = (int) ue(&b);
        if (chroma == 3) rb(&b, 1);
        ue(&b);
        ue(&b);
        rb(&b, 1);
        if (rb(&b, 1)) {
            for (int i = 0; i < (chroma != 3 ? 8 : 12); i++) {
                if (rb(&b, 1)) {
                    int size = i < 6 ? 16 : 64, last = 8, next = 8;
                    for (int j = 0; j < size; j++) {
                        if (next != 0) next = (last + se(&b) + 256) % 256;
                        last = next == 0 ? last : next;
                    }
                }
            }
        }
    }
    ue(&b);
    uint32_t poc = ue(&b);
    if (poc == 0) {
        ue(&b);
    } else if (poc == 1) {
        rb(&b, 1);
        se(&b);
        se(&b);
        uint32_t k = ue(&b);
        for (uint32_t i = 0; i < k && i < 256; i++) se(&b);
    }
    ue(&b);
    rb(&b, 1);
    uint32_t wm = ue(&b), hm = ue(&b);
    uint32_t frame_mbs_only = rb(&b, 1);
    if (!frame_mbs_only) rb(&b, 1);
    rb(&b, 1);
    uint32_t cl = 0, cr = 0, ct = 0, cb = 0;
    if (rb(&b, 1)) {
        cl = ue(&b);
        cr = ue(&b);
        ct = ue(&b);
        cb = ue(&b);
    }
    int cx = chroma == 0 || chroma == 3 ? 1 : 2, cy = (chroma == 1 ? 2 : 1) * (2 - (int) frame_mbs_only);
    *w = (int) ((wm + 1) * 16) - (int) (cl + cr) * cx;
    *h = (int) ((2 - frame_mbs_only) * (hm + 1) * 16) - (int) (ct + cb) * cy;
    return *w > 0 && *h > 0 && *w <= 8192 && *h <= 8192;
}

static void drain_video(void) {
    AMediaCodecBufferInfo info;
    for (;;) {
        ssize_t idx = AMediaCodec_dequeueOutputBuffer(g_vcodec, &info, 0);
        if (idx >= 0) {
            /* show it now: the sender's clock means nothing to SurfaceFlinger */
            struct timespec ts;
            clock_gettime(CLOCK_MONOTONIC, &ts);
            AMediaCodec_releaseOutputBufferAtTime(g_vcodec, (size_t) idx,
                                                  (int64_t) ts.tv_sec * 1000000000LL + ts.tv_nsec);
        } else if (idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat *f = AMediaCodec_getOutputFormat(g_vcodec);
            int32_t w = 0, h = 0, l = 0, t = 0, r = -1, b = -1;
            AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_WIDTH, &w);
            AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_HEIGHT, &h);
            if (AMediaFormat_getInt32(f, "crop-left", &l) && AMediaFormat_getInt32(f, "crop-top", &t)
                && AMediaFormat_getInt32(f, "crop-right", &r) && AMediaFormat_getInt32(f, "crop-bottom", &b)) {
                w = r - l + 1;
                h = b - t + 1;
            }
            AMediaFormat_delete(f);
            LOGI("decoder output %dx%d", w, h);
        } else if (idx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
            continue;
        } else {
            break;
        }
    }
}

static void feed_video(const uint8_t *d, int n, int64_t pts) {
    for (int tries = 0; tries < 60; tries++) {
        ssize_t idx = AMediaCodec_dequeueInputBuffer(g_vcodec, 10000);
        if (idx >= 0) {
            size_t cap = 0;
            uint8_t *buf = AMediaCodec_getInputBuffer(g_vcodec, (size_t) idx, &cap);
            if (!buf || (size_t) n > cap) {
                AMediaCodec_queueInputBuffer(g_vcodec, (size_t) idx, 0, 0, pts, 0);
                LOGW("frame of %d bytes too big for input buffer %zu", n, cap);
                return;
            }
            memcpy(buf, d, (size_t) n);
            AMediaCodec_queueInputBuffer(g_vcodec, (size_t) idx, 0, (size_t) n, pts, 0);
            return;
        }
        drain_video();
    }
    LOGW("decoder busy: frame dropped");
}

static void stop_codec(void) {
    if (g_vcodec) {
        AMediaCodec_stop(g_vcodec);
        AMediaCodec_delete(g_vcodec);
        g_vcodec = NULL;
    }
}

static void start_codec(void) {
    if (!g_window || !g_have_key || g_qn == 0) return;
    const uint8_t *sps = NULL, *pps = NULL;
    int sps_len = 0, pps_len = 0;
    find_nal(g_q[0].d, g_q[0].n, 7, &sps, &sps_len);
    find_nal(g_q[0].d, g_q[0].n, 8, &pps, &pps_len);

    AMediaFormat *f = AMediaFormat_new();
    AMediaFormat_setString(f, AMEDIAFORMAT_KEY_MIME, "video/avc");
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_WIDTH, 1920);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_HEIGHT, 1080);
    AMediaFormat_setInt32(f, "max-width", 1920);
    AMediaFormat_setInt32(f, "max-height", 1920);
    AMediaFormat_setInt32(f, "low-latency", 1);
    if (sps && pps) {
        AMediaFormat_setBuffer(f, "csd-0", (void *) sps, (size_t) sps_len);
        AMediaFormat_setBuffer(f, "csd-1", (void *) pps, (size_t) pps_len);
    }
    g_vcodec = AMediaCodec_createDecoderByType("video/avc");
    if (!g_vcodec || AMediaCodec_configure(g_vcodec, f, g_window, NULL, 0) != AMEDIA_OK
        || AMediaCodec_start(g_vcodec) != AMEDIA_OK) {
        LOGW("cannot start H.264 decoder");
        if (g_vcodec) AMediaCodec_delete(g_vcodec);
        g_vcodec = NULL;
        AMediaFormat_delete(f);
        return;
    }
    AMediaFormat_delete(f);
    LOGI("H.264 decoder started, catching up %d frames", g_qn);
    for (int i = 0; i < g_qn; i++) {
        feed_video(g_q[i].d, g_q[i].n, g_q[i].pts);
        drain_video();
    }
}

static void video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data) {
    if (data->is_h265 || data->data_len <= 0) return;
    const uint8_t *nal;
    int len;
    bool key = find_nal(data->data, data->data_len, 7, &nal, &len) || find_nal(data->data, data->data_len, 5, &nal, &len);
    int64_t pts = (int64_t) (data->ntp_time_remote / 1000);

    pthread_mutex_lock(&vlock);
    if (key) {
        clear_queue();
        g_have_key = true;
        int w, h;
        if (find_nal(data->data, data->data_len, 7, &nal, &len) && sps_size(nal, len, &w, &h)
            && (w != g_out_w || h != g_out_h)) {
            g_out_w = w;
            g_out_h = h;
            LOGI("video size %dx%d", w, h);
            event(EV_VIDEO_SIZE, w, h);
        }
    }
    if (g_have_key) {
        if (g_qn < MAX_FRAMES && g_qbytes + data->data_len < MAX_QUEUE_BYTES) {
            uint8_t *copy = malloc((size_t) data->data_len);
            if (copy) {
                memcpy(copy, data->data, (size_t) data->data_len);
                g_q[g_qn].d = copy;
                g_q[g_qn].n = data->data_len;
                g_q[g_qn].pts = pts;
                g_qn++;
                g_qbytes += data->data_len;
            }
        } else {
            clear_queue();   /* too long without a key frame: wait for the next one */
            g_have_key = false;
        }
    }
    if (g_vcodec) {
        feed_video(data->data, data->data_len, pts);
        drain_video();
    } else if (g_window && g_have_key) {
        start_codec();
    }
    pthread_mutex_unlock(&vlock);
}

static void video_stop_all(void) {
    pthread_mutex_lock(&vlock);
    stop_codec();
    clear_queue();
    g_have_key = false;
    g_out_w = g_out_h = 0;
    pthread_mutex_unlock(&vlock);
}

static void mirror_video_running(void *cls, bool running) {
    LOGI("mirroring %s", running ? "started" : "stopped");
    if (!running) video_stop_all();
    event(running ? EV_MIRROR_START : EV_MIRROR_STOP, 0, 0);
}

static void video_reset(void *cls, reset_type_t type) {
    LOGI("video reset %d", (int) type);
    switch (type) {
        case RESET_TYPE_NOHOLD:            /* another sender took over */
            if (g_hls) raop_destroy_airplay_video(g_raop, -1);
            event(EV_VIDEO_STOP, 0, 0);
            /* fall through */
        case RESET_TYPE_RTP_SHUTDOWN:
        case RESET_TYPE_RTP_TO_HLS_TEARDOWN:
            video_stop_all();
            event(EV_MIRROR_STOP, 0, 0);
            break;
        case RESET_TYPE_HLS_SHUTDOWN:
            event(EV_VIDEO_STOP, 0, 0);
            raop_destroy_airplay_video(g_raop, -1);
            raop_remove_hls_connections(g_raop);
            break;
        case RESET_TYPE_HLS_EOS:
            event(EV_VIDEO_STOP, 0, 0);
            break;
        default:
            break;
    }
}

/* ------------------------------------------------------------------ video links (HLS) */

static void on_video_play(void *cls, const char *location, const float start) {
    LOGI("video link, start at %.1f s", start);
    bool attached;
    JNIEnv *env = get_env(&attached);
    if (!env) return;
    jstring url = (*env)->NewStringUTF(env, location);
    (*env)->CallVoidMethod(env, g_service, g_on_url, url, (jfloat) start);
    (*env)->DeleteLocalRef(env, url);
    release_env(env, attached);
}

static void on_video_scrub(void *cls, const float position) {
    event(EV_VIDEO_SCRUB, (int) (position * 1000.0f), 0);
}

static void on_video_rate(void *cls, const float rate) {
    event(EV_VIDEO_RATE, rate > 0.5f ? 1 : 0, 0);
}

static void on_video_stop(void *cls) {
    event(EV_VIDEO_STOP, 0, 0);
}

/* {duration, position, rate, finished} from the Java player, in seconds */
static bool playback_state(double out[4]) {
    bool attached, ok = false;
    JNIEnv *env = get_env(&attached);
    if (!env) return false;
    jdoubleArray arr = (jdoubleArray) (*env)->CallObjectMethod(env, g_service, g_playback_info);
    if (arr && !(*env)->ExceptionCheck(env)) {
        (*env)->GetDoubleArrayRegion(env, arr, 0, 4, out);
        (*env)->DeleteLocalRef(env, arr);
        ok = true;
    }
    release_env(env, attached);
    return ok;
}

static void on_video_acquire_playback_info(void *cls, playback_info_t *info) {
    double st[4] = {0, 0, 0, 0};
    playback_state(st);
    info->duration = st[0];
    info->position = st[1];
    info->rate = (float) st[2];
    info->seek_start = 0;
    info->seek_duration = st[0];
    info->ready_to_play = true;
    info->playback_buffer_empty = false;
    info->playback_buffer_full = true;
    info->playback_likely_to_keep_up = true;
    if (st[3] > 0.5) {               /* reached the end */
        info->position = -1.0;
        info->duration = -1.0;
    }
}

static float on_video_playlist_remove(void *cls) {
    double st[4] = {0, 0, 0, 0};
    event(EV_VIDEO_RATE, 0, 0);
    playback_state(st);
    return (float) st[1];
}

static void get_custom_profile(void *cls, const char **profile) {
    *profile = NULL;
}

static int video_set_codec_and_size(void *cls, video_codec_t codec, unsigned short ws, unsigned short hs,
                                    unsigned short x, unsigned short y, unsigned short w, unsigned short h) {
    LOGI("sender screen %ux%u, video %ux%u", ws, hs, w, h);
    return 0;
}

static void video_flush(void *cls) {}
static void video_pause(void *cls) {}
static void video_resume(void *cls) {}

/* ------------------------------------------------------------------ audio */

static pthread_mutex_t alock = PTHREAD_MUTEX_INITIALIZER;
static int g_ct;
static int g_spf;
static AMediaCodec *g_acodec;
static void *g_alac;
static AAudioStream *g_aout;
static volatile float g_gain = 1.0f;
static int16_t g_pcm[8192 * 2];

static void audio_out_close(void) {
    if (g_aout) {
        AAudioStream_requestStop(g_aout);
        AAudioStream_close(g_aout);
        g_aout = NULL;
    }
}

static bool audio_out_open(int rate, int channels) {
    if (g_aout) return true;
    AAudioStreamBuilder *b;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return false;
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(b, channels);
    AAudioStreamBuilder_setSampleRate(b, rate);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_NONE);
    aaudio_result_t r = AAudioStreamBuilder_openStream(b, &g_aout);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) {
        LOGW("AAudio open failed: %s", AAudio_convertResultToText(r));
        g_aout = NULL;
        return false;
    }
    AAudioStream_setBufferSizeInFrames(g_aout, AAudioStream_getBufferCapacityInFrames(g_aout));
    AAudioStream_requestStart(g_aout);
    return true;
}

static void audio_teardown(void) {
    if (g_acodec) {
        AMediaCodec_stop(g_acodec);
        AMediaCodec_delete(g_acodec);
        g_acodec = NULL;
    }
    if (g_alac) {
        alac_destroy(g_alac);
        g_alac = NULL;
    }
    audio_out_close();
    g_ct = 0;
}

static void play_pcm(int16_t *pcm, int frames) {
    if (frames <= 0 || !audio_out_open(44100, 2)) return;
    float gain = g_gain;
    if (gain < 0.999f) {
        for (int i = 0; i < frames * 2; i++) pcm[i] = (int16_t) lrintf(pcm[i] * gain);
    }
    AAudioStream_write(g_aout, pcm, frames, 50 * 1000 * 1000LL);
}

static void drain_audio(void) {
    AMediaCodecBufferInfo info;
    for (;;) {
        ssize_t idx = AMediaCodec_dequeueOutputBuffer(g_acodec, &info, 0);
        if (idx >= 0) {
            size_t cap;
            uint8_t *buf = AMediaCodec_getOutputBuffer(g_acodec, (size_t) idx, &cap);
            if (buf && info.size > 0) {
                int frames = info.size / 4;
                if (frames > 8192) frames = 8192;
                memcpy(g_pcm, buf + info.offset, (size_t) frames * 4);
                play_pcm(g_pcm, frames);
            }
            AMediaCodec_releaseOutputBuffer(g_acodec, (size_t) idx, false);
        } else if (idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED || idx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
            continue;
        } else {
            break;
        }
    }
}

static void start_aac(int ct) {
    /* AudioSpecificConfig: AAC-ELD 44.1 kHz stereo 480 spf, or AAC-LC 44.1 kHz stereo */
    static const uint8_t eld[] = {0xf8, 0xe8, 0x50, 0x00};
    static const uint8_t lc[] = {0x12, 0x10};
    AMediaFormat *f = AMediaFormat_new();
    AMediaFormat_setString(f, AMEDIAFORMAT_KEY_MIME, "audio/mp4a-latm");
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_SAMPLE_RATE, 44100);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_CHANNEL_COUNT, 2);
    if (ct == 8) AMediaFormat_setBuffer(f, "csd-0", (void *) eld, sizeof(eld));
    else AMediaFormat_setBuffer(f, "csd-0", (void *) lc, sizeof(lc));
    g_acodec = AMediaCodec_createDecoderByType("audio/mp4a-latm");
    if (!g_acodec || AMediaCodec_configure(g_acodec, f, NULL, NULL, 0) != AMEDIA_OK
        || AMediaCodec_start(g_acodec) != AMEDIA_OK) {
        LOGW("cannot start AAC decoder (ct=%d)", ct);
        if (g_acodec) AMediaCodec_delete(g_acodec);
        g_acodec = NULL;
    }
    AMediaFormat_delete(f);
}

static void audio_get_format(void *cls, unsigned char *ct, unsigned short *spf, bool *using_screen,
                             bool *is_media, uint64_t *audio_format) {
    LOGI("audio format ct=%d spf=%d screen=%d media=%d", *ct, *spf, *using_screen, *is_media);
    pthread_mutex_lock(&alock);
    audio_teardown();
    g_ct = *ct;
    g_spf = *spf;
    if (g_ct == 2) g_alac = alac_create(g_spf ? g_spf : 352, 44100);
    else if (g_ct == 4 || g_ct == 8) start_aac(g_ct);
    pthread_mutex_unlock(&alock);
    event(EV_AUDIO_START, *ct, *using_screen ? 1 : 0);
}

static void audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data) {
    if (data->data_len <= 0) return;
    pthread_mutex_lock(&alock);
    if (g_ct == 2 && g_alac) {
        int frames = alac_decode(g_alac, data->data, data->data_len, g_pcm, 8192);
        play_pcm(g_pcm, frames);
    } else if (g_acodec) {
        ssize_t idx = AMediaCodec_dequeueInputBuffer(g_acodec, 5000);
        if (idx >= 0) {
            size_t cap;
            uint8_t *buf = AMediaCodec_getInputBuffer(g_acodec, (size_t) idx, &cap);
            int n = data->data_len > (int) cap ? (int) cap : data->data_len;
            memcpy(buf, data->data, (size_t) n);
            AMediaCodec_queueInputBuffer(g_acodec, (size_t) idx, 0, (size_t) n,
                                         (uint64_t) (data->ntp_time_remote / 1000), 0);
        }
        drain_audio();
    }
    pthread_mutex_unlock(&alock);
}

static void audio_flush(void *cls) {
    pthread_mutex_lock(&alock);
    if (g_acodec) AMediaCodec_flush(g_acodec);
    pthread_mutex_unlock(&alock);
}

static double audio_set_client_volume(void *cls) {
    return g_gain >= 0.999f ? 0.0 : 20.0 * log10(g_gain > 0.0001f ? g_gain : 0.0001f);
}

static void audio_set_volume(void *cls, float volume) {
    /* AirPlay sends -30..0 dB, -144 for mute */
    g_gain = (volume <= -30.0f) ? 0.0f : powf(10.0f, volume / 20.0f);
}

/* ------------------------------------------------------------------ connection */

static void conn_init(void *cls) {
    event(EV_CONNECTIONS, ++g_connections, 0);
}

static void conn_destroy(void *cls) {
    if (--g_connections <= 0) {
        g_connections = 0;
        pthread_mutex_lock(&alock);
        audio_teardown();
        pthread_mutex_unlock(&alock);
        event(EV_AUDIO_STOP, 0, 0);
    }
    event(EV_CONNECTIONS, g_connections, 0);
}

static void conn_reset(void *cls, int reason) {
    LOGW("connection reset (%d)", reason);
    event(EV_CONN_RESET, reason, 0);
}

static void conn_feedback(void *cls) {}

static void report_client_request(void *cls, char *deviceid, char *model, char *name, bool *admit) {
    LOGI("connection from %s (%s)", name ? name : "?", model ? model : "?");
    *admit = true;
}

/* ------------------------------------------------------------------ PIN pairing */

/* Devices that entered the PIN once: one base64 public key per line in g_regfile. */
static bool is_registered(const char *pk) {
    bool found = false;
    char line[256];
    FILE *f = fopen(g_regfile, "r");
    if (!f) return false;
    while (!found && fgets(line, sizeof(line), f)) {
        line[strcspn(line, "\r\n")] = 0;
        found = strcmp(line, pk) == 0;
    }
    fclose(f);
    return found;
}

/* UxPlay makes a random PIN single-use: pair-setup-pin resets it to 0 at the
 * first attempt, so after one typo every retry is checked against "0000".
 * Once a code is shown, we pin it (value + 10000 = fixed PIN) so it stays valid
 * for retries, and go back to random once a device pairs or the code is old. */
#define PIN_VALID_SEC 120
static time_t g_pin_shown;

static void pin_reset_if_stale(bool force) {
    if (g_pin_shown && (force || time(NULL) - g_pin_shown > PIN_VALID_SEC)) {
        g_pin_shown = 0;
        if (g_raop) raop_set_plist(g_raop, "pin", 0);
    }
}

static bool check_register(void *cls, const char *pk) {
    if (!g_pin) return true;
    pin_reset_if_stale(false);
    pthread_mutex_lock(&reglock);
    bool ok = is_registered(pk);
    pthread_mutex_unlock(&reglock);
    LOGI("returning device %s", ok ? "known" : "unknown: asking for a PIN");
    return ok;
}

static void register_client(void *cls, const char *id, const char *pk, const char *name) {
    if (!g_pin) return;
    pthread_mutex_lock(&reglock);
    if (!is_registered(pk)) {
        FILE *f = fopen(g_regfile, "a");
        if (f) {
            fprintf(f, "%s\n", pk);
            fclose(f);
        }
        LOGI("new device paired");
    }
    pthread_mutex_unlock(&reglock);
    pin_reset_if_stale(true);
    event(EV_PIN_DONE, 0, 0);
}

static void display_pin(void *cls, char *pin) {
    int code = atoi(pin);
    if (!g_pin_shown && g_raop) raop_set_plist(g_raop, "pin", 10000 + code);
    g_pin_shown = time(NULL);
    event(EV_PIN, code, 0);
}

static const char *passwd(void *cls, int *len) {
    /* No password. The PIN pairing (pair-setup-pin, then check_register in
     * pair-verify) controls access. UxPlay at this commit treats any non-zero
     * len, -2 included, as "ask for a digest password" and then crashes on the
     * NULL password in pairing_digest_verify. */
    *len = 0;
    return NULL;
}
static void export_dacp(void *cls, const char *active_remote, const char *dacp_id) {}
static void audio_set_metadata(void *cls, const void *buffer, int buflen) {}
static void audio_set_coverart(void *cls, const void *buffer, int buflen) {}
static void audio_stop_coverart_rendering(void *cls) {}
static void audio_set_progress(void *cls, uint32_t *start, uint32_t *curr, uint32_t *end) {}

static void log_callback(void *cls, int level, const char *msg) {
    int p = level <= LOGGER_ERR ? ANDROID_LOG_ERROR : level == LOGGER_WARNING ? ANDROID_LOG_WARN
          : level == LOGGER_DEBUG ? ANDROID_LOG_DEBUG : ANDROID_LOG_INFO;
    __android_log_write(p, "UxPlay", msg);
}

/* ------------------------------------------------------------------ JNI */

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    g_vm = vm;
    ntp_global_init();
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL
Java_dev_shelf_airplay_AirPlayService_nativeStart(JNIEnv *env, jobject thiz, jstring jname, jbyteArray jhw,
                                                  jstring jkeyfile, jstring jregfile, jstring jlang,
                                                  jint width, jint height, jint fps, jboolean pin, jboolean hls) {
    if (g_raop) return 0;
    if (!g_service) {
        g_service = (*env)->NewGlobalRef(env, thiz);
        jclass c = (*env)->GetObjectClass(env, thiz);
        g_on_event = (*env)->GetMethodID(env, c, "onNativeEvent", "(III)V");
        g_on_url = (*env)->GetMethodID(env, c, "onNativeUrl", "(Ljava/lang/String;F)V");
        g_playback_info = (*env)->GetMethodID(env, c, "playbackInfo", "()[D");
    }
    g_pin = pin;
    g_pin_shown = 0;
    g_hls = hls;
    const char *s = (*env)->GetStringUTFChars(env, jregfile, NULL);
    snprintf(g_regfile, sizeof(g_regfile), "%s", s);
    (*env)->ReleaseStringUTFChars(env, jregfile, s);
    s = (*env)->GetStringUTFChars(env, jlang, NULL);
    snprintf(g_lang, sizeof(g_lang), "%s", s[0] ? s : "en");
    (*env)->ReleaseStringUTFChars(env, jlang, s);
    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    const char *keyfile = (*env)->GetStringUTFChars(env, jkeyfile, NULL);
    jbyte hw[6];
    (*env)->GetByteArrayRegion(env, jhw, 0, 6, hw);
    char mac[18];
    snprintf(mac, sizeof(mac), "%02x:%02x:%02x:%02x:%02x:%02x",
             hw[0] & 0xff, hw[1] & 0xff, hw[2] & 0xff, hw[3] & 0xff, hw[4] & 0xff, hw[5] & 0xff);
    int rc = 0, err = 0;
    snprintf(g_host, sizeof(g_host), "FireTV-%02x%02x", hw[4] & 0xff, hw[5] & 0xff);

    /* pin_pw 1 adds pw=true and sf=0x8c to the TXT records, which make the sender start PIN pairing */
    g_dnssd = dnssd_init(name, (int) strlen(name), (const char *) hw, 6, g_pin ? 1 : 0, &err);
    if (err || !g_dnssd) {
        LOGW("dnssd_init failed: %d", err);
        rc = -1;
        goto out;
    }
    dnssd_set_airplay_features(g_dnssd, 0, g_hls);   /* video links (HLS) */
    dnssd_set_airplay_features(g_dnssd, 4, g_hls);
    dnssd_set_airplay_features(g_dnssd, 42, 0);      /* H.264 only */
    dnssd_set_airplay_features(g_dnssd, 27, g_pin);  /* legacy pairing, needed for the PIN */

    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.conn_init = conn_init;
    cbs.conn_destroy = conn_destroy;
    cbs.conn_reset = conn_reset;
    cbs.conn_feedback = conn_feedback;
    cbs.audio_process = audio_process;
    cbs.video_process = video_process;
    cbs.audio_flush = audio_flush;
    cbs.video_flush = video_flush;
    cbs.video_pause = video_pause;
    cbs.video_resume = video_resume;
    cbs.audio_set_client_volume = audio_set_client_volume;
    cbs.audio_set_volume = audio_set_volume;
    cbs.audio_get_format = audio_get_format;
    cbs.audio_set_metadata = audio_set_metadata;
    cbs.audio_set_coverart = audio_set_coverart;
    cbs.audio_stop_coverart_rendering = audio_stop_coverart_rendering;
    cbs.audio_set_progress = audio_set_progress;
    cbs.report_client_request = report_client_request;
    cbs.display_pin = display_pin;
    cbs.register_client = register_client;
    cbs.check_register = check_register;
    cbs.passwd = passwd;
    cbs.export_dacp = export_dacp;
    cbs.video_reset = video_reset;
    cbs.video_set_codec_and_size = video_set_codec_and_size;
    cbs.mirror_video_running = mirror_video_running;
    cbs.on_video_play = on_video_play;
    cbs.on_video_scrub = on_video_scrub;
    cbs.on_video_rate = on_video_rate;
    cbs.on_video_stop = on_video_stop;
    cbs.on_video_acquire_playback_info = on_video_acquire_playback_info;
    cbs.on_video_playlist_remove = on_video_playlist_remove;
    cbs.get_custom_profile = get_custom_profile;

    g_raop = raop_init(&cbs);
    if (!g_raop) {
        rc = -2;
        goto out;
    }
    raop_set_log_callback(g_raop, log_callback, NULL);
    raop_set_log_level(g_raop, LOGGER_INFO);
    if (raop_init2(g_raop, 1, mac, keyfile)) {
        free(g_raop);
        g_raop = NULL;
        rc = -3;
        goto out;
    }
    raop_set_plist(g_raop, "width", width);
    raop_set_plist(g_raop, "height", height);
    raop_set_plist(g_raop, "refreshRate", fps);
    raop_set_plist(g_raop, "maxFPS", fps);
    if (g_pin) raop_set_plist(g_raop, "pin", 0);    /* a new random PIN for each new device */
    if (g_hls) {
        raop_set_plist(g_raop, "hls", 1);
        raop_set_lang(g_raop, g_lang, NULL, g_lang);
    }

    unsigned short tcp[3] = {0}, udp[3] = {0};
    raop_set_tcp_ports(g_raop, tcp);
    raop_set_udp_ports(g_raop, udp);
    unsigned short port = raop_get_port(g_raop);
    if (raop_start_httpd(g_raop, &port) < 0) {
        rc = -4;
        goto out;
    }
    raop_set_port(g_raop, port);
    raop_set_dnssd(g_raop, g_dnssd);
    if (dnssd_register_raop(g_dnssd, port) || dnssd_register_airplay(g_dnssd, port)) {
        LOGW("mDNS registration failed");
        rc = -5;
        goto out;
    }
    LOGI("AirPlay receiver \"%s\" listening on port %u", name, port);

out:
    (*env)->ReleaseStringUTFChars(env, jname, name);
    (*env)->ReleaseStringUTFChars(env, jkeyfile, keyfile);
    return rc;
}

JNIEXPORT void JNICALL
Java_dev_shelf_airplay_AirPlayService_nativeStop(JNIEnv *env, jobject thiz) {
    if (g_dnssd) {
        dnssd_unregister_raop(g_dnssd);
        dnssd_unregister_airplay(g_dnssd);
    }
    if (g_raop) {
        raop_destroy(g_raop);
        g_raop = NULL;
    }
    if (g_dnssd) {
        dnssd_destroy(g_dnssd);
        g_dnssd = NULL;
    }
    video_stop_all();
    pthread_mutex_lock(&alock);
    audio_teardown();
    pthread_mutex_unlock(&alock);
    g_connections = 0;
}

/* The Java player reached the end of a video link. */
JNIEXPORT void JNICALL
Java_dev_shelf_airplay_AirPlayService_nativeVideoEnded(JNIEnv *env, jclass clazz) {
    if (g_raop) raop_handle_eos(g_raop);
}

JNIEXPORT void JNICALL
Java_dev_shelf_airplay_AirPlayService_nativeSetSurface(JNIEnv *env, jclass clazz, jobject surface) {
    pthread_mutex_lock(&vlock);
    stop_codec();
    if (g_window) {
        ANativeWindow_release(g_window);
        g_window = NULL;
    }
    if (surface) {
        g_window = ANativeWindow_fromSurface(env, surface);
        start_codec();
    }
    pthread_mutex_unlock(&vlock);
}
