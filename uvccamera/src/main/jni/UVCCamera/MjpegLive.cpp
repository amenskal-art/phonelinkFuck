/*
 * IQScanner Link 1.1.9.4: the scanner's MJPEG frames made into the live picture (MjpegLive.h).
 */

#include "MjpegLive.h"

#include <stdlib.h>
#include <string.h>

#include "jerror.h"

namespace {
    const JOCTET kEndMarker[2] = {0xFF, JPEG_EOI};
    const int kMaxRowsPerRead = 32;
}

MjpegLive::MjpegLive()
        : mCreated(false),
          mPicture(NULL),
          mScratch(NULL),
          mWidth(0),
          mHeight(0),
          mFresh(0),
          mFilled(0),
          mPieceEnd(NULL),
          mPieceUsed(NULL),
          mPieceWarn(NULL),
          mPieceCap(0),
          mPieceCount(0),
          mRowsDone(0),
          mFatal(false),
          mRestartRows(0),
          mDenom(1) {
    memset(&mInfo, 0, sizeof(mInfo));
    memset(&mErr, 0, sizeof(mErr));
    memset(&mSrc, 0, sizeof(mSrc));
    mInfo.err = jpeg_std_error(&mErr.pub);
    mErr.pub.error_exit = onErrorExit;
    mErr.pub.emit_message = onEmitMessage;
    mErr.pub.output_message = onOutputMessage;
    if (setjmp(mErr.jump) == 0) {
        jpeg_create_decompress(&mInfo);
        mCreated = true;
    }
    mSrc.pub.init_source = srcInit;
    mSrc.pub.fill_input_buffer = srcFill;
    mSrc.pub.skip_input_data = srcSkip;
    mSrc.pub.resync_to_restart = jpeg_resync_to_restart;
    mSrc.pub.term_source = srcTerm;
    if (mCreated) mInfo.src = &mSrc.pub;
}

MjpegLive::~MjpegLive() {
    if (mCreated) jpeg_destroy_decompress(&mInfo);
    free(mPicture);
    free(mScratch);
    free(mPieceEnd);
    free(mPieceUsed);
    free(mPieceWarn);
}

// ---------------------------------------------------------------- libjpeg's hooks

void MjpegLive::onErrorExit(j_common_ptr cinfo) {
    longjmp(((Error *) cinfo->err)->jump, 1);
}

void MjpegLive::onEmitMessage(j_common_ptr cinfo, int level) {
    // -1: a warning (corrupt data: libjpeg goes on, guessing); higher levels are traces
    if (level < 0) ((Error *) cinfo->err)->warnings++;
}

void MjpegLive::onOutputMessage(j_common_ptr) {
}

void MjpegLive::srcInit(j_decompress_ptr) {
}

/** Past the frame's end: an end marker is made up (libjpeg then fills the rest, complaining). */
boolean MjpegLive::srcFill(j_decompress_ptr cinfo) {
    Source *src = (Source *) cinfo->src;
    WARNMS(cinfo, JWRN_JPEG_EOF);
    src->ended = 1;
    src->pub.next_input_byte = kEndMarker;
    src->pub.bytes_in_buffer = 2;
    return TRUE;
}

void MjpegLive::srcSkip(j_decompress_ptr cinfo, long n) {
    Source *src = (Source *) cinfo->src;
    if (n <= 0) return;
    if ((size_t) n > src->pub.bytes_in_buffer) {
        srcFill(cinfo);          // (a marker running past the end)
        return;
    }
    src->pub.next_input_byte += (size_t) n;
    src->pub.bytes_in_buffer -= (size_t) n;
}

void MjpegLive::srcTerm(j_decompress_ptr) {
}

void MjpegLive::setSource(const uint8_t *jpeg, size_t size) {
    mSrc.data = (const JOCTET *) jpeg;
    mSrc.size = size;
    mSrc.ended = 0;
    mSrc.pub.next_input_byte = (const JOCTET *) jpeg;
    mSrc.pub.bytes_in_buffer = size;
}

/** Where the end marker (EOI) is among the frame's last bytes (-1: none: the frame was cut short). */
long MjpegLive::endMarkerAt(const uint8_t *data, size_t size) {
    const size_t from = size > 1024 ? size - 1024 : 0;
    for (size_t i = size; i >= from + 2; i--) {
        if (data[i - 2] == 0xFF && data[i - 1] == JPEG_EOI) return (long) (i - 2);
    }
    return -1;
}

/** The frame's bytes the decoder has taken so far (past the end: more than all of them). */
size_t MjpegLive::used() const {
    if (mSrc.ended) return mSrc.size + 1;
    return (size_t) (mSrc.pub.next_input_byte - mSrc.data);
}

// ---------------------------------------------------------------- buffers

