/*
 * UVCCamera
 * library and sample to access to UVC web camera on non-rooted Android device
 *
 * Copyright (c) 2014-2017 saki t_saki@serenegiant.com
 *
 * File name: UVCPreview.cpp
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

#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <linux/time.h>
#include <unistd.h>
#include <sys/resource.h>

#ifndef LOG_NDEBUG
#define  LOCAL_DEBUG 1
#endif

#include "utilbase.h"
#include "UVCPreview.h"
#include "libuvc_internal.h"

#define MAX_FRAME 4
// RGBA_8888/RGBX_8888:4
// RGB_565:2
#define PREVIEW_PIXEL_BYTES 4
#define FRAME_POOL_SZ MAX_FRAME + 2

/* IQScanner Link 1.1.9.4: the live picture is at most this wide (ScannerSource: Pixels.LIVE_MAX_W) */
#define LIVE_MAX_WIDTH 1280

/* IQScanner Link 1.1.9.4: a full-size frame is wanted (a segment): set from Java, taken by the
 * preview thread once a frame came whole.  (One scanner at a time in the app.) */
static volatile int sWantFullFrame = 0;

static inline int64_t monotonic_us() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000000 + ts.tv_nsec / 1000;
}

/* The JPEG decoder's own reduction (1/2, 1/4, 1/8) bringing a frame w wide to the live width. */
static int live_denom(int w) {
    int d = 1;
    while (d < 8 && w / d > LIVE_MAX_WIDTH) d *= 2;
    return d;
}

UVCPreview::UVCPreview(uvc_device_handle_t *devh)
        : mPreviewWindow(NULL),
          mCaptureWindow(NULL),
          mDeviceHandle(devh),
          requestWidth(DEFAULT_PREVIEW_WIDTH),
          requestHeight(DEFAULT_PREVIEW_HEIGHT),
          requestFormatType(DEFAULT_PREVIEW_FORMAT_TYPE),
          requestFps(DEFAULT_PREVIEW_FPS),
          frameWidth(DEFAULT_PREVIEW_WIDTH),
          frameHeight(DEFAULT_PREVIEW_HEIGHT),
          frameBytes(DEFAULT_PREVIEW_WIDTH * DEFAULT_PREVIEW_HEIGHT * 2),    // YUYV
          frameFormatType(DEFAULT_PREVIEW_FRAME_TYPE),
          previewBytes(DEFAULT_PREVIEW_WIDTH * DEFAULT_PREVIEW_HEIGHT * PREVIEW_PIXEL_BYTES),
          previewFormat(WINDOW_FORMAT_RGBA_8888),
          mIsRunning(false),
          mIsCapturing(false),
          captureQueu(NULL),
          mFrameCallbackObj(NULL),
          mFrameCallbackFunc(NULL),
          callbackPixelBytes(2),
          preview_thread(0),
          capture_thread(0),
          mLive(NULL),
          mFramesIn(0),
          mFramesDamaged(0),
          mPacketsLost(0),
          mFramesPartial(0),
          mFramesFailed(0),
          mFramesSkipped(0),
          mDecoderTid(0) {

    ENTER();
    pthread_cond_init(&preview_sync, NULL);
    pthread_mutex_init(&preview_mutex, NULL);
//
    pthread_cond_init(&capture_sync, NULL);
    pthread_mutex_init(&capture_mutex, NULL);
//	
    pthread_mutex_init(&pool_mutex, NULL);
    EXIT();
}

UVCPreview::~UVCPreview() {

    ENTER();
    if (mPreviewWindow)
        ANativeWindow_release(mPreviewWindow);
    mPreviewWindow = NULL;
    if (mCaptureWindow)
        ANativeWindow_release(mCaptureWindow);
    mCaptureWindow = NULL;
    mFrameCallbackObj = NULL;
    iframecallback_fields.onFrame = NULL;
    clearPreviewFrame();
    clearCaptureFrame();
    clear_pool();
    if (mLive) {
        delete mLive;
        mLive = NULL;
    }
    pthread_mutex_destroy(&preview_mutex);
    pthread_cond_destroy(&preview_sync);
    pthread_mutex_destroy(&capture_mutex);
    pthread_cond_destroy(&capture_sync);
    pthread_mutex_destroy(&pool_mutex);
    EXIT();
}

/**
 * get uvc_frame_t from frame pool
 * if pool is empty, create new frame
 * this function does not confirm the frame size
 * and you may need to confirm the size
 */
uvc_frame_t *UVCPreview::get_frame(size_t data_bytes) {
    uvc_frame_t *frame = NULL;
    pthread_mutex_lock(&pool_mutex);
    {
        if (!mFramePool.isEmpty()) {
            frame = mFramePool.last();
        }
    }
    pthread_mutex_unlock(&pool_mutex);
    if UNLIKELY(!frame) {
        LOGI("allocate new frame");
        frame = uvc_allocate_frame(data_bytes);
    } else {
        uvc_ensure_frame_size(frame, data_bytes);
    }
    return frame;
}

