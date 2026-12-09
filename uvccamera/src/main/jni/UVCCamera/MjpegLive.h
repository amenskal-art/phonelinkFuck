/*
 * IQScanner Link 1.1.9.4: the scanner's MJPEG frames made into the live picture.
 *
 * Up to 1.1.9.3 every frame was decoded at full size with TurboJPEG, and a frame was thrown
 * away whole when the decoder found anything wrong in it (TurboJPEG fails on a warning).  A
 * frame that lost a USB packet on its way was mostly such a frame (else, after a small loss,
 * it showed a few wrong blocks), and the bigger the frame (a detailed scene: a carpet, a
 * marble floor) the more packets it needs and the likelier one of them is lost: on a phone
 * whose USB loses a packet now and then, the picture froze for seconds in front of detailed
 * things and moved on plain walls.
 *
 * Here a frame is decoded straight at the size the live picture needs (1/2, 1/4 or 1/8 in the
 * JPEG decoder itself, with TurboJPEG's settings: its picture at that size; a quarter of the
 * pixels to copy and hand on at 1080p), into a picture kept from frame to frame.  A frame
 * that lost data on its way gives the rows decoded from the bytes before the loss (the USB
 * layer says where it was, uvc_frame_t.damage_at); the rows below keep what the frames before
 * showed.  So every frame moves the picture on, and a whole frame renews all of it.  The full
 * size is decoded only for a segment, and only from a frame that came whole.
 *
 * Plain C++ and libjpeg (checked on a computer: jni/tests/mjpeg_live_test.cpp, run_tests.sh).
 */

#ifndef MJPEG_LIVE_H_
#define MJPEG_LIVE_H_

#include <stddef.h>
#include <stdint.h>
#include <setjmp.h>
#include <stdio.h>

#include "jpeglib.h"

class MjpegLive {
public:
    /** decodeLive's results */
    enum {
        FAILED = -1,    // nothing of this frame (the picture as it was)
        WHOLE = 0,      // every row from this frame
        PARTIAL = 1     // the rows from the top up to freshRows() from this frame, the rest from before
    };

    MjpegLive();
    ~MjpegLive();

    /**
     * One frame (MJPEG bytes) into the picture at 1/denom of its size (denom 1, 2, 4 or 8).
     * damageAt: byte offset in jpeg of the first data lost on its way, -1 when nothing is
     * known lost.  A frame known damaged gives the rows decoded from the bytes before the loss
     * (decoding without a complaint is no sign of a whole frame: after a small gap the decoder
     * gets back in step without one); 0: lost before its first byte (an empty packet between
     * frames: the frame is whole, or it has no start and gives nothing).
     */
    int decodeLive(const uint8_t *jpeg, size_t size, long damageAt, int denom);

    /**
     * The frame at full size into dst (RGBX, width x height, rows of width * 4 bytes): true
     * only when it is exactly that size and every row came out without a complaint (for a
     * segment: never a damaged picture).  The live picture is not touched.
     */
    bool decodeWhole(const uint8_t *jpeg, size_t size, uint8_t *dst, int width, int height);

    /** The live picture: RGBX (X = 255), width() x height(), rows of width() * 4 bytes. */
    const uint8_t *picture() const { return mPicture; }
    int width() const { return mWidth; }
    int height() const { return mHeight; }
    /** Rows from the top that the last decodeLive took from its frame. */
    int freshRows() const { return mFresh; }
    /** Every row of the picture has come from a frame since its size was set (else black rows). */
    bool pictureReady() const { return mFilled >= mHeight && mHeight > 0; }

    /** The output size of decodeLive at 1/denom for a frame of w x h (the JPEG decoder's rounding). */
    static int scaled(int size, int denom) { return (size + denom - 1) / denom; }

private:
    struct Error {
        struct jpeg_error_mgr pub;
        jmp_buf jump;
        int warnings;       // complaints so far (warnings: libjpeg goes on)
    };
    struct Source {
        struct jpeg_source_mgr pub;
        const JOCTET *data;
        size_t size;
        int ended;          // read past the end (an end marker was made up)
    };

    struct jpeg_decompress_struct mInfo;
    Error mErr;
    Source mSrc;
    bool mCreated;

    uint8_t *mPicture;      // the live picture
    uint8_t *mScratch;      // one frame's rows before they are taken into the picture
    int mWidth, mHeight;
    int mFresh;
    int mFilled;            // rows filled since the size was set (from the top)
    // for each piece of rows decoded (an MCU row of the JPEG): the row after it, the bytes of
    // the frame used by then, and the complaints by then.  Kept in the object, not on the
    // stack: a fatal error jumps out of the decoding (setjmp/longjmp).
    int *mPieceEnd;
    size_t *mPieceUsed;
    int *mPieceWarn;
    int mPieceCap;
    int mPieceCount;
    int mRowsDone;
    bool mFatal;
    int mRestartRows;       // MCU rows between restart markers (0: none)
    int mDenom;             // decodeLive's reduction (a member: kept over the decoder's longjmp)

    static void onErrorExit(j_common_ptr cinfo);
    static void onEmitMessage(j_common_ptr cinfo, int level);
    static void onOutputMessage(j_common_ptr cinfo);
    static void srcInit(j_decompress_ptr cinfo);
    static boolean srcFill(j_decompress_ptr cinfo);
    static void srcSkip(j_decompress_ptr cinfo, long n);
    static void srcTerm(j_decompress_ptr cinfo);

    void setSource(const uint8_t *jpeg, size_t size);
    size_t used() const;
    bool setSize(int w, int h);
    bool pieces(int n);
    void readRows(uint8_t *dst, size_t stride);
    static long endMarkerAt(const uint8_t *data, size_t size);

    MjpegLive(const MjpegLive &);               // (not copied)
    MjpegLive &operator=(const MjpegLive &);
};

#endif // MJPEG_LIVE_H_
