package dev.apksim;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ParceledListSlice;
import android.media.AudioAttributes;
import android.media.MediaMetadata;
import android.media.Rating;
import android.media.VolumeProvider;
import android.media.session.ISession;
import android.media.session.ISessionCallback;
import android.media.session.ISessionController;
import android.media.session.ISessionControllerCallback;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.ParcelableListBinder;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.ResultReceiver;
import android.view.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowMediaController;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

/**
 * In-process Android {@code media_session} binder bridge ({@link ISession} &lt;-&gt; {@link ISessionController}).
 *
 * <p>Robolectric backs {@code ServiceManager.getService("media_session")} with a {@code DEEP_PROXY} that silently drops
 * every {@link MediaController.TransportControls} command and returns null state, and {@link ShadowMediaController}
 * shadows state getters and callback registration with disconnected local fields. As a result, any app driving audio
 * through {@code MediaSession} / {@code MediaSessionCompat} / {@code MediaBrowserServiceCompat} / ExoPlayer
 * {@code MediaSessionConnector} never receives {@code onPlay*}/{@code onPrepare*}/{@code onPause}/{@code onSeekTo}
 * callbacks or {@code PlaybackState} updates.
 *
 * <p>This class pairs each created {@link ISession} with a live in-process {@link ISessionController} backed by
 * real {@link android.os.Binder} stubs (so {@link MediaSession.Token} survives {@code Parcel} round-trips through
 * {@code MediaBrowserServiceCompat}), forwards controller transport commands directly to the session's
 * {@link ISessionCallback}, and fans out session state updates to all registered {@link ISessionControllerCallback}s.
 */
public final class SimMediaSession {
  private static final CopyOnWriteArrayList<Session> SESSIONS = new CopyOnWriteArrayList<>();

  private SimMediaSession() {}

  public static void reset() {
    SESSIONS.clear();
  }

  static ISession createSession(
      String packageName,
      String overridePackageName,
      ISessionCallback cbStub,
      String tag,
      Bundle sessionInfo) {
    String pkg = (overridePackageName != null && !overridePackageName.isEmpty()) ? overridePackageName : packageName;
    Session session = new Session(pkg, tag, sessionInfo, cbStub);
    SESSIONS.add(session);
    return session;
  }

  @FunctionalInterface
  private interface CallbackCall {
    void invoke(ISessionControllerCallback cb) throws RemoteException;
  }

  static final class Session extends ISession.Default {
    private final Binder binder = new Binder();
    final String packageName;
    final String tag;
    final Bundle sessionInfo;
    final ISessionCallback cbStub;
    final Controller controller;
    final CopyOnWriteArrayList<ISessionControllerCallback> callbacks = new CopyOnWriteArrayList<>();

    volatile PlaybackState playbackState;
    volatile MediaMetadata metadata;
    volatile List<MediaSession.QueueItem> queue;
    volatile CharSequence queueTitle;
    volatile Bundle extras;
    volatile int ratingType;
    volatile long flags;
    volatile PendingIntent launchPendingIntent;
    volatile PendingIntent mediaButtonReceiver;
    volatile ComponentName mediaButtonBroadcastReceiver;
    volatile boolean active;
    volatile boolean destroyed;
    volatile MediaController.PlaybackInfo playbackInfo;

    Session(String packageName, String tag, Bundle sessionInfo, ISessionCallback cbStub) {
      this.binder.attachInterface(this, ISession.Stub.DESCRIPTOR);
      this.packageName = packageName != null ? packageName : "";
      this.tag = tag != null ? tag : "";
      this.sessionInfo = sessionInfo != null ? new Bundle(sessionInfo) : null;
      this.cbStub = cbStub;
      this.playbackInfo = new MediaController.PlaybackInfo(
          MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL,
          VolumeProvider.VOLUME_CONTROL_ABSOLUTE,
          15,
          10,
          new AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_MEDIA)
              .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
              .build(),
          null);
      this.controller = new Controller(this);
    }

    private void notifyCallbacks(CallbackCall call) {
      for (ISessionControllerCallback cb : callbacks) {
        try {
          call.invoke(cb);
        } catch (RemoteException e) {
          callbacks.remove(cb);
        }
      }
    }

    private void onQueueReceived(List<MediaSession.QueueItem> items) {
      if (destroyed) return;
      List<MediaSession.QueueItem> copy = items == null ? null : new ArrayList<>(items);
      this.queue = copy;
      ParceledListSlice<MediaSession.QueueItem> slice =
          copy == null ? null : new ParceledListSlice<>(new ArrayList<>(copy));
      notifyCallbacks(cb -> cb.onQueueChanged(slice));
    }

    @Override
    public IBinder asBinder() {
      return binder;
    }