void UVCPreview::recycle_frame(uvc_frame_t *frame) {
    pthread_mutex_lock(&pool_mutex);
    if (LIKELY(mFramePool.size() < FRAME_POOL_SZ)) {
        mFramePool.put(frame);
        frame = NULL;
    }
    pthread_mutex_unlock(&pool_mutex);
    if (UNLIKELY(frame)) {
        uvc_free_frame(frame);
    }
}


void UVCPreview::init_pool(size_t data_bytes) {
    ENTER();

    clear_pool();
    pthread_mutex_lock(&pool_mutex);
    {
        for (int i = 0; i < FRAME_POOL_SZ; i++) {
            mFramePool.put(uvc_allocate_frame(data_bytes));
        }
    }
    pthread_mutex_unlock(&pool_mutex);

    EXIT();
}

void UVCPreview::clear_pool() {
    ENTER();

    pthread_mutex_lock(&pool_mutex);
    {
        const int n = mFramePool.size();
        for (int i = 0; i < n; i++) {
            uvc_free_frame(mFramePool[i]);
        }
        mFramePool.clear();
    }
    pthread_mutex_unlock(&pool_mutex);
    EXIT();
}

inline const bool UVCPreview::isRunning() const { return mIsRunning; }

static uvc_frame_format getFrameFormatByType(int frameType) {
    enum uvc_frame_format frame_format;

    switch (frameType) {
        case UVC_VS_FRAME_UNCOMPRESSED:
            frame_format = UVC_FRAME_FORMAT_UNCOMPRESSED;
            break;
        case UVC_VS_FRAME_MJPEG:
            frame_format = UVC_FRAME_FORMAT_MJPEG;
            break;
        case UVC_VS_FRAME_FRAME_BASED:
            frame_format = UVC_FRAME_FORMAT_H264;
            break;
        default:
            frame_format = UVC_FRAME_FORMAT_YUYV;
            break;
    }

    return frame_format;
}

int UVCPreview::setPreviewSize(int width, int height, int frameType, int fps) {
    ENTER();

    int result = 0;

    enum uvc_frame_format frame_format = getFrameFormatByType(frameType);

    requestWidth = width;
    requestHeight = height;
    requestFps = fps;
    requestFormatType = frameType;

    uvc_stream_ctrl_t ctrl;
    result = uvc_get_stream_ctrl_format_size(
            mDeviceHandle, &ctrl,
            frame_format,
            width, height, fps);

#if LOCAL_DEBUG
    uvc_print_stream_ctrl(&ctrl, stderr);
#endif

    RETURN(result, int);
}

int UVCPreview::setPreviewDisplay(ANativeWindow *preview_window) {
    ENTER();
    pthread_mutex_lock(&preview_mutex);
    {
        if (mPreviewWindow != preview_window) {
            if (mPreviewWindow)
                ANativeWindow_release(mPreviewWindow);
            mPreviewWindow = preview_window;
            if (LIKELY(mPreviewWindow)) {
                ANativeWindow_setBuffersGeometry(mPreviewWindow,
                                                 frameWidth, frameHeight, previewFormat);
            }
        }
    }
    pthread_mutex_unlock(&preview_mutex);
    RETURN(0, int);
}

int UVCPreview::setFrameCallback(JNIEnv *env, jobject frame_callback_obj, int pixel_format) {

    ENTER();
    pthread_mutex_lock(&capture_mutex);
    {
        if (isRunning() && isCapturing()) {
            mIsCapturing = false;
            if (mFrameCallbackObj) {
                pthread_cond_signal(&capture_sync);
                pthread_cond_wait(&capture_sync, &capture_mutex);    // wait finishing capturing
            }
        }
        if (!env->IsSameObject(mFrameCallbackObj, frame_callback_obj)) {
            iframecallback_fields.onFrame = NULL;
            if (mFrameCallbackObj) {
                env->DeleteGlobalRef(mFrameCallbackObj);
            }
            mFrameCallbackObj = frame_callback_obj;
            if (frame_callback_obj) {
                // get method IDs of Java object for callback
                jclass clazz = env->GetObjectClass(frame_callback_obj);
                if (LIKELY(clazz)) {
                    iframecallback_fields.onFrame = env->GetMethodID(clazz,
                                                                     "onFrame",
                                                                     "(Ljava/nio/ByteBuffer;)V");
                } else {
                    LOGW("failed to get object class");
                }
                env->ExceptionClear();
                if (!iframecallback_fields.onFrame) {
                    LOGE("Can't find IFrameCallback#onFrame");
                    env->DeleteGlobalRef(frame_callback_obj);
                    mFrameCallbackObj = frame_callback_obj = NULL;
                }
            }
        }
        if (frame_callback_obj) {
            mPixelFormat = pixel_format;
            callbackPixelFormatChanged();
        }
    }
    pthread_mutex_unlock(&capture_mutex);
    RETURN(0, int);
}

