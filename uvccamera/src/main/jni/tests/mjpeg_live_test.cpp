/*
 * IQScanner Link 1.1.9.4: host test of MjpegLive (UVCCamera/MjpegLive.h): MJPEG frames that
 * lost data on their way into the live picture.  Runs on a computer: run_tests.sh.
 *
 * The frames are made here with libjpeg as a UVC camera sends them (baseline, 4:2:2 or
 * 4:2:0, with or without restart markers, with or without Huffman tables), from pictures
 * like the scanner's: "detailed" (fine texture everywhere: big frames, like a carpet or a
 * marble floor) and "plain" (smooth: small frames, like a wall).  Then data is taken out of
 * them as the USB loses it, and the live picture must never show a wrong row.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <chrono>
#include <string>
#include <vector>

#include "MjpegLive.h"
#include "turbojpeg.h"

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

static uint32_t rnd = 5;
static uint32_t next() {
    rnd = rnd * 1664525u + 1013904223u;
    return rnd >> 8;
}

static uint8_t clamp(int v) { return (uint8_t) (v < 0 ? 0 : v > 255 ? 255 : v); }

/** A picture like the scanner's, RGB. */
static std::vector<uint8_t> scene(int w, int h, bool detailed) {
    std::vector<uint8_t> rgb((size_t) w * h * 3);
    uint32_t s = 12345;
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            int r = 60 + x * 120 / w, g = 80 + y * 100 / h, b = 150 - x * 60 / w;
            // a few soft shapes
            const int dx = x - w / 3, dy = y - h / 2;
            if (dx * dx + dy * dy < (h / 4) * (h / 4)) { r += 40; g -= 20; }
            if (x > w * 2 / 3 && y > h / 5 && y < h * 3 / 5) { b += 50; }
            if (detailed) {
                s = s * 1103515245u + 12345u;
                const int n = (int) ((s >> 16) & 0x3F) - 32;                 // grain
                const int c = (((x / 3) ^ (y / 3)) & 1) ? 24 : -24;           // fine pattern
                r += n + c;
                g += n / 2 - c;
                b += n / 2 + c / 2;
            }
            uint8_t *p = &rgb[((size_t) y * w + x) * 3];
            p[0] = clamp(r);
            p[1] = clamp(g);
            p[2] = clamp(b);
        }
    }
    return rgb;
}

/** An MJPEG frame of it as a UVC camera sends one. */
static std::vector<uint8_t> mjpeg(const std::vector<uint8_t> &rgb, int w, int h, bool h2v2, int restartRows) {
    struct jpeg_compress_struct c;
    struct jpeg_error_mgr e;
    c.err = jpeg_std_error(&e);
    jpeg_create_compress(&c);
    unsigned char *mem = NULL;
    unsigned long memSize = 0;
    jpeg_mem_dest(&c, &mem, &memSize);
    c.image_width = (JDIMENSION) w;
    c.image_height = (JDIMENSION) h;
    c.input_components = 3;
    c.in_color_space = JCS_RGB;
    jpeg_set_defaults(&c);
    jpeg_set_quality(&c, 90, TRUE);
    c.comp_info[0].h_samp_factor = 2;
    c.comp_info[0].v_samp_factor = h2v2 ? 2 : 1;
    c.restart_in_rows = restartRows;
    jpeg_start_compress(&c, TRUE);
    while (c.next_scanline < c.image_height) {
        JSAMPROW row = (JSAMPROW) &rgb[(size_t) c.next_scanline * w * 3];
        jpeg_write_scanlines(&c, &row, 1);
    }
    jpeg_finish_compress(&c);
    std::vector<uint8_t> v(mem, mem + memSize);
    free(mem);
    jpeg_destroy_compress(&c);
    return v;
}

/** The frame without its Huffman tables, as many UVC cameras send MJPEG (the standard tables). */
static std::vector<uint8_t> withoutTables(const std::vector<uint8_t> &j) {
    std::vector<uint8_t> o(j.begin(), j.begin() + 2);
    size_t i = 2;
    while (i + 4 <= j.size() && j[i] == 0xFF) {
        const uint8_t m = j[i + 1];
        const size_t len = ((size_t) j[i + 2] << 8) | j[i + 3];
        if (m == 0xDA) break;
        if (m != 0xC4) o.insert(o.end(), j.begin() + (long) i, j.begin() + (long) (i + 2 + len));
        i += 2 + len;
    }
    o.insert(o.end(), j.begin() + (long) i, j.end());
    return o;
}