bool MjpegLive::pieces(int n) {
    if (n <= mPieceCap) return true;
    int *e = (int *) realloc(mPieceEnd, sizeof(int) * (size_t) n);
    if (e) mPieceEnd = e;
    size_t *u = (size_t *) realloc(mPieceUsed, sizeof(size_t) * (size_t) n);
    if (u) mPieceUsed = u;
    int *w = (int *) realloc(mPieceWarn, sizeof(int) * (size_t) n);
    if (w) mPieceWarn = w;
    if (!e || !u || !w) return false;
    mPieceCap = n;
    return true;
}

/** The live picture's size: a new size starts black, and is not ready until every row came. */
bool MjpegLive::setSize(int w, int h) {
    if (w <= 0 || h <= 0 || w > 16384 || h > 16384) return false;
    if (w == mWidth && h == mHeight && mPicture && mScratch) return true;
    const size_t bytes = (size_t) w * (size_t) h * 4;
    uint8_t *p = (uint8_t *) malloc(bytes);
    uint8_t *s = (uint8_t *) malloc(bytes);
    if (!p || !s || !pieces(h + 1)) {
        free(p);
        free(s);
        return false;
    }
    for (size_t i = 0; i < bytes; i += 4) {     // black, opaque
        p[i] = 0;
        p[i + 1] = 0;
        p[i + 2] = 0;
        p[i + 3] = 0xFF;
    }
    free(mPicture);
    free(mScratch);
    mPicture = p;
    mScratch = s;
    mWidth = w;
    mHeight = h;
    mFilled = 0;
    return true;
}

/**
 * The rows of the started decompression into dst, one piece (an MCU row of the JPEG) per
 * call, noting after each piece the row reached, the bytes used and the complaints.
 * (Called inside the setjmp of its caller: a fatal error jumps there.)
 */
void MjpegLive::readRows(uint8_t *dst, size_t stride) {
    JSAMPROW rows[kMaxRowsPerRead];
    // the output rows of one MCU row of the JPEG (the decoder decodes one at a time; a call
    // may give only one row of it)
#if JPEG_LIB_VERSION >= 70
    int perPiece = mInfo.max_v_samp_factor * mInfo.min_DCT_v_scaled_size;
#else
    int perPiece = mInfo.max_v_samp_factor * mInfo.min_DCT_scaled_size;
#endif
    if (perPiece < 1) perPiece = 1;
    while (mInfo.output_scanline < mInfo.output_height) {
        int n = (int) (mInfo.output_height - mInfo.output_scanline);
        if (n > kMaxRowsPerRead) n = kMaxRowsPerRead;
        for (int i = 0; i < n; i++) rows[i] = dst + (size_t) (mInfo.output_scanline + i) * stride;
        const JDIMENSION got = jpeg_read_scanlines(&mInfo, rows, (JDIMENSION) n);
        if (got == 0) break;                    // (a memory source never suspends)
        mRowsDone = (int) mInfo.output_scanline;
        const bool pieceDone = mRowsDone % perPiece == 0 || mInfo.output_scanline >= mInfo.output_height;
        if (pieceDone && mPieceCount < mPieceCap) {
            mPieceEnd[mPieceCount] = mRowsDone;
            mPieceUsed[mPieceCount] = used();
            mPieceWarn[mPieceCount] = mErr.warnings;
            mPieceCount++;
        }
    }
}

// ---------------------------------------------------------------- the live picture