void UVCPreview::callbackPixelFormatChanged() {
    mFrameCallbackFunc = NULL;
    const size_t sz = requestWidth * requestHeight;
    switch (mPixelFormat) {
        case PIXEL_FORMAT_RAW:
            LOGI("PIXEL_FORMAT_RAW:");
            callbackPixelBytes = sz * 2;
            mFrameCallbackFunc = uvc_rgbx_to_yuyv;
            break;
        case PIXEL_FORMAT_YUV:
            LOGI("PIXEL_FORMAT_YUV:");
            callbackPixelBytes = sz * 2;
            mFrameCallbackFunc = uvc_rgbx_to_yuyv;
            break;
        case PIXEL_FORMAT_NV12:
            LOGI("PIXEL_FORMAT_NV12:");
            mFrameCallbackFunc = uvc_rgbx_to_nv12;
            callbackPixelBytes = (sz * 3) / 2;
            break;
        case PIXEL_FORMAT_NV21:
            LOGI("PIXEL_FORMAT_NV21:");
            mFrameCallbackFunc = uvc_rgbx_to_nv21;
            callbackPixelBytes = (sz * 3) / 2;
            break;
        case PIXEL_FORMAT_RGB:
            LOGI("PIXEL_FORMAT_RGB:");
            mFrameCallbackFunc = uvc_rgbx_to_rgb;
            callbackPixelBytes = sz * 3;
            break;
        case PIXEL_FORMAT_RGB565:
            LOGI("PIXEL_FORMAT_RGB565:");
            mFrameCallbackFunc = uvc_rgbx_to_rgb565;
            callbackPixelBytes = sz * 2;
            break;
        case PIXEL_FORMAT_RGBX:
            LOGI("PIXEL_FORMAT_RGBX:");
            callbackPixelBytes = sz * 4;
            break;
        case PIXEL_FORMAT_BGR:
            LOGI("PIXEL_FORMAT_BGR:");
            mFrameCallbackFunc = uvc_rgbx_to_bgr;
            callbackPixelBytes = sz * 3;
            break;
    }
}

void UVCPreview::clearDisplay() {
    ENTER();

    ANativeWindow_Buffer buffer;
    pthread_mutex_lock(&capture_mutex);
    {
        if (LIKELY(mCaptureWindow)) {
            if (LIKELY(ANativeWindow_lock(mCaptureWindow, &buffer, NULL) == 0)) {
                uint8_t *dest = (uint8_t *) buffer.bits;
                const size_t bytes = buffer.width * PREVIEW_PIXEL_BYTES;
                const int stride = buffer.stride * PREVIEW_PIXEL_BYTES;
                for (int i = 0; i < buffer.height; i++) {
                    memset(dest, 0, bytes);
                    dest += stride;
                }
                ANativeWindow_unlockAndPost(mCaptureWindow);
            }
        }
    }
    pthread_mutex_unlock(&capture_mutex);
    pthread_mutex_lock(&preview_mutex);
    {
        if (LIKELY(mPreviewWindow)) {
            if (LIKELY(ANativeWindow_lock(mPreviewWindow, &buffer, NULL) == 0)) {
                uint8_t *dest = (uint8_t *) buffer.bits;
                const size_t bytes = buffer.width * PREVIEW_PIXEL_BYTES;
                const int stride = buffer.stride * PREVIEW_PIXEL_BYTES;
                for (int i = 0; i < buffer.height; i++) {
                    memset(dest, 0, bytes);
                    dest += stride;
                }
                ANativeWindow_unlockAndPost(mPreviewWindow);
            }
        }
    }
    pthread_mutex_unlock(&preview_mutex);

    EXIT();
}

int UVCPreview::startPreview() {
    ENTER();

    int result = EXIT_FAILURE;
    if (!isRunning()) {
        mIsRunning = true;
        pthread_mutex_lock(&preview_mutex);
        {
            if (LIKELY(mPreviewWindow)) {
                result = pthread_create(&preview_thread, NULL, preview_thread_func, (void *) this);
                pthread_setname_np(preview_thread, "preview_thread");
            }
        }
        pthread_mutex_unlock(&preview_mutex);
        if (UNLIKELY(result != EXIT_SUCCESS)) {
            LOGW("UVCCamera::window does not exist/already running/could not create thread etc.");
            mIsRunning = false;
            pthread_mutex_lock(&preview_mutex);
            {
                pthread_cond_signal(&preview_sync);
            }
            pthread_mutex_unlock(&preview_mutex);
        }
    }
    RETURN(result, int);
}

int UVCPreview::stopPreview() {
    ENTER();
    bool b = isRunning();
    if (LIKELY(b)) {
        mIsRunning = false;
        pthread_cond_signal(&preview_sync);
        pthread_cond_signal(&capture_sync);
        if (capture_thread && pthread_join(capture_thread, NULL) != EXIT_SUCCESS) {
            LOGW("UVCPreview::terminate capture thread: pthread_join failed");
        }
        if (preview_thread && pthread_join(preview_thread, NULL) != EXIT_SUCCESS) {
            LOGW("UVCPreview::terminate preview thread: pthread_join failed");
        }
        clearDisplay();
    }
    clearPreviewFrame();
    clearCaptureFrame();
    pthread_mutex_lock(&preview_mutex);
    if (mPreviewWindow) {
        ANativeWindow_release(mPreviewWindow);
        mPreviewWindow = NULL;
    }
    pthread_mutex_unlock(&preview_mutex);
    pthread_mutex_lock(&capture_mutex);
    if (mCaptureWindow) {
        ANativeWindow_release(mCaptureWindow);
        mCaptureWindow = NULL;
    }
    pthread_mutex_unlock(&capture_mutex);
    RETURN(0, int);
}