/** Where the entropy-coded data starts (after the scan header). */
static size_t scanStart(const std::vector<uint8_t> &j) {
    for (size_t i = 2; i + 3 < j.size();) {
        if (j[i] != 0xFF) return 0;
        const uint8_t m = j[i + 1];
        const size_t len = ((size_t) j[i + 2] << 8) | j[i + 3];
        if (m == 0xDA) return i + 2 + len;
        i += 2 + len;
    }
    return 0;
}

/** The rows from the top that are the same in a and b. */
static int rowsEqual(const uint8_t *a, const uint8_t *b, int w, int rows) {
    for (int y = 0; y < rows; y++)
        if (memcmp(a + (size_t) y * w * 4, b + (size_t) y * w * 4, (size_t) w * 4)) return y;
    return rows;
}

static std::vector<uint8_t> cutOut(const std::vector<uint8_t> &j, size_t at, size_t n) {
    std::vector<uint8_t> d(j.begin(), j.begin() + (long) at);
    d.insert(d.end(), j.begin() + (long) (at + n), j.end());
    return d;
}

struct Variant {
    const char *name;
    int w, h;
    bool detailed, h2v2, noTables;
    int restartRows;
    int trials;
};

int main() {
    const Variant variants[] = {
            {"1080p detailed 4:2:2",                  1920, 1080, true,  false, false, 0, 200},
            {"1080p detailed 4:2:0",                  1920, 1080, true,  true,  false, 0, 200},
            {"1080p plain 4:2:2",                     1920, 1080, false, false, false, 0, 200},
            {"1080p plain 4:2:0",                     1920, 1080, false, true,  false, 0, 200},
            {"1080p detailed 4:2:2 restart markers",  1920, 1080, true,  false, false, 1, 200},
            {"1080p plain 4:2:2 restart markers",     1920, 1080, false, false, false, 1, 200},
            {"1080p detailed 4:2:2 no Huffman tables", 1920, 1080, true, false, true,  0, 200},
            {"720p detailed 4:2:2",                   1280, 720,  true,  false, false, 0, 200},
            {"4K detailed 4:2:2",                     3840, 2160, true,  false, false, 0, 40},
    };
    for (const Variant &v : variants) {
        const int W = v.w, H = v.h;
        const std::vector<uint8_t> rgb = scene(W, H, v.detailed);
        const std::vector<uint8_t> withTables = mjpeg(rgb, W, H, v.h2v2, v.restartRows);
        const std::vector<uint8_t> jpg = v.noTables ? withoutTables(withTables) : withTables;
        int denom = 1;
        while (denom < 8 && W / denom > 1280) denom *= 2;       // as UVCPreview.cpp live_denom
        printf("== %s: %zu bytes, live at 1/%d\n", v.name, jpg.size(), denom);

        // 1) a whole frame: the picture, exactly TurboJPEG's decoding at that size (1.1.9.3 decoded
        //    with TurboJPEG at full size)
        MjpegLive live;
        int r = live.decodeLive(jpg.data(), jpg.size(), -1, denom);
        CHECK(r == MjpegLive::WHOLE, "whole frame: %d", r);
        CHECK(live.width() == MjpegLive::scaled(W, denom) && live.height() == MjpegLive::scaled(H, denom),
              "size %dx%d", live.width(), live.height());
        CHECK(live.pictureReady() && live.freshRows() == live.height(), "not ready after a whole frame");
        const int lw = live.width(), lh = live.height();
        const std::vector<uint8_t> ref(live.picture(), live.picture() + (size_t) lw * lh * 4);
        CHECK(ref[3] == 0xFF && ref[ref.size() - 1] == 0xFF, "X byte not opaque");
        {
            tjhandle tj = tjInitDecompress();
            std::vector<uint8_t> t((size_t) lw * lh * 4);
            CHECK(tjDecompress2(tj, withTables.data(), (unsigned long) withTables.size(), t.data(), lw, 0, lh, TJPF_RGBX, 0) == 0,
                  "turbojpeg failed");
            CHECK(memcmp(t.data(), ref.data(), t.size()) == 0, "live picture not turbojpeg's");
            tjDestroy(tj);
        }
        if (v.noTables) {
            MjpegLive l;
            l.decodeLive(withTables.data(), withTables.size(), -1, denom);
            CHECK(memcmp(l.picture(), ref.data(), ref.size()) == 0, "no tables: another picture than with them");
        }

        // 2) full size for a segment: exactly TurboJPEG's full decoding (as before 1.1.9.4)
        {
            std::vector<uint8_t> full((size_t) W * H * 4), t((size_t) W * H * 4);
            CHECK(live.decodeWhole(jpg.data(), jpg.size(), full.data(), W, H), "decodeWhole failed on a whole frame");
            tjhandle tj = tjInitDecompress();
            tjDecompress2(tj, withTables.data(), (unsigned long) withTables.size(), t.data(), W, 0, H, TJPF_RGBX, 0);
            tjDestroy(tj);
            CHECK(memcmp(full.data(), t.data(), full.size()) == 0, "decodeWhole differs from turbojpeg");
            CHECK(memcmp(live.picture(), ref.data(), ref.size()) == 0, "decodeWhole touched the live picture");
            CHECK(!live.decodeWhole(jpg.data(), jpg.size(), full.data(), W / 2, H), "wrong size taken");
            const std::vector<uint8_t> d = cutOut(jpg, scanStart(jpg) + (jpg.size() - scanStart(jpg)) / 2, 1000);
            CHECK(!live.decodeWhole(d.data(), d.size(), full.data(), W, H), "a damaged frame taken for a segment");
        }

        // 3) a packet lost, the USB layer saying where (packets of 64 to 3072 bytes): the rows
        //    from the frame are exactly the whole frame's, the rest is the picture before.  (After
        //    a small gap the decoder often gets back in step without a complaint: the rows after
        //    the loss would be right but for a few wrong blocks at it: never taken.)
        const size_t s0 = scanStart(jpg);
        CHECK(s0 > 0, "no scan found");
        int partial = 0, whole = 0, failed = 0;
        double fresh = 0;
        static const size_t sizes[] = {64, 200, 1024, 3072};
        for (int k = 0; k < v.trials; k++) {
            MjpegLive l;
            l.decodeLive(jpg.data(), jpg.size(), -1, denom);
            memset((void *) l.picture(), 0x40, (size_t) lw * lh * 4);
            const size_t at = s0 + next() % (jpg.size() - s0 - 2);
            size_t n = sizes[k % 4];
            if (at + n > jpg.size() - 2) n = jpg.size() - 2 - at;
            if (n == 0) continue;
            const std::vector<uint8_t> d = cutOut(jpg, at, n);
            const int rr = l.decodeLive(d.data(), d.size(), (long) at, denom);
            if (rr == MjpegLive::FAILED) { failed++; continue; }
            if (rr == MjpegLive::WHOLE) whole++; else partial++;
            const int f = l.freshRows();
            const int same = rowsEqual(l.picture(), ref.data(), lw, f);
            CHECK(same == f, "wrong rows: %d of %d fresh rows right (%zu bytes lost at %zu)", same, f, n, at);
            bool kept = true;
            for (size_t i = (size_t) f * lw * 4; i < (size_t) lw * lh * 4; i++)
                if (l.picture()[i] != 0x40) { kept = false; break; }
            CHECK(kept, "rows below the fresh ones changed");
            fresh += (double) f / lh;
        }
        printf("   packet lost, known: %d in part, %d whole, %d nothing; mean share of rows %.2f\n",
               partial, whole, failed, partial ? fresh / partial : 0.0);
        CHECK(whole <= 1, "frames missing data came out whole (%d)", whole);   // (a loss after the image's last byte)
        CHECK(partial > v.trials * 9 / 10, "too few frames gave rows (%d)", partial);

        // 4) a packet lost before the frame's first byte (an empty one between frames): whole;
        //    in the middle (it may have had data): the rows before it
        {
            MjpegLive l;
            int rr = l.decodeLive(jpg.data(), jpg.size(), 0, denom);
            CHECK(rr == MjpegLive::WHOLE, "lost before its first byte: %d", rr);
            rr = l.decodeLive(jpg.data(), jpg.size(), (long) (s0 + (jpg.size() - s0) / 2), denom);
            CHECK(rr == MjpegLive::PARTIAL && l.freshRows() > lh / 3 && l.freshRows() < lh * 2 / 3,
                  "lost in the middle: %d, %d rows", rr, l.freshRows());
            CHECK(rowsEqual(l.picture(), ref.data(), lw, lh) == lh, "lost in the middle: wrong rows");
            rr = l.decodeLive(jpg.data(), jpg.size(), (long) jpg.size(), denom);
            CHECK(rr == MjpegLive::WHOLE, "lost after its last byte: %d", rr);
        }

        // 5) a small loss the decoder does not notice (back in step: a few wrong blocks at it,
        //    no complaint), the USB layer does: only the rows before it
        {
            int found = 0;
            for (int k = 0; k < 400 && found < 10; k++) {
                const size_t at = s0 + next() % (jpg.size() - s0 - 4000);
                const std::vector<uint8_t> d = cutOut(jpg, at, 64);
                MjpegLive l;
                l.decodeLive(jpg.data(), jpg.size(), -1, denom);
                if (l.decodeLive(d.data(), d.size(), -1, denom) != MjpegLive::WHOLE) continue;
                if (rowsEqual(l.picture(), ref.data(), lw, lh) == lh) continue;     // (no wrong block)
                found++;
                l.decodeLive(jpg.data(), jpg.size(), -1, denom);
                memset((void *) l.picture(), 0x40, (size_t) lw * lh * 4);
                const int rr = l.decodeLive(d.data(), d.size(), (long) at, denom);
                CHECK(rr != MjpegLive::WHOLE, "a loss the decoder did not notice: whole");
                CHECK(rowsEqual(l.picture(), ref.data(), lw, l.freshRows()) == l.freshRows(),
                      "a loss the decoder did not notice: wrong rows");
            }
            printf("   small losses the decoder did not notice: %d checked\n", found);
            if (v.detailed) CHECK(found > 0, "none found");
        }

        // 6) cut off (no loss known): the rows before the end, exactly
        {
            MjpegLive l;
            l.decodeLive(jpg.data(), jpg.size(), -1, denom);
            memset((void *) l.picture(), 0x40, (size_t) lw * lh * 4);
            const std::vector<uint8_t> c(jpg.begin(), jpg.begin() + (long) (jpg.size() * 3 / 4));
            const int rr = l.decodeLive(c.data(), c.size(), -1, denom);
            CHECK(rr == MjpegLive::PARTIAL, "cut frame: %d", rr);
            CHECK(rowsEqual(l.picture(), ref.data(), lw, l.freshRows()) == l.freshRows(), "cut frame: wrong rows");
            printf("   cut at 3/4 of its bytes: %d of %d rows\n", l.freshRows(), lh);
        }

        // 7) a loss nobody reported.  The decoder noticed it (complained): never a wrong row, the
        //    rows above it only with restart markers.  It did not (back in step after a small
        //    gap): a whole frame with a few wrong blocks, as any decoder (and 1.1.9.3) gives it.
        {
            int part = 0, wrongPart = 0, unnoticed = 0, none = 0;
            for (int k = 0; k < 100; k++) {
                MjpegLive l;
                const size_t at = s0 + next() % (jpg.size() - s0 - 4000);
                const std::vector<uint8_t> d = cutOut(jpg, at, sizes[k % 4]);
                const int rr = l.decodeLive(d.data(), d.size(), -1, denom);
                if (rr == MjpegLive::FAILED) { none++; continue; }
                if (rr == MjpegLive::WHOLE) { unnoticed++; continue; }
                part++;
                if (rowsEqual(l.picture(), ref.data(), lw, l.freshRows()) < l.freshRows()) wrongPart++;
            }
            printf("   loss not reported: %d in part (%d with wrong rows), %d nothing, %d not noticed by the decoder\n",
                   part, wrongPart, none, unnoticed);
            CHECK(wrongPart == 0, "a loss nobody reported put wrong rows on screen (%d frames)", wrongPart);
            if (v.restartRows > 0) {
                // a loss the decoder noticed gives the rows above it (none only in the first rows)
                CHECK(part > 60 && none <= 10, "restart markers: rows above the loss expected (%d, %d nothing)", part, none);
            } else {
                CHECK(part == 0, "no restart markers: a loss nobody reported gives nothing in part (%d)", part);
            }
        }

        // 8) bytes after the image (zeros, or junk with markers in it): whole, for a segment too
        {
            std::vector<uint8_t> z(jpg.begin(), jpg.end() - 2);
            for (int i = 0; i < 37; i++) z.push_back(0x00);
            z.push_back(0xFF);
            z.push_back(JPEG_EOI);
            std::vector<uint8_t> m(jpg.begin(), jpg.end() - 2);
            const uint8_t junk[] = {0xFF, 0xD8, 0xFF, 0xC0, 0x00, 0x03, 0x01, 0xFF, 0xD8};
            m.insert(m.end(), junk, junk + sizeof(junk));
            m.push_back(0xFF);
            m.push_back(JPEG_EOI);
            std::vector<uint8_t> full((size_t) W * H * 4);
            const std::vector<uint8_t> *frames[] = {&z, &m};
            for (const std::vector<uint8_t> *f : frames) {
                MjpegLive l;
                const int rr = l.decodeLive(f->data(), f->size(), -1, denom);
                CHECK(rr == MjpegLive::WHOLE, "bytes after the image: %d", rr);
                CHECK(memcmp(l.picture(), ref.data(), ref.size()) == 0, "bytes after the image: another picture");
                CHECK(l.decodeWhole(f->data(), f->size(), full.data(), W, H), "bytes after the image: refused for a segment");
            }
        }

        // 9) not a JPEG, no start, nothing: nothing taken, the picture as it was
        {
            MjpegLive l;
            l.decodeLive(jpg.data(), jpg.size(), -1, denom);
            const std::vector<uint8_t> junk(5000, 0x55);
            CHECK(l.decodeLive(junk.data(), junk.size(), -1, denom) == MjpegLive::FAILED, "junk taken");
            CHECK(l.decodeLive(jpg.data() + 100, jpg.size() - 100, 0, denom) == MjpegLive::FAILED, "no start taken");
            CHECK(l.decodeLive(jpg.data() + 100, jpg.size() - 100, -1, denom) == MjpegLive::FAILED, "no start taken (no loss known)");
            CHECK(l.decodeLive(NULL, 0, -1, denom) == MjpegLive::FAILED, "nothing taken");
            CHECK(memcmp(l.picture(), ref.data(), ref.size()) == 0, "a frame not taken changed the picture");
        }

        // 10) a new size: not ready (black rows) until a whole frame came
        {
            MjpegLive l;
            const std::vector<uint8_t> c(jpg.begin(), jpg.begin() + (long) (jpg.size() / 2));
            int rr = l.decodeLive(c.data(), c.size(), -1, denom);
            CHECK(rr == MjpegLive::PARTIAL && !l.pictureReady(), "half a frame first: %d ready %d", rr, l.pictureReady());
            rr = l.decodeLive(jpg.data(), jpg.size(), -1, denom);
            CHECK(rr == MjpegLive::WHOLE && l.pictureReady(), "then a whole one: %d ready %d", rr, l.pictureReady());
        }

        // 11) time: the live picture against TurboJPEG at full size (1.1.9.3)
        {
            const int N = 20;
            std::vector<uint8_t> full((size_t) W * H * 4);
            const auto t0 = std::chrono::steady_clock::now();
            for (int i = 0; i < N; i++) live.decodeLive(jpg.data(), jpg.size(), -1, denom);
            const auto t1 = std::chrono::steady_clock::now();
            tjhandle tj = tjInitDecompress();
            for (int i = 0; i < N; i++)
                tjDecompress2(tj, withTables.data(), (unsigned long) withTables.size(), full.data(), W, 0, H, TJPF_RGBX, 0);
            const auto t2 = std::chrono::steady_clock::now();
            tjDestroy(tj);
            printf("   live picture %.1f ms a frame, full size (as 1.1.9.3) %.1f ms (this computer, no SIMD)\n",
                   std::chrono::duration<double, std::milli>(t1 - t0).count() / N,
                   std::chrono::duration<double, std::milli>(t2 - t1).count() / N);
        }
    }
    printf(fails ? "\n%d FAILED\n" : "\nMjpegLive: all passed\n", fails);
    return fails ? 1 : 0;
}