    @Override
    public void sendEvent(String event, Bundle data) {
      if (destroyed) return;
      notifyCallbacks(cb -> cb.onEvent(event, data));
    }

    @Override
    public ISessionController getController() {
      return controller;
    }

    @Override
    public void setFlags(int flags) {
      this.flags = flags;
    }

    @Override
    public void setActive(boolean active) {
      this.active = active;
    }

    @Override
    public void setMediaButtonReceiver(PendingIntent mbr) {
      this.mediaButtonReceiver = mbr;
    }

    @Override
    public void setMediaButtonBroadcastReceiver(ComponentName mbr) {
      this.mediaButtonBroadcastReceiver = mbr;
    }

    @Override
    public void setLaunchPendingIntent(PendingIntent pi) {
      this.launchPendingIntent = pi;
    }

    @Override
    public void destroySession() {
      if (destroyed) return;
      destroyed = true;
      active = false;
      SESSIONS.remove(this);
      notifyCallbacks(ISessionControllerCallback::onSessionDestroyed);
      callbacks.clear();
    }

    @Override
    public void setMetadata(MediaMetadata metadata, long duration, String metadataDescription) {
      if (destroyed) return;
      this.metadata = metadata;
      notifyCallbacks(cb -> cb.onMetadataChanged(metadata));
    }

    @Override
    public void setPlaybackState(PlaybackState state) {
      if (destroyed) return;
      this.playbackState = state;
      notifyCallbacks(cb -> cb.onPlaybackStateChanged(state));
    }

    @Override
    public void resetQueue() {
      if (destroyed) return;
      this.queue = null;
      notifyCallbacks(cb -> cb.onQueueChanged(null));
    }

    @Override
    public IBinder getBinderForSetQueue() {
      return new ParcelableListBinder<>(MediaSession.QueueItem.class, this::onQueueReceived);
    }

    @Override
    public void setQueueTitle(CharSequence title) {
      if (destroyed) return;
      this.queueTitle = title;
      notifyCallbacks(cb -> cb.onQueueTitleChanged(title));
    }

    @Override
    public void setExtras(Bundle extras) {
      if (destroyed) return;
      this.extras = extras;
      notifyCallbacks(cb -> cb.onExtrasChanged(extras));
    }

    @Override
    public void setRatingType(int type) {
      this.ratingType = type;
    }

    @Override
    public void setPlaybackToLocal(AudioAttributes attributes) {
      if (destroyed) return;
      MediaController.PlaybackInfo cur = this.playbackInfo;
      MediaController.PlaybackInfo next = new MediaController.PlaybackInfo(
          MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL,
          VolumeProvider.VOLUME_CONTROL_ABSOLUTE,
          cur.getMaxVolume(),
          cur.getCurrentVolume(),
          attributes != null ? attributes : cur.getAudioAttributes(),
          null);
      this.playbackInfo = next;
      notifyCallbacks(cb -> cb.onVolumeInfoChanged(next));
    }

    @Override
    public void setPlaybackToRemote(int control, int max, String controlId) {
      if (destroyed) return;
      MediaController.PlaybackInfo cur = this.playbackInfo;
      MediaController.PlaybackInfo next = new MediaController.PlaybackInfo(
          MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE,
          control,
          max,
          Math.min(cur.getCurrentVolume(), max),
          cur.getAudioAttributes(),
          controlId);
      this.playbackInfo = next;
      notifyCallbacks(cb -> cb.onVolumeInfoChanged(next));
    }