//**********************************************************************
//
//**********************************************************************
void UVCPreview::uvc_preview_frame_callback(uvc_frame_t *frame, void *vptr_args) {
    UVCPreview *preview = reinterpret_cast<UVCPreview *>(vptr_args);
    if UNLIKELY(!preview->isRunning() || !frame || !frame->frame_format || !frame->data ||
                !frame->data_bytes)
        return;
//    if (UNLIKELY(
//            ((frame->frame_format != UVC_FRAME_FORMAT_MJPEG)
//             && (frame->data_bytes < preview->frameBytes))
//            || (frame->width != preview->frameWidth) || (frame->height != preview->frameHeight))) {
//
//#if LOCAL_DEBUG
//        LOGD("broken frame!:format=%d,actual_bytes=%d/%d(%d,%d/%d,%d)",
//             frame->frame_format, frame->data_bytes, preview->frameBytes,
//             frame->width, frame->height, preview->frameWidth, preview->frameHeight);
//#endif
//        return;
//    }
    if (LIKELY(preview->isRunning())) {
        uvc_frame_t *copy = preview->get_frame(frame->data_bytes);
        if (UNLIKELY(!copy)) {
#if LOCAL_DEBUG
            LOGE("uvc_callback:unable to allocate duplicate frame!");
#endif
            return;
        }
        uvc_error_t ret = uvc_duplicate_frame(frame, copy);
        if (UNLIKELY(ret)) {
            preview->recycle_frame(copy);
            return;
        }
        preview->addPreviewFrame(copy);
    }
}

void UVCPreview::addPreviewFrame(uvc_frame_t *frame) {

    pthread_mutex_lock(&preview_mutex);
    if (isRunning() && (previewFrames.size() < MAX_FRAME)) {
        previewFrames.put(frame);
        frame = NULL;
        pthread_cond_signal(&preview_sync);
    }
    pthread_mutex_unlock(&preview_mutex);
    if (frame) {
        __atomic_add_fetch(&mFramesSkipped, 1, __ATOMIC_RELAXED);   // (two threads count here)
        recycle_frame(frame);
    }
}

uvc_frame_t *UVCPreview::waitPreviewFrame() {
    uvc_frame_t *frame = NULL;
    pthread_mutex_lock(&preview_mutex);
    {
        if (!previewFrames.size()) {
            pthread_cond_wait(&preview_sync, &preview_mutex);
        }
        if (LIKELY(isRunning() && previewFrames.size() > 0)) {
            // IQScanner Link: the newest frame; older ones still waiting are let go (a live
            // view).  The oldest first kept up to MAX_FRAME frames behind the camera once
            // decoding had fallen behind for a moment: the picture lagged by that much
            // from then on, and the newest frames were the ones dropped.
            while (previewFrames.size() > 1) {
                recycle_frame(previewFrames.remove(0));
                __atomic_add_fetch(&mFramesSkipped, 1, __ATOMIC_RELAXED);   // (two threads count here)
            }
            frame = previewFrames.remove(0);
        }
    }
    pthread_mutex_unlock(&preview_mutex);
    return frame;
}

void UVCPreview::clearPreviewFrame() {
    pthread_mutex_lock(&preview_mutex);
    {
        for (int i = 0; i < previewFrames.size(); i++)
            recycle_frame(previewFrames[i]);
        previewFrames.clear();
    }
    pthread_mutex_unlock(&preview_mutex);
}

void *UVCPreview::preview_thread_func(void *vptr_args) {
    int result;

    ENTER();
    // IQScanner Link: this thread decodes every frame, and the threads it starts (libuvc's
    // frame hand-over, the capture thread to the app) take its priority: a live picture's
    // (they ran at the default, behind the screen's own threads, on a busy phone)
    setpriority(PRIO_PROCESS, gettid(), THREAD_PRIORITY_URGENT_DISPLAY);
    UVCPreview *preview = reinterpret_cast<UVCPreview *>(vptr_args);
    if (LIKELY(preview)) preview->mDecoderTid = (int) gettid();
    if (LIKELY(preview)) {
        uvc_stream_ctrl_t ctrl;
        result = preview->prepare_preview(&ctrl);
        if (LIKELY(!result)) {
            preview->do_preview(&ctrl);
        }
    }
    PRE_EXIT();
    pthread_exit(NULL);
}

