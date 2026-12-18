package run.freefall.android;

import android.graphics.Bitmap;

/** Fixed input primitives executed by the Shizuku shell user service (UID 2000). */
interface IDeviceControl {
    boolean tap(int x, int y, int durationMs) = 1;
    boolean swipe(int x1, int y1, int x2, int y2, int durationMs) = 2;
    boolean key(int keyCode) = 3;
    /** Type text into the focused field (UiAutomation ACTION_SET_TEXT, else keys when the IME is up). */
    boolean inputText(String text, boolean clear) = 4;
    boolean hasFocusedText() = 5;
    boolean clickAt(int x, int y) = 6;
    boolean clickText(String text) = 7;
    Bitmap screenshot() = 8;
    void destroy() = 16777114;
}
