// Thin C wrapper around Apple's ALAC decoder (third_party/alac, Apache 2.0).
#include <stdint.h>
#include <string.h>
#include "ALACDecoder.h"
#include "ALACBitUtilities.h"

extern "C" void *alac_create(int frames_per_packet, int sample_rate) {
    // ALACSpecificConfig, big-endian, as AirPlay senders use it: 16-bit stereo.
    uint8_t c[24];
    uint32_t fl = (uint32_t) frames_per_packet, sr = (uint32_t) sample_rate;
    c[0] = fl >> 24; c[1] = fl >> 16; c[2] = fl >> 8; c[3] = fl;
    c[4] = 0;    // compatibleVersion
    c[5] = 16;   // bitDepth
    c[6] = 40;   // pb
    c[7] = 10;   // mb
    c[8] = 14;   // kb
    c[9] = 2;    // numChannels
    c[10] = 0; c[11] = 255;                          // maxRun
    c[12] = 0; c[13] = 0; c[14] = 0; c[15] = 0;      // maxFrameBytes
    c[16] = 0; c[17] = 0; c[18] = 0; c[19] = 0;      // avgBitRate
    c[20] = sr >> 24; c[21] = sr >> 16; c[22] = sr >> 8; c[23] = sr;
    ALACDecoder *d = new ALACDecoder();
    if (d->Init(c, sizeof(c)) != 0) {
        delete d;
        return nullptr;
    }
    return d;
}

/** Decodes one packet into interleaved 16-bit stereo; returns the number of frames. */
extern "C" int alac_decode(void *h, const uint8_t *in, int len, int16_t *out, int max_frames) {
    ALACDecoder *d = (ALACDecoder *) h;
    BitBuffer bb;
    BitBufferInit(&bb, (uint8_t *) in, (uint32_t) len);
    uint32_t n = 0;
    if (d->Decode(&bb, (uint8_t *) out, (uint32_t) max_frames, 2, &n) != 0) return 0;
    return (int) n;
}

extern "C" void alac_destroy(void *h) {
    delete (ALACDecoder *) h;
}