int UVCPreview::prepare_preview(uvc_stream_ctrl_t *ctrl) {
    uvc_error_t result;

    ENTER();
    result = uvc_get_stream_ctrl_format_size(mDeviceHandle, ctrl,
                                             getFrameFormatByType(requestFormatType),
                                             requestWidth, requestHeight,
                                             requestFps
    );
    if (LIKELY(!result)) {
#if LOCAL_DEBUG
        uvc_print_stream_ctrl(ctrl, stderr);
#endif
        uvc_frame_desc_t *frame_desc;
        frame_desc = uvc_find_frame_desc(mDeviceHandle, ctrl->bFormatIndex, ctrl->bFrameIndex);
        if (LIKELY(frame_desc != NULL)) {
            frameWidth = frame_desc->wWidth;
            frameHeight = frame_desc->wHeight;
            frameFormatType = frame_desc->bDescriptorSubtype;
            LOGI("frameSize=(%d,%d)@%s", frameWidth, frameHeight,
                 (requestFormatType == UVC_VS_FRAME_MJPEG ? "MJPEG" : "YUYV"));
            pthread_mutex_lock(&preview_mutex);
            if (LIKELY(mPreviewWindow)) {
                ANativeWindow_setBuffersGeometry(mPreviewWindow,
                                                 frameWidth, frameHeight, previewFormat);
            }
            pthread_mutex_unlock(&preview_mutex);
        } else {
            frameWidth = requestWidth;
            frameHeight = requestHeight;
            frameFormatType = requestFormatType;
        }
        frameBytes = frameWidth * frameHeight * (frameFormatType == UVC_VS_FRAME_MJPEG ? 4 : 2);
        previewBytes = frameWidth * frameHeight * PREVIEW_PIXEL_BYTES;
    } else {
        LOGE("could not negotiate with camera:err=%d", result);
    }
    RETURN(result, int);
}

void UVCPreview::do_preview(uvc_stream_ctrl_t *ctrl) {
    ENTER();

//    time_t c_start, c_end;

    uvc_frame_t *frame = NULL;
    uvc_frame_t *frame_yuv = NULL;
    uvc_frame_t *frame_mjpeg = NULL;
    // IQScanner Link: the app draws the picture itself from the frame callback.  Each frame
    // was also copied whole into the preview surface (8 MB at 1080p, 33 MB at 4K, every
    // frame) for a GL thread that only drew it into a surface nobody saw; and a busy
    // surface made this thread wait.  With UVC_QUIRK_FRAMES_ONLY it is not drawn.
    const bool framesOnly = (mDeviceHandle->quirks & UVC_QUIRK_FRAMES_ONLY) != 0;
    int result = uvc_start_streaming(
            mDeviceHandle, ctrl, uvc_preview_frame_callback, (void *) this, 0);

    if (LIKELY(!result)) {
        clearPreviewFrame();
        pthread_create(&capture_thread, NULL, capture_thread_func, (void *) this);
        pthread_setname_np(capture_thread, "capture_thread");

#if LOCAL_DEBUG
        LOGI("Streaming...");
#endif
        if (frameFormatType == UVC_VS_FRAME_MJPEG && framesOnly) {
            // IQScanner Link 1.1.9.4: MJPEG made into the live picture at its own size, a damaged
            // frame giving the rows before its loss (handleMjpeg); full size only for a segment
            mFramesIn = mFramesDamaged = mPacketsLost = 0;
            mFramesPartial = mFramesFailed = mFramesSkipped = 0;
            if (!mLive) mLive = new MjpegLive();
            for (; LIKELY(isRunning());) {
                frame_mjpeg = waitPreviewFrame();
                if (LIKELY(frame_mjpeg)) {
                    handleMjpeg(frame_mjpeg);
                    recycle_frame(frame_mjpeg);
                }
            }
        } else if (frameFormatType == UVC_VS_FRAME_MJPEG) {
            // MJPEG mode
            for (; LIKELY(isRunning());) {
                frame_mjpeg = waitPreviewFrame();
                if (LIKELY(frame_mjpeg)) {
//                    frame = get_frame(frame_mjpeg->width * frame_mjpeg->height * 2);
                    frame = get_frame(
                            frame_mjpeg->width * frame_mjpeg->height * PREVIEW_PIXEL_BYTES);
//                    c_start = clock();
                    result = uvc_mjpeg2rgbx_tj(frame_mjpeg, frame);   // MJPEG => yuyv
//                    c_end = clock();
//                    LOGI("uvc_mjpeg2yuyv time: %f", (double) (c_end - c_start) / CLOCKS_PER_SEC);
                    if (LIKELY(!result)) {
                        if (!framesOnly) draw_preview_one(frame, &mPreviewWindow);
                        if (!addCaptureFrame(frame)) {
                            recycle_frame(frame);
                        }
                    } else {
                        recycle_frame(frame);
                    }
                    recycle_frame(frame_mjpeg);
                }
            }
        } else {
            // yuvyv mode
            for (; LIKELY(isRunning());) {
                frame_yuv = waitPreviewFrame();
                if (LIKELY(frame_yuv)) {
                    frame = get_frame(frame_yuv->width * frame_yuv->height * PREVIEW_PIXEL_BYTES);
//                    c_start = clock();
                    result = uvc_yuyv2rgbx(frame_yuv, frame);   // YUYV => RGBX
//                    c_end = clock();
//                    LOGI("uvc_yuyv2rgbx time: %f", (double) (c_end - c_start) / CLOCKS_PER_SEC);

                    if (LIKELY(!result)) {
                        if (!framesOnly) draw_preview_one(frame, &mPreviewWindow);
                        if (!addCaptureFrame(frame)) {
                            recycle_frame(frame);
                        }
                    } else {
                        recycle_frame(frame);
                    }
                    recycle_frame(frame_yuv);
                }
            }
        }
        pthread_cond_signal(&capture_sync);
#if LOCAL_DEBUG
        LOGI("preview_thread_func:wait for all callbacks complete");
#endif
        uvc_stop_streaming(mDeviceHandle);
#if LOCAL_DEBUG
        LOGI("Streaming finished");
#endif
    } else {
        LOGE("failed start_streaming (%d)", result);
    }

    EXIT();
}

