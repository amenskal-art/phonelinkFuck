/*
 * IQScanner Link 1.1.9.4: host test of libuvc's stream.c: where a frame lost data on its way
 * (uvc_frame_t.damaged, damage_at, lost_packets), errored transfers sent again, a frame cut at
 * its maximum size.  Runs on a computer: run_tests.sh.
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "../libuvc/src/stream.c"

/* libusb and libuvc functions stream.c refers to: stubs */
int submits = 0;
int LIBUSB_CALL libusb_submit_transfer(struct libusb_transfer *t) { submits++; return 0; }
int LIBUSB_CALL libusb_cancel_transfer(struct libusb_transfer *t) { return 0; }
struct libusb_transfer * LIBUSB_CALL libusb_alloc_transfer(int n) { return calloc(1, sizeof(struct libusb_transfer) + n * sizeof(struct libusb_iso_packet_descriptor)); }
void LIBUSB_CALL libusb_free_transfer(struct libusb_transfer *t) { free(t); }
int LIBUSB_CALL libusb_control_transfer(libusb_device_handle *h, uint8_t a, uint8_t b, uint16_t c, uint16_t d, unsigned char *e, uint16_t f, unsigned int g) { return -1; }
int LIBUSB_CALL libusb_set_interface_alt_setting(libusb_device_handle *h, int a, int b) { return 0; }
int LIBUSB_CALL libusb_get_device_descriptor(libusb_device *d, struct libusb_device_descriptor *x) { return -1; }
int LIBUSB_CALL libusb_get_ss_endpoint_companion_descriptor(libusb_context *c, const struct libusb_endpoint_descriptor *e, struct libusb_ss_endpoint_companion_descriptor **o) { *o = 0; return -1; }
void LIBUSB_CALL libusb_free_ss_endpoint_companion_descriptor(struct libusb_ss_endpoint_companion_descriptor *d) {}
int LIBUSB_CALL libusb_get_device_speed(libusb_device *d) { return LIBUSB_SPEED_HIGH; }
uvc_error_t uvc_claim_if(uvc_device_handle_t *devh, int idx) { return 0; }
uvc_error_t uvc_release_if(uvc_device_handle_t *devh, int idx) { return 0; }
void uvc_print_stream_ctrl(uvc_stream_ctrl_t *ctrl, FILE *stream) {}
int __android_log_print(int prio, const char *tag, const char *fmt, ...) { return 0; }

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

/* one isochronous transfer of n packets: each packet a UVC payload (12-byte header, fid,
 * eof on the last of a frame), its data bytes counting up from `next` */
static unsigned char counter = 0;
static struct libusb_transfer *make(uvc_stream_handle_t *strmh, int n, int fid, int eofAt, const int *status, int dataLen) {
    struct libusb_transfer *t = libusb_alloc_transfer(n);
    t->num_iso_packets = n;
    t->buffer = malloc((size_t) n * 3072);
    t->status = LIBUSB_TRANSFER_COMPLETED;
    t->user_data = strmh;
    for (int i = 0; i < n; i++) {
        t->iso_packet_desc[i].length = 3072;
        t->iso_packet_desc[i].actual_length = 12 + dataLen;
        t->iso_packet_desc[i].status = status ? status[i] : 0;
        unsigned char *p = t->buffer + (size_t) i * 3072;
        memset(p, 0, 12);
        p[0] = 12;
        p[1] = 0x80 | (fid & 1) | (i == eofAt ? UVC_STREAM_EOF : 0);
        for (int k = 0; k < dataLen; k++) p[12 + k] = counter++;
    }
    return t;
}

