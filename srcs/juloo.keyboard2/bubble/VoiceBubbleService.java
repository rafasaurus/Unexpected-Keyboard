package juloo.keyboard2.bubble;

import android.animation.ValueAnimator;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.inputmethod.InputConnection;
import android.view.animation.DecelerateInterpolator;
import android.widget.Toast;
import androidx.core.content.ContextCompat;
import java.util.HashSet;
import java.util.Set;
import juloo.keyboard2.DirectBootAwarePreferences;
import juloo.keyboard2.HexVoiceInput;
import juloo.keyboard2.Keyboard2;
import juloo.keyboard2.R;
import juloo.keyboard2.voice.TinyAsrEngine;

/** An experimental floating microphone bubble that dictates over other apps and keyboards. The
    transcript is committed through the bound keyboard's InputConnection when available, else
    inserted into the focused text field through VoiceBubbleAccessibilityService. */
public final class VoiceBubbleService extends Service implements HexVoiceInput.Host
{
  private static final String TAG = "Unexpected/VoiceBubble";
  private static final String CHANNEL_ID = "voice_bubble";
  private static final int NOTIFICATION_ID = 2;
  public static final String ACTION_STOP = "juloo.keyboard2.bubble.STOP";
  private static final String POS_PREFS = "voice_bubble";
  private static volatile VoiceBubbleService _instance;

  private Handler _mainHandler;
  private WindowManager _window;
  private BubbleView _bubble;
  private WindowManager.LayoutParams _params;
  private HexVoiceInput _input;
  private float _downRawX;
  private float _downRawY;
  private int _downParamsX;
  private int _downParamsY;
  private int _touchSlop;
  private boolean _dragging;
  private boolean _added;
  private boolean _foreground;
  private boolean _textFieldFocused = true;
  private HexVoiceInput.State _lastState = HexVoiceInput.State.IDLE;
  private volatile boolean _destroyed;
  private ValueAnimator _snap;
  private String _targetPackage;
  private android.view.accessibility.AccessibilityNodeInfo _targetNode;

  public static void start(Context context)
  {
    Log.i(TAG, "start requested");
    Intent intent = new Intent(context, VoiceBubbleService.class);
    if (Build.VERSION.SDK_INT >= 26)
      context.startForegroundService(intent);
    else
      context.startService(intent);
  }

  public static void stop(Context context)
  {
    Log.i(TAG, "stop requested");
    context.stopService(new Intent(context, VoiceBubbleService.class));
  }