/**
 * IQScanner Link 1.1.9.4: one MJPEG frame.  A full-size frame for a segment when one is
 * wanted and this frame came whole; else the live picture, moved on by this frame: all of it
 * from a whole frame, the rows before the loss from a damaged one (the rows below stay as the
 * frames before showed them).  Up to 1.1.9.3 a damaged frame was thrown away whole, and on a
 * phone whose USB loses a packet now and then the picture froze in front of detailed things.
 */
void UVCPreview::handleMjpeg(uvc_frame_t *in) {
    const int w = (int) in->width;
    const int h = (int) in->height;
    if (UNLIKELY(!mLive || w <= 0 || h <= 0 || !in->data || in->data_bytes < 4)) {
        mFramesFailed++;
        return;
    }
    mFramesIn++;
    if (in->damaged) mFramesDamaged++;
    mPacketsLost += in->lost_packets;
    const int denom = live_denom(w);
    const int64_t t0 = monotonic_us();

    // (a frame that lost a packet only before its first byte is whole, or has no start and
    // does not decode; one that lost data inside may decode without a complaint: never taken)
    if (__atomic_load_n(&sWantFullFrame, __ATOMIC_ACQUIRE) && (!in->damaged || in->damage_at == 0)) {
        uvc_frame_t *full = get_frame((size_t) w * h * PREVIEW_PIXEL_BYTES + IQS_INFO_BYTES);
        if (LIKELY(full)) {
            if (mLive->decodeWhole((const uint8_t *) in->data, in->data_bytes, (uint8_t *) full->data, w, h)) {
                __atomic_store_n(&sWantFullFrame, 0, __ATOMIC_RELEASE);
                // the live picture goes on from this frame too
                mLive->decodeLive((const uint8_t *) in->data, in->data_bytes, -1, denom);
                const int us = (int) (monotonic_us() - t0);
                full->width = (uint32_t) w;
                full->height = (uint32_t) h;
                full->frame_format = UVC_FRAME_FORMAT_RGBX;
                full->step = (size_t) w * PREVIEW_PIXEL_BYTES;
                full->sequence = in->sequence;
                full->data_bytes = (size_t) w * h * PREVIEW_PIXEL_BYTES + IQS_INFO_BYTES;
                putInfo(full, w, h, IQS_INFO_FULL | IQS_INFO_WHOLE, h, us);
                if (!addCaptureFrame(full)) recycle_frame(full);
                return;
            }
            recycle_frame(full);                // (not whole after all: the live picture)
        }
    }

    const int r = mLive->decodeLive((const uint8_t *) in->data, in->data_bytes,
                                    in->damaged ? (long) in->damage_at : -1L, denom);
    if (r == MjpegLive::FAILED) {
        mFramesFailed++;
        return;
    }
    if (r == MjpegLive::PARTIAL) mFramesPartial++;
    // a picture whose size just changed waits for a whole frame (no black rows on screen)
    if (!mLive->pictureReady()) return;
    const int lw = mLive->width();
    const int lh = mLive->height();
    const size_t bytes = (size_t) lw * lh * PREVIEW_PIXEL_BYTES;
    uvc_frame_t *out = get_frame(bytes + IQS_INFO_BYTES);
    if (UNLIKELY(!out)) return;
    memcpy(out->data, mLive->picture(), bytes);
    const int us = (int) (monotonic_us() - t0);
    out->width = (uint32_t) lw;
    out->height = (uint32_t) lh;
    out->frame_format = UVC_FRAME_FORMAT_RGBX;
    out->step = (size_t) lw * PREVIEW_PIXEL_BYTES;
    out->sequence = in->sequence;
    out->data_bytes = bytes + IQS_INFO_BYTES;
    putInfo(out, lw, lh, r == MjpegLive::PARTIAL ? IQS_INFO_PARTIAL : IQS_INFO_WHOLE, mLive->freshRows(), us);
    if (!addCaptureFrame(out)) recycle_frame(out);
}