int main(void) {
    uvc_stream_handle_t s;
    memset(&s, 0, sizeof(s));
    s.cur_ctrl.dwMaxVideoFrameSize = 64 * 1024;
    s.outbuf = malloc(s.cur_ctrl.dwMaxVideoFrameSize);
    s.holdbuf = malloc(s.cur_ctrl.dwMaxVideoFrameSize);
    s.meta_outbuf = malloc(LIBUVC_XFER_META_BUF_SIZE);
    s.meta_holdbuf = malloc(LIBUVC_XFER_META_BUF_SIZE);
    pthread_mutex_init(&s.cb_mutex, NULL);
    pthread_cond_init(&s.cb_cond, NULL);
    s.running = 1;
    s.damage_at = -1;
    s.hold_damage_at = -1;
    uvc_device_handle_t devh; memset(&devh, 0, sizeof(devh));
    s.devh = &devh;

    /* 1) a whole frame of 8 packets x 1000 bytes: not damaged */
    struct libusb_transfer *t = make(&s, 8, 0, 7, NULL, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_bytes == 8000, "frame size %zu", s.hold_bytes);
    CHECK(s.hold_damage_at == -1 && s.hold_lost_packets == 0, "whole frame marked: %d %u", s.hold_damage_at, s.hold_lost_packets);
    CHECK(submits == 1, "not sent again");

    /* 2) packet 3 of 8 lost (EXDEV): damaged at 3000 bytes, one lost */
    int st[8] = {0, 0, 0, LIBUSB_TRANSFER_ERROR, 0, 0, 0, 0};
    t = make(&s, 8, 1, 7, st, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_bytes == 7000, "damaged frame size %zu", s.hold_bytes);
    CHECK(s.hold_damage_at == 3000 && s.hold_lost_packets == 1, "damage %d lost %u", s.hold_damage_at, s.hold_lost_packets);

    /* 3) the next frame is whole again */
    t = make(&s, 8, 0, 7, NULL, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_damage_at == -1 && s.hold_lost_packets == 0, "damage carried over: %d", s.hold_damage_at);

    /* 4) the camera's error bit on packet 5: damaged at 5000 */
    t = make(&s, 8, 1, 7, NULL, 1000);
    t->buffer[5 * 3072 + 1] |= UVC_STREAM_ERR;
    _uvc_stream_callback(t);
    CHECK(s.hold_damage_at == 5000 && s.hold_lost_packets == 1, "err bit: %d %u", s.hold_damage_at, s.hold_lost_packets);

    /* 5) a frame over two transfers, the loss in the second: offset counts across them */
    t = make(&s, 8, 0, -1, NULL, 1000);
    _uvc_stream_callback(t);
    int st2[8] = {0, LIBUSB_TRANSFER_ERROR, LIBUSB_TRANSFER_ERROR, 0, 0, 0, 0, 0};
    t = make(&s, 8, 0, 7, st2, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_bytes == 14000 && s.hold_damage_at == 9000 && s.hold_lost_packets == 2,
          "two transfers: %zu %d %u", s.hold_bytes, s.hold_damage_at, s.hold_lost_packets);

    /* 6) a frame over its maximum size: cut, damaged where it was cut */
    s.cur_ctrl.dwMaxVideoFrameSize = 5500;
    t = make(&s, 8, 1, 7, NULL, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_damage_at == 5500 && s.hold_bytes == 5500, "cut at max size: %d (bytes %zu)", s.hold_damage_at, s.hold_bytes);
    s.cur_ctrl.dwMaxVideoFrameSize = 64 * 1024;
    /* ... and its rest made no frame: the next frame (fid 0) comes whole */
    uint32_t seq = s.hold_seq;
    t = make(&s, 4, 0, 3, NULL, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_seq == seq + 1 && s.hold_bytes == 4000 && s.hold_damage_at == -1,
          "after the cut: seq +%u bytes %zu damage %d", s.hold_seq - seq, s.hold_bytes, s.hold_damage_at);

    /* 7) a transfer that came back with an error: sent again (not let go), the frame damaged */
    int before = submits;
    t = make(&s, 8, 0, -1, NULL, 1000);
    _uvc_stream_callback(t);                     /* half a frame */
    t = make(&s, 8, 0, -1, NULL, 1000);
    t->status = LIBUSB_TRANSFER_ERROR;
    _uvc_stream_callback(t);
    CHECK(submits == before + 2, "an errored transfer was not sent again (%d)", submits - before);
    t = make(&s, 8, 0, 7, NULL, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_damage_at == 8000, "errored transfer: damage at %d", s.hold_damage_at);

    /* 8) a transfer that timed out with nothing in it: nothing lost; with data in it: lost */
    t = make(&s, 8, 1, -1, NULL, 1000);
    _uvc_stream_callback(t);                     /* half a frame */
    t = make(&s, 8, 1, -1, NULL, 1000);
    t->status = LIBUSB_TRANSFER_TIMED_OUT;
    t->actual_length = 0;
    _uvc_stream_callback(t);
    t = make(&s, 8, 1, 7, NULL, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_damage_at == -1 && s.hold_bytes == 16000, "timed out, empty: damage %d bytes %zu", s.hold_damage_at, s.hold_bytes);
    t = make(&s, 8, 0, -1, NULL, 1000);
    _uvc_stream_callback(t);
    t = make(&s, 8, 0, -1, NULL, 1000);
    t->status = LIBUSB_TRANSFER_TIMED_OUT;
    t->actual_length = 512;
    _uvc_stream_callback(t);
    t = make(&s, 8, 0, 7, NULL, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_damage_at == 8000, "timed out with data: damage %d", s.hold_damage_at);

    /* 9) a long run of errored transfers (a device in trouble): from the 500th on they are let
     *    go (as before 1.1.9.4: the app starts the stream again); one that came back whole
     *    starts the count again */
    s.error_run = 0;
    before = submits;
    for (int i = 0; i < 499; i++) {
        t = make(&s, 1, 1, -1, NULL, 10);
        t->status = LIBUSB_TRANSFER_ERROR;
        _uvc_stream_callback(t);
    }
    CHECK(submits == before + 499, "errored transfers sent again: %d of 499", submits - before);
    t = make(&s, 1, 1, -1, NULL, 10);
    t->status = LIBUSB_TRANSFER_ERROR;
    _uvc_stream_callback(t);
    CHECK(submits == before + 499, "the 500th errored transfer in a row sent again");
    t = make(&s, 1, 1, 0, NULL, 10);
    _uvc_stream_callback(t);
    t = make(&s, 1, 0, -1, NULL, 10);
    t->status = LIBUSB_TRANSFER_ERROR;
    before = submits;
    _uvc_stream_callback(t);
    CHECK(submits == before + 1 && s.error_run == 1, "after a whole transfer: errored one not sent again (%u)", s.error_run);

    /* 10) a packet lost before the frame's first byte (an empty one between frames): the
     *     frame is marked at 0 (the decoder takes it whole when it decodes whole) */
    t = make(&s, 1, 0, 0, NULL, 10);             /* (ends the frame on its way) */
    _uvc_stream_callback(t);
    int st3[4] = {LIBUSB_TRANSFER_ERROR, 0, 0, 0};
    t = make(&s, 4, 1, 3, st3, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_damage_at == 0 && s.hold_bytes == 3000, "lost before the first byte: %d (bytes %zu)", s.hold_damage_at, s.hold_bytes);
    /*     ... and then one inside it too: that one counts (else a frame missing data inside
     *     would pass for one that lost only an empty packet before it) */
    int st4[6] = {LIBUSB_TRANSFER_ERROR, 0, 0, LIBUSB_TRANSFER_ERROR, 0, 0};
    t = make(&s, 6, 0, 5, st4, 1000);
    _uvc_stream_callback(t);
    CHECK(s.hold_damage_at == 2000 && s.hold_lost_packets == 2, "lost before and inside: at %d, %u packets",
          s.hold_damage_at, s.hold_lost_packets);

    /* 11) the stream stopped: an errored transfer is freed, not sent again (uvc_stream_stop
     *     waits for all of them) */
    s.running = 0;
    s.error_run = 0;
    t = make(&s, 1, 1, -1, NULL, 10);
    t->status = LIBUSB_TRANSFER_ERROR;
    s.transfers[0] = t;
    before = submits;
    _uvc_stream_callback(t);
    CHECK(submits == before && s.transfers[0] == NULL, "stopped: errored transfer sent again or kept");

    printf(fails ? "%d FAILED\n" : "stream.c: all passed\n", fails);
    return fails != 0;
}
