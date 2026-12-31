package juloo.keyboard2.bubble;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import androidx.core.content.ContextCompat;
import juloo.keyboard2.HexVoiceInput;
import juloo.keyboard2.R;

/** The floating voice button: a round bubble that turns red while recording. */
final class BubbleView extends View
{
  /** ~25 fps while a session is active: enough for a clearly visible pulse/spinner at tiny cost. */
  private static final long FRAME_MS = 40L;
  private final Paint _circle = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint _ring = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Drawable _mic;
  private final RectF _arcBounds = new RectF();
  private HexVoiceInput.State _state = HexVoiceInput.State.IDLE;
  private float _level;
  private final Runnable _tick = new Runnable()
  {
    @Override
    public void run()
    {
      if (_state == HexVoiceInput.State.IDLE || !isAttachedToWindow())
        return;
      invalidate();
      postOnAnimationDelayed(_tick, FRAME_MS);
    }
  };

  BubbleView(Context context)
  {
    super(context);
    _mic = ContextCompat.getDrawable(context, R.drawable.ic_voice_mic);
    _mic.setTint(Color.WHITE);
    _circle.setStyle(Paint.Style.FILL);
    _ring.setStyle(Paint.Style.STROKE);
    _ring.setStrokeWidth(dp(3));
    _ring.setStrokeCap(Paint.Cap.ROUND);
    _ring.setColor(Color.WHITE);
    setClickable(true);
  }

  void set_state(final HexVoiceInput.State state)
  {
    final HexVoiceInput.State next =
        state == null ? HexVoiceInput.State.IDLE : state;
    if (Looper.myLooper() == Looper.getMainLooper())
      apply_state(next);
    else
      post(() -> apply_state(next));
  }

  private void apply_state(HexVoiceInput.State state)
  {
    _state = state;
    if (state == HexVoiceInput.State.IDLE)
    {
      removeCallbacks(_tick);
    }
    else if (isAttachedToWindow())
    {
      removeCallbacks(_tick);
      postOnAnimationDelayed(_tick, FRAME_MS);
    }
    invalidate();
  }

  void set_level(final float rms)
  {
    final float value = Float.isNaN(rms) ? 0f : Math.max(0f, Math.min(1f, rms));
    if (Looper.myLooper() == Looper.getMainLooper())
      apply_level(value);
    else
      post(() -> apply_level(value));
  }

  private void apply_level(float value)
  {
    _level = value;
    if (_state == HexVoiceInput.State.LISTENING)
      invalidate();
  }

  @Override
  protected void onAttachedToWindow()
  {
    super.onAttachedToWindow();
    if (_state != HexVoiceInput.State.IDLE)
    {
      removeCallbacks(_tick);
      postOnAnimationDelayed(_tick, FRAME_MS);
    }
    invalidate();
  }

  @Override
  protected void onDetachedFromWindow()
  {
    removeCallbacks(_tick);
    super.onDetachedFromWindow();
  }

  @Override
  protected void onDraw(Canvas canvas)
  {
    super.onDraw(canvas);
    int w = getWidth();
    int h = getHeight();
    float cx = w / 2f;
    float cy = h / 2f;
    float base = Math.min(w, h) / 2f - dp(4);
    long now = SystemClock.uptimeMillis();
    int color;
    switch (_state)
    {
      case LISTENING:
        color = 0xFFD32F2F;
        break;
      case CONNECTING:
      case FINISHING:
        color = 0xFF616161;
        break;
      default:
        color = 0xFF1F2937;
        break;
    }
    _circle.setColor(color);
    canvas.drawCircle(cx, cy, base, _circle);
    if (_state == HexVoiceInput.State.LISTENING)
    {
      float max = Math.min(w, h) / 2f - dp(1);
      // Level ring: follows the microphone RMS.
      _ring.setColor(Color.WHITE);
      _ring.setAlpha(120);
      float levelRing = Math.min(max, base + dp(1) + _level * dp(5));
      canvas.drawCircle(cx, cy, levelRing, _ring);
      // Continuous pulse: visible even when the room is silent or no level callback arrives.
      float pulse = (float)(0.5 - 0.5 * Math.cos((now % 900) / 900.0 * 2 * Math.PI));
      float pulseRing = Math.min(max, base + dp(1.5f) + pulse * dp(2.5f));
      _ring.setAlpha((int)(220 - 120 * pulse));
      canvas.drawCircle(cx, cy, pulseRing, _ring);
    }
    else if (_state == HexVoiceInput.State.CONNECTING
        || _state == HexVoiceInput.State.FINISHING)
    {
      // Spinner while the model loads or the transcript is decoded.
      float inset = dp(5);
      _arcBounds.set(inset, inset, w - inset, h - inset);
      _ring.setColor(Color.WHITE);
      _ring.setAlpha(220);
      float angle = (now % 1000) * 360f / 1000f;
      float sweep = _state == HexVoiceInput.State.CONNECTING ? 100f : 220f;
      canvas.drawArc(_arcBounds, angle, sweep, false, _ring);
    }
    int size = (int)(Math.min(w, h) * 0.46f);
    int left = (w - size) / 2;
    int top = (h - size) / 2;
    _mic.setBounds(left, top, left + size, top + size);
    _mic.draw(canvas);
  }

  private float dp(float value)
  {
    return value * getResources().getDisplayMetrics().density;
  }
}
