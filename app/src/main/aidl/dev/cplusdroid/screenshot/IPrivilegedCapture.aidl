package dev.cplusdroid.screenshot;

import android.os.ParcelFileDescriptor;

interface IPrivilegedCapture {
    void destroy() = 16777114;
    int captureScreenToFd(in ParcelFileDescriptor writeFd) = 1;
    boolean performGlideSwipe(float x, float yStart, float yEnd, long glideMs, long holdMs, int screenWidthPx) = 2;
    void cancelSwipe() = 3;
    String queryWindowDump(boolean includeWindows) = 4;
    boolean grantOverlayPermission(String packageName) = 5;
}
