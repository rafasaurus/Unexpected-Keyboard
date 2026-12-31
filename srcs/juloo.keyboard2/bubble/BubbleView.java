package juloo.keyboard2.bubble;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.view.View;
import androidx.core.content.ContextCompat;
import juloo.keyboard2.HexVoiceInput;
import juloo.keyboard2.R;

/** The floating voice button: a round bubble that turns red while recording. */
final class BubbleView extends View
{
  private final Paint _circle = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint _ring = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Drawable _mic;
  private HexVoiceInput.State _state = HexVoiceInput.State.IDLE;
  private float _level;

  BubbleView(Context context)
  {
    super(context);
    _mic = ContextCompat.getDrawable(context, R.drawable.ic_voice_mic);
    _mic.setTint(Color.WHITE);
    _circle.setStyle(Paint.Style.FILL);
    _ring.setStyle(Paint.Style.STROKE);
    _ring.setStrokeWidth(dp(3));
    _ring.setColor(Color.WHITE);
  }

  void set_state(HexVoiceInput.State state)
  {
    _state = state;
    invalidate();
  }

  void set_level(float rms)
  {
    _level = Math.max(0f, Math.min(1f, rms));
    invalidate();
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
      float ring = base + dp(1) + _level * dp(6);
      _ring.setAlpha(140);
      canvas.drawCircle(cx, cy, Math.min(ring, Math.min(w, h) / 2f - dp(1)), _ring);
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
