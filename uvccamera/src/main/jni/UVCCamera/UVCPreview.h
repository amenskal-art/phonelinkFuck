/*
 * UVCCamera
 * library and sample to access to UVC web camera on non-rooted Android device
 *
 * Copyright (c) 2014-2017 saki t_saki@serenegiant.com
 *
 * File name: UVCPreview.h
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 * All files in the folder are under this Apache License, Version 2.0.
 * Files in the jni/libjpeg, jni/libusb, jin/libuvc, jni/rapidjson folder may have a different license, see the respective files.
*/

#ifndef UVCPREVIEW_H_
#define UVCPREVIEW_H_

#include "libUVCCamera.h"
#include <pthread.h>
#include <android/native_window.h>
#include "objectarray.h"
#include "ConvertHelper.h"
#include "MjpegLive.h"

#pragma interface

#define DEFAULT_PREVIEW_WIDTH 640
#define DEFAULT_PREVIEW_HEIGHT 480
#define DEFAULT_PREVIEW_FORMAT_TYPE 0x06 //UVC_VS_FORMAT_MJPEG
#define DEFAULT_PREVIEW_FRAME_TYPE 0x07 //UVC_VS_FRAME_MJPEG
#define DEFAULT_PREVIEW_FPS 30

typedef int (*convFunc_t)(uvc_frame_t *in, uvc_frame_t *out);

#define PIXEL_FORMAT_RAW 0        // same as PIXEL_FORMAT_YUV
#define PIXEL_FORMAT_YUV 1
#define PIXEL_FORMAT_NV12 2        // one format of YUV420SemiPlanar
#define PIXEL_FORMAT_NV21 3        // one format of YUV420SemiPlanar
#define PIXEL_FORMAT_RGB 4
#define PIXEL_FORMAT_RGB565 5
#define PIXEL_FORMAT_RGBX 6
#define PIXEL_FORMAT_BGR 7


// for callback to Java object
typedef struct {
    jmethodID onFrame;
} Fields_iframecallback;

/*
 * IQScanner Link 1.1.9.4: what goes with each RGBX frame to the app: little-endian ints at
 * the end of the ByteBuffer, after the pixels.  ScannerSource.kt reads them (FrameInfo).
 *   [0] IQS_INFO_MAGIC  [1] version  [2] width  [3] height  [4] flags  [5] rows from this
 *   frame (from the top)  [6] decoding time (us)  [7] frames put together from the USB data
 *   [8] ... that lost data on their way  [9] USB packets lost  [10] frames shown with rows
 *   from before  [11] frames of which nothing could be used  [12] frames not decoded (a
 *   newer one was waiting)  [13] the decoding thread's id  [14..15] 0
 * The counts are since the stream started.
 */
#define IQS_INFO_MAGIC 0x4C535149       // "IQSL"
#define IQS_INFO_VERSION 1
#define IQS_INFO_INTS 16
#define IQS_INFO_BYTES (IQS_INFO_INTS * 4)
#define IQS_INFO_FULL 1                 // the scanner's full frame (asked for, for a segment)
#define IQS_INFO_PARTIAL 2              // the rows below the fresh ones are from frames before
#define IQS_INFO_WHOLE 4                // every row from this frame

class UVCPreview {
private:
    uvc_device_handle_t *mDeviceHandle;
    ANativeWindow *mPreviewWindow;
    volatile bool mIsRunning;

    // request format
    int requestWidth, requestHeight, requestFormatType;
    int requestFps;

    // actual format
    int frameWidth, frameHeight;
    int frameFormatType;
    size_t frameBytes;

    pthread_t preview_thread;
    pthread_mutex_t preview_mutex;
    pthread_cond_t preview_sync;
    ObjectArray<uvc_frame_t *> previewFrames;
    int previewFormat;
    size_t previewBytes;
//
    volatile bool mIsCapturing;
    ANativeWindow *mCaptureWindow;
    pthread_t capture_thread;
    pthread_mutex_t capture_mutex;
    pthread_cond_t capture_sync;
    uvc_frame_t *captureQueu;            // keep latest frame
    jobject mFrameCallbackObj;
    convFunc_t mFrameCallbackFunc;
    Fields_iframecallback iframecallback_fields;
    int mPixelFormat;
    size_t callbackPixelBytes;
// IQScanner Link 1.1.9.4: the MJPEG frames into the live picture (only on the preview thread)
    MjpegLive *mLive;
    // counts since the stream started (they go to the app with each frame)
    volatile uint32_t mFramesIn;
    volatile uint32_t mFramesDamaged;
    volatile uint32_t mPacketsLost;
    volatile uint32_t mFramesPartial;
    volatile uint32_t mFramesFailed;
    volatile uint32_t mFramesSkipped;
    volatile int mDecoderTid;

    void handleMjpeg(uvc_frame_t *in);

    void putInfo(uvc_frame_t *frame, int width, int height, int flags, int freshRows, int micros);

    static bool isFullFrame(uvc_frame_t *frame);
// improve performance by reducing memory allocation
    pthread_mutex_t pool_mutex;
    ObjectArray<uvc_frame_t *> mFramePool;

    uvc_frame_t *get_frame(size_t data_bytes);

    void recycle_frame(uvc_frame_t *frame);

    void init_pool(size_t data_bytes);

    void clear_pool();

//
    void clearDisplay();

    static void uvc_preview_frame_callback(uvc_frame_t *frame, void *vptr_args);

    void addPreviewFrame(uvc_frame_t *frame);

    uvc_frame_t *waitPreviewFrame();

    void clearPreviewFrame();

    static void *preview_thread_func(void *vptr_args);

    int prepare_preview(uvc_stream_ctrl_t *ctrl);

    void do_preview(uvc_stream_ctrl_t *ctrl);

    void draw_preview_one(uvc_frame_t *frame, ANativeWindow **window);

//
    bool addCaptureFrame(uvc_frame_t *frame);

    uvc_frame_t *waitCaptureFrame();

    void clearCaptureFrame();

    static void *capture_thread_func(void *vptr_args);

    void do_capture(JNIEnv *env);

    void do_capture_surface(JNIEnv *env);

    void do_capture_idle_loop(JNIEnv *env);

    void do_capture_callback(JNIEnv *env, uvc_frame_t *frame);

    void callbackPixelFormatChanged();

public:
    UVCPreview(uvc_device_handle_t *devh);

    ~UVCPreview();

    inline const bool isRunning() const;

    int setPreviewSize(int width, int height, int frameType, int fps);

    int setPreviewDisplay(ANativeWindow *preview_window);

    int setFrameCallback(JNIEnv *env, jobject frame_callback_obj, int pixel_format);

    int startPreview();

    int stopPreview();

    /** IQScanner Link 1.1.9.4: the next frame that comes whole goes to the app at full size (a segment). */
    static void requestFullFrame();

    inline const bool isCapturing() const;

    int setCaptureDisplay(ANativeWindow *capture_window);
};

#endif /* UVCPREVIEW_H_ */
