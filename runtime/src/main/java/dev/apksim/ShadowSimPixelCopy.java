package dev.apksim;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.Window;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowPixelCopy;

/**
 * Guards Robolectric's ShadowPixelCopy against off-main-thread calls (e.g. PostHog Session Replay's
 * background executor calling PixelCopy.request(Window, ...)), which otherwise invoke
 * View.updateDisplayListIfDirty() concurrently with HwRenderer.draw() and leave RenderNode stuck in
 * recording state.
 */
@Implements(value = PixelCopy.class, minSdk = 24)
public class ShadowSimPixelCopy extends ShadowPixelCopy {
  private static boolean isMainThread() {
    Looper main = Looper.getMainLooper();
    return main != null && main.getThread() == Thread.currentThread();
  }

  private static void notifyNoData(PixelCopy.OnPixelCopyFinishedListener listener, Handler handler) {
    if (listener == null) return;
    if (handler != null) {
      handler.post(() -> listener.onPixelCopyFinished(PixelCopy.ERROR_SOURCE_NO_DATA));
    } else {
      listener.onPixelCopyFinished(PixelCopy.ERROR_SOURCE_NO_DATA);
    }
  }

  @Implementation
  protected static void request(
      Window source, Bitmap dest, PixelCopy.OnPixelCopyFinishedListener listener, Handler listenerThread) {
    if (!isMainThread()) {
      notifyNoData(listener, listenerThread);
      return;
    }
    ShadowPixelCopy.request(source, dest, listener, listenerThread);
  }

  @Implementation(minSdk = 26)
  protected static void request(
      Window source, Rect srcRect, Bitmap dest, PixelCopy.OnPixelCopyFinishedListener listener, Handler listenerThread) {
    if (!isMainThread()) {
      notifyNoData(listener, listenerThread);
      return;
    }
    ShadowPixelCopy.request(source, srcRect, dest, listener, listenerThread);
  }

  @Implementation
  protected static void request(
      SurfaceView source, Bitmap dest, PixelCopy.OnPixelCopyFinishedListener listener, Handler listenerThread) {
    if (!isMainThread()) {
      notifyNoData(listener, listenerThread);
      return;
    }
    ShadowPixelCopy.request(source, dest, listener, listenerThread);
  }

  @Implementation(minSdk = 26)
  protected static void request(
      SurfaceView source, Rect srcRect, Bitmap dest, PixelCopy.OnPixelCopyFinishedListener listener, Handler listenerThread) {
    if (!isMainThread()) {
      notifyNoData(listener, listenerThread);
      return;
    }
    ShadowPixelCopy.request(source, srcRect, dest, listener, listenerThread);
  }

  @Implementation(minSdk = 26)
  protected static void request(
      Surface source, Rect srcRect, Bitmap dest, PixelCopy.OnPixelCopyFinishedListener listener, Handler listenerThread) {
    if (!isMainThread()) {
      notifyNoData(listener, listenerThread);
      return;
    }
    ShadowPixelCopy.request(source, srcRect, dest, listener, listenerThread);
  }
}