int MjpegLive::decodeLive(const uint8_t *jpeg, size_t size, long damageAt, int denom) {
    mFresh = 0;
    if (!mCreated || !jpeg || size < 4) return FAILED;
    mDenom = (denom == 2 || denom == 4 || denom == 8) ? denom : 1;
    setSource(jpeg, size);
    mErr.warnings = 0;
    mRowsDone = 0;
    mPieceCount = 0;
    mFatal = false;
    mRestartRows = 0;
    if (setjmp(mErr.jump) == 0) {
        jpeg_read_header(&mInfo, TRUE);
        mInfo.scale_num = 1;
        mInfo.scale_denom = (unsigned int) mDenom;
        mInfo.out_color_space = JCS_EXT_RGBX;
        // as TurboJPEG decoded the frames up to 1.1.9.3 (the same picture, at the size wanted)
        mInfo.dct_method = JDCT_ISLOW;
        mInfo.do_fancy_upsampling = TRUE;
        jpeg_calc_output_dimensions(&mInfo);
        if (!setSize((int) mInfo.output_width, (int) mInfo.output_height)) {
            jpeg_abort_decompress(&mInfo);
            return FAILED;
        }
        jpeg_start_decompress(&mInfo);
        // restart markers: how many MCU rows (pieces) apart
        if (mInfo.restart_interval > 0 && mInfo.MCUs_per_row > 0)
            mRestartRows = (int) ((mInfo.restart_interval + mInfo.MCUs_per_row - 1) / mInfo.MCUs_per_row);
        readRows(mScratch, (size_t) mWidth * 4);
        // done with this frame: what follows its last row (an end marker, padding, junk) is no
        // part of the picture (not read: jpeg_finish_decompress would, and could fail on junk)
        jpeg_abort_decompress(&mInfo);
    } else {
        // a fatal error (not a JPEG, a table missing, ...): the rows before it are kept as
        // rows before a complaint
        jpeg_abort_decompress(&mInfo);
        mFatal = true;
    }
    if (mWidth <= 0 || mHeight <= 0 || mRowsDone <= 0) return FAILED;

    // How many rows from the top can be trusted.  Data missing in the middle of a frame puts
    // the decoder out of step: it decodes the bytes after the gap into wrong blocks, and comes
    // back in step after a while, often without a complaint (a small gap: a few wrong blocks
    // in an image it takes for whole), or notices only when the data runs out at the end (a
    // big gap).  So where the USB layer saw the loss, nothing after it is taken, complaint or
    // not.  Where nobody saw a loss, a complaint says there was one, somewhere: only restart
    // markers (or the frame's end missing) tell where.
    const bool complained = mFatal || mErr.warnings > 0 || mRowsDone < mHeight;
    int clean = 0;                              // the pieces decoded before any complaint
    while (clean < mPieceCount && mPieceWarn[clean] == 0) clean++;
    int cut = 0;
    if (damageAt > 0) {
        // the loss known: the rows decoded from the bytes before it (all of them when it came
        // after the image's last byte)
        for (int i = 0; i < clean; i++) {
            if (mPieceUsed[i] > (size_t) damageAt) break;
            cut = mPieceEnd[i];
        }
    } else if (!complained) {
        // nothing known lost, or lost before the frame's first byte (an empty packet between
        // frames: had it been the frame's first packet, the frame would have no start): whole
        cut = mHeight;
    } else if (damageAt == 0) {
        cut = 0;                                // (its start lost)
    } else if (endMarkerAt(mSrc.data, mSrc.size) < 0) {
        // no loss known, and the frame has no end: it was cut short (the bytes it has are
        // whole): the rows before it ran out
        cut = clean > 0 ? mPieceEnd[clean - 1] : 0;
    } else if (mRestartRows > 0) {
        // no loss known, a frame with a gap somewhere, and restart markers: the decoder
        // complained by the marker after the gap: the rows before that marker's run
        const int back = clean - 1 - mRestartRows;
        cut = back >= 0 ? mPieceEnd[back] : 0;
    } else {
        cut = 0;                                // a gap nobody saw, somewhere: nothing of it is sure
    }
    if (cut > mHeight) cut = mHeight;
    if (cut <= 0) return FAILED;

    if (cut == mHeight) {
        uint8_t *t = mPicture;                  // the whole frame becomes the picture
        mPicture = mScratch;
        mScratch = t;
    } else {
        memcpy(mPicture, mScratch, (size_t) cut * (size_t) mWidth * 4);
    }
    mFresh = cut;
    if (cut > mFilled) mFilled = cut;
    return cut == mHeight ? WHOLE : PARTIAL;
}

// ---------------------------------------------------------------- a whole frame at full size

bool MjpegLive::decodeWhole(const uint8_t *jpeg, size_t size, uint8_t *dst, int width, int height) {
    if (!mCreated || !jpeg || size < 4 || !dst || width <= 0 || height <= 0) return false;
    if (!pieces(height + 1)) return false;
    setSource(jpeg, size);
    mErr.warnings = 0;
    mRowsDone = 0;
    mPieceCount = 0;
    bool ok = false;
    if (setjmp(mErr.jump) == 0) {
        jpeg_read_header(&mInfo, TRUE);
        mInfo.scale_num = 1;
        mInfo.scale_denom = 1;
        mInfo.out_color_space = JCS_EXT_RGBX;
        mInfo.dct_method = JDCT_ISLOW;          // (a segment: as TurboJPEG decoded them before)
        mInfo.do_fancy_upsampling = TRUE;
        jpeg_calc_output_dimensions(&mInfo);
        if ((int) mInfo.output_width != width || (int) mInfo.output_height != height) {
            jpeg_abort_decompress(&mInfo);
            return false;
        }
        jpeg_start_decompress(&mInfo);
        readRows(dst, (size_t) width * 4);
        ok = mRowsDone >= height && mErr.warnings == 0;
        jpeg_abort_decompress(&mInfo);          // (what follows the last row: as decodeLive)
    } else {
        jpeg_abort_decompress(&mInfo);          // a fatal error: no frame for a segment
        ok = false;
    }
    return ok;
}
