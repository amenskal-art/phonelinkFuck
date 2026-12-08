package com.serenegiant.usb;

import androidx.annotation.NonNull;

import java.util.List;

public class UVCParam implements Cloneable {

    /**
     * IQScanner Link: picks the mode to open from the device's own list.  The list exists
     * only once the device is open (UVCCamera#open reads it from the descriptors), so an
     * app that asked for it before opening got nothing, and the device was opened at its
     * largest MJPEG mode whatever the app wanted (getSupportedSizeOne).  Called by
     * UVCCamera#open when no preview size is given; null or a size the device does not
     * have: the largest MJPEG mode, as before.
     */
    public interface SizeChooser {
        Size choose(@NonNull List<Size> supported);
    }

    /**
     * Preview size
     */
    private Size previewSize;
    /**
     * Enable some quirks to resolve specific issues
     */
    private int quirks;
    /**
     * IQScanner Link: picks the mode from the device's list when previewSize is null
     */
    private SizeChooser sizeChooser;

    public UVCParam() {
    }

    public UVCParam(Size previewSize, int quirks) {
        this.previewSize = previewSize;
        this.quirks = quirks;
    }

    public UVCParam(Size previewSize, int quirks, SizeChooser sizeChooser) {
        this.previewSize = previewSize;
        this.quirks = quirks;
        this.sizeChooser = sizeChooser;
    }

    public Size getPreviewSize() {
        return previewSize;
    }

    public void setPreviewSize(Size previewSize) {
        this.previewSize = previewSize;
    }

    public int getQuirks() {
        return quirks;
    }

    public void setQuirks(int quirks) {
        this.quirks = quirks;
    }

    public SizeChooser getSizeChooser() {
        return sizeChooser;
    }

    public void setSizeChooser(SizeChooser sizeChooser) {
        this.sizeChooser = sizeChooser;
    }

    @NonNull
    @Override
    protected Object clone() {
        try {
            return super.clone();
        } catch (CloneNotSupportedException e) {
            return new UVCParam(previewSize, quirks, sizeChooser);
        }
    }
}