  @Override
  public void onCreate()
  {
    super.onCreate();
    _mainHandler = new Handler(Looper.getMainLooper());
    _instance = this;
    boolean hasMic = hasMicPermission();
    boolean hasOverlay = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this);
    Log.i(TAG, "onCreate sdk=" + Build.VERSION.SDK_INT + " mic=" + hasMic
        + " overlay=" + hasOverlay);
    if (!hasMic)
    {
      Log.w(TAG, "onCreate: RECORD_AUDIO permission missing; stopping");
      Toast.makeText(this, R.string.toast_voice_permission_denied,
          Toast.LENGTH_LONG).show();
      // Still satisfy startForegroundService() before stopping so the system does not
      // treat the start as a missed startForeground() call.
      try
      {
        startForegroundQuietly(false);
      }
      catch (RuntimeException e)
      {
        Log.w(TAG, "Cannot start foreground service without microphone permission", e);
      }
      stopSelf();
      return;
    }
    try
    {
      startForegroundQuietly(true);
      Log.i(TAG, "foreground service started");
    }
    catch (RuntimeException e)
    {
      Log.w(TAG, "Cannot start foreground service", e);
      Toast.makeText(this, getString(R.string.toast_voice_input_failed,
          e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage())),
          Toast.LENGTH_LONG).show();
      stopSelf();
      return;
    }
    if (!hasOverlay)
    {
      Log.w(TAG, "onCreate: overlay permission missing; stopping");
      Toast.makeText(this, R.string.toast_voice_bubble_no_overlay, Toast.LENGTH_LONG).show();
      stopSelf();
      return;
    }
    _input = new HexVoiceInput(this, this);
    _window = (WindowManager)getSystemService(WINDOW_SERVICE);
    _bubble = new BubbleView(this);
    _touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
    int size = dp(56);
    _params = new WindowManager.LayoutParams(size, size,
        Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT);
    _params.gravity = Gravity.TOP | Gravity.START;
    SharedPreferences saved = getSharedPreferences(POS_PREFS, MODE_PRIVATE);
    int screenWidth = getResources().getDisplayMetrics().widthPixels;
    _params.x = saved.getInt("x", Math.max(0, screenWidth - size));
    _params.y = saved.getInt("y", dp(260));
    _bubble.setOnClickListener(v -> {
      Log.i(TAG, "bubble clicked -> toggle");
      toggle();
    });
    _bubble.setOnTouchListener(this::onBubbleTouch);
    // Only show the bubble while an editable field has input focus. When the accessibility
    // service is not connected queryTextFieldFocus() returns true (always-visible fallback).
    boolean focused = VoiceBubbleAccessibilityService.queryTextFieldFocus();
    applyTextFieldFocus(focused);
  }

  private void runOnMain(Runnable action)
  {
    if (Looper.myLooper() == Looper.getMainLooper())
      action.run();
    else if (_mainHandler != null)
      _mainHandler.post(action);
  }

  /** Called by VoiceBubbleAccessibilityService when editable input focus appears/disappears. */
  public static void onTextFieldFocusChanged(final boolean focused)
  {
    final VoiceBubbleService service = _instance;
    if (service == null)
      return;
    service.runOnMain(() -> service.applyTextFieldFocus(focused));
  }

  /** Re-evaluates focus (e.g. when the accessibility service is enabled/disabled). */
  public static void refreshBubbleVisibility()
  {
    final VoiceBubbleService service = _instance;
    if (service == null)
      return;
    service.runOnMain(() -> {
      boolean focused = VoiceBubbleAccessibilityService.queryTextFieldFocus();
      service.applyTextFieldFocus(focused);
    });
  }

  private void applyTextFieldFocus(boolean focused)
  {
    if (_destroyed)
      return;
    _textFieldFocused = focused;
    boolean recording = isRecordingActive();
    // Visible and active only while a text field is focused (or a recording is running).
    boolean show = focused || recording;
    updateBubbleVisibility(show);
    if (!show)
      setActive(false);
    else if (!_foreground && _bubble != null)
    {
      // Wait until the overlay has actually been laid out/visible before asking for foreground.
      _bubble.post(() -> {
        if (!_destroyed && _textFieldFocused)
          setActive(true);
      });
    }
  }

  /** Voice bubble active state: foreground + notification only while it can be used; otherwise the
      service stays idle without a notification. */
  private void setActive(boolean active)
  {
    if (_destroyed || active == _foreground)
      return;
    if (active)
    {
      try
      {
        startForegroundQuietly(true);
        _foreground = true;
      }
      catch (RuntimeException e)
      {
        Log.w(TAG, "Cannot become active from background", e);
      }
    }
    else
    {
      if (Build.VERSION.SDK_INT >= 24)
        stopForeground(STOP_FOREGROUND_REMOVE);
      else
        stopForeground(true);
      _foreground = false;
      Log.i(TAG, "bubble inactive");
    }
  }

  private boolean isRecordingActive()
  {
    return _lastState != HexVoiceInput.State.IDLE
        || (_input != null && _input.isActive());
  }

  private void updateBubbleVisibility(boolean visible)
  {
    if (_destroyed || _window == null || _bubble == null || _params == null)
      return;
    if (visible)
    {
      if (_added)
        return;
      clampToScreen();
      try
      {
        _window.addView(_bubble, _params);
        _added = true;
      }
      catch (RuntimeException e)
      {
        Log.w(TAG, "Cannot show bubble", e);
      }
    }
    else
    {
      cancelSnap();
      if (!_added)
        return;
      try
      {
        _window.removeView(_bubble);
        _added = false;
      }
      catch (RuntimeException e)
      {
        Log.w(TAG, "Cannot hide bubble", e);
      }
    }
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId)
  {
    if (intent != null && ACTION_STOP.equals(intent.getAction()))
    {
      // Stopping from the notification also unchecks the setting.
      try
      {
        PreferenceManager.getDefaultSharedPreferences(this).edit()
            .putBoolean("voice_bubble", false).apply();
      }
      catch (RuntimeException ignored)
      {
      }
      stopSelf();
      return START_NOT_STICKY;
    }
    return START_STICKY;
  }

  @Override
  public void onDestroy()
  {
    _destroyed = true;
    cancelSnap();
    if (_instance == this)
      _instance = null;
    if (_input != null)
    {
      _input.shutdown();
      _input = null;
    }
    if (_added && _window != null && _bubble != null)
    {
      try
      {
        _window.removeView(_bubble);
      }
      catch (RuntimeException e)
      {
        Log.w(TAG, "Cannot remove bubble", e);
      }
    }
    _added = false;
    _window = null;
    _bubble = null;
    _params = null;
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent)
  {
    return null;
  }

  private boolean hasMicPermission()
  {
    return ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
        == PackageManager.PERMISSION_GRANTED;
  }

  private void startForegroundQuietly(boolean withMicrophone)
  {
    NotificationManager nm = (NotificationManager)getSystemService(NOTIFICATION_SERVICE);
    if (Build.VERSION.SDK_INT >= 26 && nm != null)
    {
      NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
          getString(R.string.voice_bubble_notification_channel),
          NotificationManager.IMPORTANCE_LOW);
      nm.createNotificationChannel(channel);
    }
    int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
    if (Build.VERSION.SDK_INT >= 23)
      pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
    PendingIntent stop = PendingIntent.getService(this, 0,
        new Intent(this, VoiceBubbleService.class).setAction(ACTION_STOP), pendingFlags);
    Notification.Builder builder = Build.VERSION.SDK_INT >= 26
        ? new Notification.Builder(this, CHANNEL_ID)
        : new Notification.Builder(this);
    Notification notification = builder
        .setContentTitle(getString(R.string.voice_bubble_notification_title))
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .addAction(0, getString(R.string.voice_bubble_notification_stop), stop)
        .setOngoing(true)
        .build();
    if (Build.VERSION.SDK_INT >= 29)
    {
      int type = withMicrophone
          ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0;
      startForeground(NOTIFICATION_ID, notification, type);
    }
    else
    {
      startForeground(NOTIFICATION_ID, notification);
    }
    _foreground = true;
  }

  private boolean onBubbleTouch(View v, MotionEvent event)
  {
    switch (event.getActionMasked())
    {
      case MotionEvent.ACTION_DOWN:
        cancelSnap();
        _downRawX = event.getRawX();
        _downRawY = event.getRawY();
        _downParamsX = _params.x;
        _downParamsY = _params.y;
        _dragging = false;
        return true;
      case MotionEvent.ACTION_MOVE:
        float dx = event.getRawX() - _downRawX;
        float dy = event.getRawY() - _downRawY;
        if (!_dragging && Math.hypot(dx, dy) > _touchSlop)
          _dragging = true;
        if (_dragging)
        {
          _params.x = _downParamsX + Math.round(dx);
          _params.y = _downParamsY + Math.round(dy);
          try
          {
            _window.updateViewLayout(_bubble, _params);
          }
          catch (RuntimeException e)
          {
            Log.w(TAG, "Cannot move bubble", e);
          }
        }
        return true;
      case MotionEvent.ACTION_UP:
        if (_dragging)
          snapToEdge();
        else
          v.performClick();
        _dragging = false;
        return true;
      case MotionEvent.ACTION_CANCEL:
        _dragging = false;
        clampToScreen();
        if (_added && _window != null)
        {
          try
          {
            _window.updateViewLayout(_bubble, _params);
          }
          catch (RuntimeException ignored)
          {
          }
        }
        savePosition();
        return true;
      default:
        return false;
    }
  }

  private void savePosition()
  {
    getSharedPreferences(POS_PREFS, MODE_PRIVATE).edit()
        .putInt("x", _params.x).putInt("y", _params.y).apply();
  }

  private void clampToScreen()
  {
    int w = getResources().getDisplayMetrics().widthPixels;
    int h = getResources().getDisplayMetrics().heightPixels;
    int size = _params.width;
    _params.x = Math.max(0, Math.min(_params.x, Math.max(0, w - size)));
    _params.y = Math.max(0, Math.min(_params.y, Math.max(0, h - size)));
  }

  private void cancelSnap()
  {
    ValueAnimator snap = _snap;
    _snap = null;
    if (snap != null)
      snap.cancel();
  }

  /** Animates the bubble to the nearest vertical screen edge (left or right wall). */
  private void snapToEdge()
  {
    if (_window == null || _bubble == null || _params == null)
      return;
    int w = getResources().getDisplayMetrics().widthPixels;
    int size = _params.width;
    int centerX = _params.x + size / 2;
    int targetX = centerX < w / 2 ? 0 : Math.max(0, w - size);
    clampToScreen();
    int startX = _params.x;
    cancelSnap();
    if (startX == targetX)
    {
      try
      {
        _window.updateViewLayout(_bubble, _params);
      }
      catch (RuntimeException ignored)
      {
      }
      savePosition();
      return;
    }
    ValueAnimator animator = ValueAnimator.ofInt(startX, targetX);
    animator.setDuration(220L);
    animator.setInterpolator(new DecelerateInterpolator());
    animator.addUpdateListener(a -> {
      if (_params == null || _window == null || _bubble == null || _destroyed || !_added)
        return;
      _params.x = (Integer)a.getAnimatedValue();
      try
      {
        _window.updateViewLayout(_bubble, _params);
      }
      catch (RuntimeException ignored)
      {
      }
    });
    animator.addListener(new android.animation.AnimatorListenerAdapter()
    {
      @Override
      public void onAnimationEnd(android.animation.Animator animation)
      {
        if (_snap != animation)
          return; // cancelled by a new touch: keep the current position
        _snap = null;
        if (_params != null)
        {
          _params.x = targetX;
          savePosition();
        }
      }
    });
    _snap = animator;
    animator.start();
  }

  private void toggle()
  {
    if (_input == null)
    {
      Log.w(TAG, "toggle: voice input not initialized");
      return;
    }
    if (_input.isActive())
    {
      Log.i(TAG, "toggle: stopping active session");
      _input.stop();
      return;
    }
    if (!hasMicPermission())
    {
      Log.w(TAG, "toggle: RECORD_AUDIO permission missing");
      Toast.makeText(this, R.string.toast_voice_permission_denied,
          Toast.LENGTH_LONG).show();
      return;
    }
    if (!_foreground)
    {
      try
      {
        startForegroundQuietly(true);
        _foreground = true;
      }
      catch (RuntimeException e)
      {
        Log.w(TAG, "toggle: cannot enter foreground", e);
        Toast.makeText(this, getString(R.string.toast_voice_input_failed,
            e.getClass().getSimpleName()), Toast.LENGTH_LONG).show();
        return;
      }
    }
    _targetPackage = VoiceBubbleAccessibilityService.focusedPackage();
    _targetNode = VoiceBubbleAccessibilityService.captureTarget();
    String language = languageSpec();
    boolean streaming = streaming();
    try
    {
      _input.start(language, streaming);
    }
    catch (SecurityException e)
    {
      Log.w(TAG, "toggle: microphone permission denied", e);
      Toast.makeText(this, R.string.toast_voice_permission_denied,
          Toast.LENGTH_LONG).show();
    }
    catch (RuntimeException | LinkageError e)
    {
      Log.e(TAG, "toggle: could not start voice input", e);
      String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      Toast.makeText(this, getString(R.string.toast_voice_input_failed, message),
          Toast.LENGTH_LONG).show();
    }
  }

  /** The chosen "Languages I speak" as an automatic (non-layout) spec; layout mode does not apply
      to other keyboards. */
  private String languageSpec()
  {
    SharedPreferences prefs = DirectBootAwarePreferences.get_shared_preferences(this);
    Set<String> chosen = prefs.getStringSet("voice_languages", null);
    if (chosen == null)
    {
      chosen = new HashSet<String>();
      for (String code : getResources().getStringArray(R.array.pref_voice_languages_default))
        chosen.add(code);
    }
    StringBuilder spec = new StringBuilder();
    for (String code : TinyAsrEngine.LANGUAGES)
      if (chosen.isEmpty() || chosen.contains(code))
        appendCode(spec, code);
    if (spec.length() == 0)
      for (String code : TinyAsrEngine.LANGUAGES)
        appendCode(spec, code);
    return spec.toString();
  }

  private static void appendCode(StringBuilder spec, String code)
  {
    if (spec.length() > 0)
      spec.append(',');
    spec.append(code);
  }

  private boolean streaming()
  {
    return DirectBootAwarePreferences.get_shared_preferences(this)
        .getBoolean("voice_streaming", false);
  }

  private int dp(int value)
  {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }

  @Override
  public InputConnection getCurrentInputConnection()
  {
    return null;
  }

  @Override
  public void onVoiceStateChanged(final HexVoiceInput.State state)
  {
    if (_destroyed)
      return;
    _lastState = state;
    if (_bubble != null)
    {
      if (Looper.myLooper() == Looper.getMainLooper())
        _bubble.set_state(state);
      else
        _bubble.post(() -> _bubble.set_state(state));
    }
    if (state == HexVoiceInput.State.IDLE)
    {
      _targetPackage = null;
      _targetNode = null;
      // Session ended: re-evaluate input focus and hide the bubble if no text field is focused.
      _textFieldFocused = VoiceBubbleAccessibilityService.queryTextFieldFocus();
      applyTextFieldFocus(_textFieldFocused);
    }
    else
    {
      setActive(true);
      // Keep the bubble visible while connecting/listening/finishing.
      if (!_added)
        updateBubbleVisibility(true);
    }
  }

  @Override
  public void onVoiceFailure(String message)
  {
    if (_destroyed)
      return;
    Toast.makeText(this, getString(R.string.toast_voice_input_failed, message),
        Toast.LENGTH_LONG).show();
  }

  @Override
  public void onVoiceLevel(float rms)
  {
    if (!_destroyed && _bubble != null)
      _bubble.set_level(rms);
  }

  @Override
  public void onVoiceComposing(String text)
  {
  }

  @Override
  public void onVoiceLanguage(String language, boolean pending)
  {
  }

  @Override
  public void onVoiceLimitWarning(int secondsRemaining)
  {
    if (_destroyed)
      return;
    Toast.makeText(this, getString(R.string.toast_voice_limit_warning, secondsRemaining),
        Toast.LENGTH_SHORT).show();
  }

  @Override
  public void onVoiceText(String text)
  {
    if (_destroyed || text == null || text.isEmpty())
      return;
    // The field/app that was focused when dictation started must still be focused at the end.
    String expected = _targetPackage;
    if (expected != null && VoiceBubbleAccessibilityService.isConnected()
        && !expected.equals(VoiceBubbleAccessibilityService.focusedPackage()))
    {
      Toast.makeText(this, R.string.toast_voice_bubble_insert_failed, Toast.LENGTH_LONG).show();
      return;
    }
    if (Keyboard2.commitTextToActiveField(text, expected))
      return;
    if (VoiceBubbleAccessibilityService.insertText(text, _targetNode))
      return;
    Toast.makeText(this, VoiceBubbleAccessibilityService.isConnected()
        ? R.string.toast_voice_bubble_insert_failed
        : R.string.toast_voice_bubble_accessibility_needed, Toast.LENGTH_LONG).show();
  }
}
