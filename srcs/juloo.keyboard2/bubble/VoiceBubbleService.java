package juloo.keyboard2.bubble;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputConnection;
import android.widget.Toast;
import androidx.core.content.ContextCompat;
import java.util.HashSet;
import java.util.Set;
import juloo.keyboard2.DirectBootAwarePreferences;
import juloo.keyboard2.HexVoiceInput;
import juloo.keyboard2.R;
import juloo.keyboard2.voice.TinyAsrEngine;

/** An experimental floating microphone bubble that dictates over other apps and keyboards. The
    transcript goes into the focused text field through VoiceBubbleAccessibilityService, or to the
    clipboard when that service is not enabled. */
public final class VoiceBubbleService extends Service implements HexVoiceInput.Host
{
  private static final String TAG = "Unexpected/VoiceBubble";
  private static final String CHANNEL_ID = "voice_bubble";
  private static final int NOTIFICATION_ID = 2;
  public static final String ACTION_STOP = "juloo.keyboard2.bubble.STOP";
  private static final String POS_PREFS = "voice_bubble";

  private WindowManager _window;
  private BubbleView _bubble;
  private WindowManager.LayoutParams _params;
  private HexVoiceInput _input;
  private float _downRawX;
  private float _downRawY;
  private int _downParamsX;
  private int _downParamsY;
  private boolean _dragging;
  private boolean _added;

  public static void start(Context context)
  {
    Intent intent = new Intent(context, VoiceBubbleService.class);
    if (Build.VERSION.SDK_INT >= 26)
      context.startForegroundService(intent);
    else
      context.startService(intent);
  }

  public static void stop(Context context)
  {
    context.stopService(new Intent(context, VoiceBubbleService.class));
  }

  @Override
  public void onCreate()
  {
    super.onCreate();
    try
    {
      startForegroundQuietly();
    }
    catch (RuntimeException e)
    {
      Log.w(TAG, "Cannot start foreground service", e);
      stopSelf();
      return;
    }
    if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this))
    {
      Toast.makeText(this, R.string.toast_voice_bubble_no_overlay, Toast.LENGTH_LONG).show();
      stopSelf();
      return;
    }
    _input = new HexVoiceInput(this, this);
    _window = (WindowManager)getSystemService(WINDOW_SERVICE);
    _bubble = new BubbleView(this);
    int size = dp(56);
    _params = new WindowManager.LayoutParams(size, size,
        Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
    _params.gravity = Gravity.TOP | Gravity.START;
    SharedPreferences saved = getSharedPreferences(POS_PREFS, MODE_PRIVATE);
    int screenWidth = getResources().getDisplayMetrics().widthPixels;
    _params.x = saved.getInt("x", Math.max(0, screenWidth - size - dp(12)));
    _params.y = saved.getInt("y", dp(260));
    _bubble.setOnTouchListener(this::onBubbleTouch);
    try
    {
      _window.addView(_bubble, _params);
      _added = true;
    }
    catch (RuntimeException e)
    {
      Log.w(TAG, "Cannot add bubble", e);
      stopSelf();
    }
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId)
  {
    if (intent != null && ACTION_STOP.equals(intent.getAction()))
    {
      stopSelf();
      return START_NOT_STICKY;
    }
    return START_STICKY;
  }

  @Override
  public void onDestroy()
  {
    if (_input != null)
      _input.shutdown();
    if (_added && _window != null && _bubble != null)
    {
      try
      {
        _window.removeView(_bubble);
      }
      catch (RuntimeException ignored)
      {
      }
    }
    _added = false;
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent)
  {
    return null;
  }

  private void startForegroundQuietly()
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
      startForeground(NOTIFICATION_ID, notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
    else
      startForeground(NOTIFICATION_ID, notification);
  }

  private boolean onBubbleTouch(View v, MotionEvent event)
  {
    switch (event.getActionMasked())
    {
      case MotionEvent.ACTION_DOWN:
        _downRawX = event.getRawX();
        _downRawY = event.getRawY();
        _downParamsX = _params.x;
        _downParamsY = _params.y;
        _dragging = false;
        return true;
      case MotionEvent.ACTION_MOVE:
        float dx = event.getRawX() - _downRawX;
        float dy = event.getRawY() - _downRawY;
        if (!_dragging && Math.hypot(dx, dy) > dp(8))
          _dragging = true;
        if (_dragging)
        {
          _params.x = _downParamsX + Math.round(dx);
          _params.y = _downParamsY + Math.round(dy);
          try
          {
            _window.updateViewLayout(_bubble, _params);
          }
          catch (RuntimeException ignored)
          {
          }
        }
        return true;
      case MotionEvent.ACTION_UP:
        if (_dragging)
          savePosition();
        else
          toggle();
        _dragging = false;
        return true;
      case MotionEvent.ACTION_CANCEL:
        _dragging = false;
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

  private void toggle()
  {
    if (_input.isActive())
    {
      _input.stop();
      return;
    }
    try
    {
      _input.start(languageSpec(), streaming());
    }
    catch (SecurityException e)
    {
      Toast.makeText(this, R.string.toast_voice_permission_denied,
          Toast.LENGTH_SHORT).show();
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
  public void onVoiceStateChanged(HexVoiceInput.State state)
  {
    if (_bubble != null)
      _bubble.set_state(state);
  }

  @Override
  public void onVoiceFailure(String message)
  {
    Toast.makeText(this, getString(R.string.toast_voice_input_failed, message),
        Toast.LENGTH_SHORT).show();
  }

  @Override
  public void onVoiceLevel(float rms)
  {
    if (_bubble != null)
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
    Toast.makeText(this, getString(R.string.toast_voice_limit_warning, secondsRemaining),
        Toast.LENGTH_SHORT).show();
  }

  @Override
  public void onVoiceText(String text)
  {
    if (VoiceBubbleAccessibilityService.insertText(text))
      return;
    ClipboardManager clipboard = (ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
    boolean copied = false;
    if (clipboard != null)
    {
      try
      {
        clipboard.setPrimaryClip(ClipData.newPlainText(
            getString(R.string.voice_bubble_clip_label), text));
        copied = true;
      }
      catch (RuntimeException ignored)
      {
      }
    }
    Toast.makeText(this, copied ? R.string.toast_voice_bubble_copied
        : R.string.toast_voice_bubble_insert_failed, Toast.LENGTH_LONG).show();
  }
}