/** IQScanner Link 1.1.9.4: what goes with the frame to the app, after its pixels (UVCPreview.h). */
void UVCPreview::putInfo(uvc_frame_t *frame, int width, int height, int flags, int freshRows, int micros) {
    int32_t info[IQS_INFO_INTS];
    memset(info, 0, sizeof(info));
    info[0] = IQS_INFO_MAGIC;
    info[1] = IQS_INFO_VERSION;
    info[2] = width;
    info[3] = height;
    info[4] = flags;
    info[5] = freshRows;
    info[6] = micros;
    info[7] = (int32_t) mFramesIn;
    info[8] = (int32_t) mFramesDamaged;
    info[9] = (int32_t) mPacketsLost;
    info[10] = (int32_t) mFramesPartial;
    info[11] = (int32_t) mFramesFailed;
    info[12] = (int32_t) mFramesSkipped;
    info[13] = mDecoderTid;
    memcpy((uint8_t *) frame->data + frame->data_bytes - IQS_INFO_BYTES, info, IQS_INFO_BYTES);
}

/** IQScanner Link 1.1.9.4: a full-size frame for a segment (its info says so). */
bool UVCPreview::isFullFrame(uvc_frame_t *frame) {
    if (!frame || !frame->data || frame->data_bytes < IQS_INFO_BYTES) return false;
    int32_t info[5];
    memcpy(info, (const uint8_t *) frame->data + frame->data_bytes - IQS_INFO_BYTES, sizeof(info));
    return info[0] == IQS_INFO_MAGIC && (info[4] & IQS_INFO_FULL) != 0;
}

void UVCPreview::requestFullFrame() {
    __atomic_store_n(&sWantFullFrame, 1, __ATOMIC_RELEASE);
}

// transfer specific frame data to the Surface(ANativeWindow)
int copyToSurface(uvc_frame_t *frame, ANativeWindow **window) {
    // ENTER();
    int result = 0;
    if (LIKELY(*window)) {
        ANativeWindow_Buffer buffer;
        if (LIKELY(ANativeWindow_lock(*window, &buffer, NULL) == 0)) {

            if (frame->width >= buffer.stride) {
                memcpy(buffer.bits, frame->data,
                       buffer.width * buffer.height * PREVIEW_PIXEL_BYTES);
            } else {
                for (int i = 0; i < buffer.height; i++) {
                    memcpy((uint8_t *) buffer.bits + i * buffer.stride * PREVIEW_PIXEL_BYTES,
                           (uint8_t *) frame->data + i * buffer.width * PREVIEW_PIXEL_BYTES,
                           buffer.width * PREVIEW_PIXEL_BYTES);
                }
            }

            ANativeWindow_unlockAndPost(*window);
        } else {
            result = -1;
        }
    } else {
        result = -1;
    }
    return result; //RETURN(result, int);
}

void UVCPreview::draw_preview_one(uvc_frame_t *frame, ANativeWindow **window) {
    // ENTER();

    pthread_mutex_lock(&preview_mutex);
    {
        if (LIKELY(*window != NULL)) {
            copyToSurface(frame, window);
        }
    }
    pthread_mutex_unlock(&preview_mutex);

    //RETURN();
}

//======================================================================
//
//======================================================================
inline const bool UVCPreview::isCapturing() const { return mIsCapturing; }

int UVCPreview::setCaptureDisplay(ANativeWindow *capture_window) {
    ENTER();
    pthread_mutex_lock(&capture_mutex);
    {
        if (isRunning() && isCapturing()) {
            mIsCapturing = false;
            if (mCaptureWindow) {
                pthread_cond_signal(&capture_sync);
                pthread_cond_wait(&capture_sync, &capture_mutex);    // wait finishing capturing
            }
        }
        if (mCaptureWindow != capture_window) {
            // release current Surface if already assigned.
            if (UNLIKELY(mCaptureWindow))
                ANativeWindow_release(mCaptureWindow);
            mCaptureWindow = capture_window;
            // if you use Surface came from MediaCodec#createInputSurface
            // you could not change window format at least when you use
            // ANativeWindow_lock / ANativeWindow_unlockAndPost
            // to write frame data to the Surface...
            // So we need check here.
            if (mCaptureWindow) {
                int32_t window_format = ANativeWindow_getFormat(mCaptureWindow);
                if ((window_format != WINDOW_FORMAT_RGB_565)
                    && (previewFormat == WINDOW_FORMAT_RGB_565)) {
                    LOGE("window format mismatch, cancelled movie capturing.");
                    ANativeWindow_release(mCaptureWindow);
                    mCaptureWindow = NULL;
                }
            }
        }
    }
    pthread_mutex_unlock(&capture_mutex);
    RETURN(0, int);
}