    @Override
    public void setCurrentVolume(int currentVolume) {
      if (destroyed) return;
      MediaController.PlaybackInfo cur = this.playbackInfo;
      MediaController.PlaybackInfo next = new MediaController.PlaybackInfo(
          cur.getPlaybackType(),
          cur.getVolumeControl(),
          cur.getMaxVolume(),
          currentVolume,
          cur.getAudioAttributes(),
          cur.getVolumeControlId());
      this.playbackInfo = next;
      notifyCallbacks(cb -> cb.onVolumeInfoChanged(next));
    }
  }

  static final class Controller extends ISessionController.Default {
    private final Binder binder = new Binder();
    final Session session;

    Controller(Session session) {
      this.binder.attachInterface(this, ISessionController.Stub.DESCRIPTOR);
      this.session = session;
    }

    @Override
    public IBinder asBinder() {
      return binder;
    }

    private String caller(String pkg) {
      return (pkg != null && !pkg.isEmpty()) ? pkg : session.packageName;
    }

    private boolean activeCallback() {
      return !session.destroyed && session.cbStub != null;
    }

    @Override
    public void sendCommand(String packageName, String command, Bundle args, ResultReceiver cb) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onCommand(caller(packageName), Process.myPid(), Process.myUid(), command, args, cb);
      }
    }

    @Override
    public boolean sendMediaButton(String packageName, KeyEvent mediaButton) throws RemoteException {
      if (!activeCallback() || mediaButton == null) return false;
      Intent intent = new Intent(Intent.ACTION_MEDIA_BUTTON);
      intent.putExtra(Intent.EXTRA_KEY_EVENT, mediaButton);
      session.cbStub.onMediaButtonFromController(caller(packageName), Process.myPid(), Process.myUid(), intent);
      return true;
    }

    @Override
    public void registerCallback(String packageName, ISessionControllerCallback cb) throws RemoteException {
      if (cb == null) return;
      if (session.destroyed) {
        cb.onSessionDestroyed();
        return;
      }
      IBinder binder = cb.asBinder();
      for (ISessionControllerCallback existing : session.callbacks) {
        if (existing.asBinder() == binder) return;
      }
      session.callbacks.add(cb);
    }

    @Override
    public void unregisterCallback(ISessionControllerCallback cb) {
      if (cb == null) return;
      IBinder binder = cb.asBinder();
      session.callbacks.removeIf(existing -> existing.asBinder() == binder);
    }

    @Override
    public String getPackageName() {
      return session.packageName;
    }

    @Override
    public String getTag() {
      return session.tag;
    }

    @Override
    public Bundle getSessionInfo() {
      return session.sessionInfo == null ? Bundle.EMPTY : new Bundle(session.sessionInfo);
    }

    @Override
    public PendingIntent getLaunchPendingIntent() {
      return session.launchPendingIntent;
    }

    @Override
    public long getFlags() {
      return session.flags;
    }

    @Override
    public MediaController.PlaybackInfo getVolumeAttributes() {
      return session.playbackInfo;
    }

    @Override
    public void adjustVolume(String packageName, String opPackageName, int direction, int flags) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onAdjustVolume(caller(packageName), Process.myPid(), Process.myUid(), direction);
      }
    }

    @Override
    public void setVolumeTo(String packageName, String opPackageName, int value, int flags) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onSetVolumeTo(caller(packageName), Process.myPid(), Process.myUid(), value);
      }
    }

    @Override
    public void prepare(String packageName) throws RemoteException {
      if (activeCallback()) session.cbStub.onPrepare(caller(packageName), Process.myPid(), Process.myUid());
    }

    @Override
    public void prepareFromMediaId(String packageName, String mediaId, Bundle extras) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onPrepareFromMediaId(caller(packageName), Process.myPid(), Process.myUid(), mediaId, extras);
      }
    }

    @Override
    public void prepareFromSearch(String packageName, String query, Bundle extras) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onPrepareFromSearch(caller(packageName), Process.myPid(), Process.myUid(), query, extras);
      }
    }

    @Override
    public void prepareFromUri(String packageName, android.net.Uri uri, Bundle extras) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onPrepareFromUri(caller(packageName), Process.myPid(), Process.myUid(), uri, extras);
      }
    }

    @Override
    public void play(String packageName) throws RemoteException {
      if (activeCallback()) session.cbStub.onPlay(caller(packageName), Process.myPid(), Process.myUid());
    }

    @Override
    public void playFromMediaId(String packageName, String mediaId, Bundle extras) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onPlayFromMediaId(caller(packageName), Process.myPid(), Process.myUid(), mediaId, extras);
      }
    }

    @Override
    public void playFromSearch(String packageName, String query, Bundle extras) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onPlayFromSearch(caller(packageName), Process.myPid(), Process.myUid(), query, extras);
      }
    }

    @Override
    public void playFromUri(String packageName, android.net.Uri uri, Bundle extras) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onPlayFromUri(caller(packageName), Process.myPid(), Process.myUid(), uri, extras);
      }
    }

    @Override
    public void skipToQueueItem(String packageName, long id) throws RemoteException {
      if (activeCallback()) session.cbStub.onSkipToTrack(caller(packageName), Process.myPid(), Process.myUid(), id);
    }

    @Override
    public void pause(String packageName) throws RemoteException {
      if (activeCallback()) session.cbStub.onPause(caller(packageName), Process.myPid(), Process.myUid());
    }

    @Override
    public void stop(String packageName) throws RemoteException {
      if (activeCallback()) session.cbStub.onStop(caller(packageName), Process.myPid(), Process.myUid());
    }

    @Override
    public void next(String packageName) throws RemoteException {
      if (activeCallback()) session.cbStub.onNext(caller(packageName), Process.myPid(), Process.myUid());
    }

    @Override
    public void previous(String packageName) throws RemoteException {
      if (activeCallback()) session.cbStub.onPrevious(caller(packageName), Process.myPid(), Process.myUid());
    }

    @Override
    public void fastForward(String packageName) throws RemoteException {
      if (activeCallback()) session.cbStub.onFastForward(caller(packageName), Process.myPid(), Process.myUid());
    }

    @Override
    public void rewind(String packageName) throws RemoteException {
      if (activeCallback()) session.cbStub.onRewind(caller(packageName), Process.myPid(), Process.myUid());
    }

    @Override
    public void seekTo(String packageName, long pos) throws RemoteException {
      if (activeCallback()) session.cbStub.onSeekTo(caller(packageName), Process.myPid(), Process.myUid(), pos);
    }

    @Override
    public void rate(String packageName, Rating rating) throws RemoteException {
      if (activeCallback()) session.cbStub.onRate(caller(packageName), Process.myPid(), Process.myUid(), rating);
    }

    @Override
    public void setPlaybackSpeed(String packageName, float speed) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onSetPlaybackSpeed(caller(packageName), Process.myPid(), Process.myUid(), speed);
      }
    }

    @Override
    public void sendCustomAction(String packageName, String action, Bundle args) throws RemoteException {
      if (activeCallback()) {
        session.cbStub.onCustomAction(caller(packageName), Process.myPid(), Process.myUid(), action, args);
      }
    }

    @Override
    public MediaMetadata getMetadata() {
      return session.metadata;
    }

    @Override
    public PlaybackState getPlaybackState() {
      return session.playbackState;
    }

    @Override
    public ParceledListSlice getQueue() {
      List<MediaSession.QueueItem> q = session.queue;
      return q == null ? null : new ParceledListSlice<>(new ArrayList<>(q));
    }

    @Override
    public CharSequence getQueueTitle() {
      return session.queueTitle;
    }

    @Override
    public Bundle getExtras() {
      return session.extras;
    }

    @Override
    public int getRatingType() {
      return session.ratingType;
    }
  }

  /**
   * Delegates {@link MediaController} reads and callbacks to the real framework implementation whenever the controller
   * is backed by a live {@link SimMediaSession.Controller}, while keeping Robolectric's shadow setters working for
   * unit tests that configure fake controller state directly.
   */
  @Implements(MediaController.class)
  public static class ShadowSimMediaController extends ShadowMediaController {
    @RealObject private MediaController realController;

    private boolean isLive() {
      if (realController == null) return false;
      Object binder = ReflectionHelpers.getField(realController, "mSessionBinder");
      return binder instanceof Controller;
    }

    @Implementation
    @Override
    protected PlaybackState getPlaybackState() {
      PlaybackState manual = super.getPlaybackState();
      if (manual != null || !isLive()) return manual;
      return reflector(DirectMediaController.class, realController).getPlaybackState();
    }

    @Implementation
    @Override
    protected MediaMetadata getMetadata() {
      MediaMetadata manual = super.getMetadata();
      if (manual != null || !isLive()) return manual;
      return reflector(DirectMediaController.class, realController).getMetadata();
    }

    @Implementation
    @Override
    protected Bundle getExtras() {
      Bundle manual = super.getExtras();
      if (manual != null || !isLive()) return manual;
      return reflector(DirectMediaController.class, realController).getExtras();
    }

    @Implementation
    @Override
    protected int getRatingType() {
      int manual = super.getRatingType();
      if (manual != 0 || !isLive()) return manual;
      return reflector(DirectMediaController.class, realController).getRatingType();
    }

    @Implementation
    @Override
    protected MediaController.PlaybackInfo getPlaybackInfo() {
      MediaController.PlaybackInfo manual = super.getPlaybackInfo();
      if (manual != null || !isLive()) return manual;
      return reflector(DirectMediaController.class, realController).getPlaybackInfo();
    }

    @Implementation
    @Override
    protected PendingIntent getSessionActivity() {
      PendingIntent manual = super.getSessionActivity();
      if (manual != null || !isLive()) return manual;
      return reflector(DirectMediaController.class, realController).getSessionActivity();
    }

    @Implementation
    @Override
    protected void registerCallback(MediaController.Callback callback, Handler handler) {
      super.registerCallback(callback, handler);
      if (isLive()) {
        reflector(DirectMediaController.class, realController).registerCallback(callback, handler);
      }
    }

    @Implementation
    @Override
    protected void unregisterCallback(MediaController.Callback callback) {
      super.unregisterCallback(callback);
      if (isLive()) {
        reflector(DirectMediaController.class, realController).unregisterCallback(callback);
      }
    }

    @ForType(MediaController.class)
    interface DirectMediaController {
      @Direct PlaybackState getPlaybackState();
      @Direct MediaMetadata getMetadata();
      @Direct Bundle getExtras();
      @Direct int getRatingType();
      @Direct MediaController.PlaybackInfo getPlaybackInfo();
      @Direct PendingIntent getSessionActivity();
      @Direct void registerCallback(MediaController.Callback callback, Handler handler);
      @Direct void unregisterCallback(MediaController.Callback callback);
    }
  }
}