bool UVCPreview::addCaptureFrame(uvc_frame_t *frame) {
    bool result = false;
    pthread_mutex_lock(&capture_mutex);
    if (LIKELY(isRunning())) {
        // keep only latest one
        // IQScanner Link 1.1.9.4: ... but a full-size frame (a segment waits for it) is not
        // replaced by a live one before the app took it
        if (captureQueu && isFullFrame(captureQueu) && !isFullFrame(frame)) {
            pthread_mutex_unlock(&capture_mutex);
            return false;                       // (the caller recycles it)
        }
        if (captureQueu) {
            recycle_frame(captureQueu);
        }
        captureQueu = frame;
        pthread_cond_broadcast(&capture_sync);
        result = true;
    }
    pthread_mutex_unlock(&capture_mutex);
    return result;
}

/**
 * get frame data for capturing, if not exist, block and wait
 */
uvc_frame_t *UVCPreview::waitCaptureFrame() {
    uvc_frame_t *frame = NULL;
    pthread_mutex_lock(&capture_mutex);
    {
        if (!captureQueu) {
            pthread_cond_wait(&capture_sync, &capture_mutex);
        }
        if (LIKELY(isRunning() && captureQueu)) {
            frame = captureQueu;
            captureQueu = NULL;
        }
    }
    pthread_mutex_unlock(&capture_mutex);
    return frame;
}

/**
 * clear drame data for capturing
 */
void UVCPreview::clearCaptureFrame() {
    pthread_mutex_lock(&capture_mutex);
    {
        if (captureQueu)
            recycle_frame(captureQueu);
        captureQueu = NULL;
    }
    pthread_mutex_unlock(&capture_mutex);
}

//======================================================================
/*
 * thread function
 * @param vptr_args pointer to UVCPreview instance
 */
// static
void *UVCPreview::capture_thread_func(void *vptr_args) {
    int result;

    ENTER();
    UVCPreview *preview = reinterpret_cast<UVCPreview *>(vptr_args);
    if (LIKELY(preview)) {
        JavaVM *vm = getVM();
        JNIEnv *env;
        // attach to JavaVM
        vm->AttachCurrentThread(&env, NULL);
        preview->do_capture(env);    // never return until finish previewing
        // detach from JavaVM
        vm->DetachCurrentThread();
        MARK("DetachCurrentThread");
    }
    PRE_EXIT();
    pthread_exit(NULL);
}

/**
 * the actual function for capturing
 */
void UVCPreview::do_capture(JNIEnv *env) {

    ENTER();

    clearCaptureFrame();
    callbackPixelFormatChanged();
    for (; isRunning();) {
        mIsCapturing = true;
        if (mCaptureWindow) {
            do_capture_surface(env);
        } else {
            do_capture_idle_loop(env);
        }
        pthread_cond_broadcast(&capture_sync);
    }    // end of for (; isRunning() ;)
    EXIT();
}

void UVCPreview::do_capture_idle_loop(JNIEnv *env) {
    ENTER();

    for (; isRunning() && isCapturing();) {
        do_capture_callback(env, waitCaptureFrame());
    }

    EXIT();
}

/**
 * write frame data to Surface for capturing
 */
void UVCPreview::do_capture_surface(JNIEnv *env) {
    ENTER();

    uvc_frame_t *frame = NULL;
    char *local_picture_path;

    for (; isRunning() && isCapturing();) {
        frame = waitCaptureFrame();
        if (LIKELY(frame)) {
            // frame data is always YUYV format.
            if LIKELY(isCapturing()) {
                if (LIKELY(mCaptureWindow)) {
                    copyToSurface(frame, &mCaptureWindow);
                }
            }
            do_capture_callback(env, frame);
        }
    }

    if (mCaptureWindow) {
        ANativeWindow_release(mCaptureWindow);
        mCaptureWindow = NULL;
    }

    EXIT();
}

/**
* call IFrameCallback#onFrame if needs
 */
void UVCPreview::do_capture_callback(JNIEnv *env, uvc_frame_t *frame) {
//    ENTER();

    if (LIKELY(frame)) {
        uvc_frame_t *callback_frame = frame;
        if (mFrameCallbackObj && iframecallback_fields.onFrame) {
            if (mFrameCallbackFunc) {
                callback_frame = get_frame(callbackPixelBytes);
                if (LIKELY(callback_frame)) {
                    int b = mFrameCallbackFunc(frame, callback_frame);
                    recycle_frame(frame);
                    if (UNLIKELY(b)) {
                        LOGW("failed to convert for callback frame");
                        goto SKIP;
                    }
                } else {
                    LOGW("failed to allocate for callback frame");
                    callback_frame = frame;
                    goto SKIP;
                }
            }
            // IQScanner Link 1.1.9.4: RGBX frames go as they are, with their size (the live
            // picture is smaller than the scanner's frame) and the info after their pixels
            const size_t bytes = mFrameCallbackFunc ? callbackPixelBytes : callback_frame->data_bytes;
            jobject buf = env->NewDirectByteBuffer(callback_frame->data, (jlong) bytes);
            env->CallVoidMethod(mFrameCallbackObj, iframecallback_fields.onFrame, buf);
            env->ExceptionClear();
            env->DeleteLocalRef(buf);
        }
        SKIP:
        recycle_frame(callback_frame);
    }
//    EXIT();
}
