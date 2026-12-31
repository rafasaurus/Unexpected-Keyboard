package juloo.keyboard2;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import juloo.keyboard2.voice.VoiceLanguageChoice;

/** The voice strip above the keys, in the style of Hex's recording bar: the microphone key at the trailing
 * end turns into ✓ while dictating with ✕ beside it to discard, and the dot waveform's well grows out of
 * it above the keys. */
public final class VoiceBarView extends LinearLayout
{
  public interface Listener
  {
    /** The mic key tapped while idle (start), or the ✓ tapped while active (finish). */
    void onVoiceTap();
    /** The mic key held still: push-to-talk. */
    void onVoiceHoldStart();
    void onVoiceHoldEnd();
    /** The ✕ tapped: discard the dictation. */
    void onVoiceCancel();
    /** The language chip tapped: cycle the recording's language candidates. */
    void onVoiceLanguageTap();
  }

  private static final long HOLD_MS = 350;

  private final DotScopeView _scope;
  private final TextView _lang;
  private final TextView _cancel;
  private final TextView _mark;
  private final TextView _check;
  private final ProgressBar _spinner;
  private final FrameLayout _key;
  private final Runnable _hold = new Runnable()
  {
    @Override
    public void run()
    {
      if (_tracking && !_held && _state == HexVoiceInput.State.IDLE)
      {
        _held = true;
        if (_listener != null)
          _listener.onVoiceHoldStart();
      }
    }
  };

  private Listener _listener;
  private HexVoiceInput.State _state = HexVoiceInput.State.IDLE;
  private boolean _tracking;
  private boolean _held;
  private float _originX;
  private float _originY;
  private ValueAnimator _reveal;

  public VoiceBarView(Context context)
  {
    this(context, null);
  }

  public VoiceBarView(Context context, AttributeSet attrs)
  {
    super(context, attrs);
    setOrientation(HORIZONTAL);
    setGravity(Gravity.CENTER_VERTICAL);
    float density = getResources().getDisplayMetrics().density;
    int ink = resolveColor(R.attr.colorLabel, Color.WHITE);

    _scope = new DotScopeView(context, ink);
    GradientDrawable pill = new GradientDrawable();
    pill.setShape(GradientDrawable.RECTANGLE);
    pill.setCornerRadius(dp(density, 17));
    pill.setColor(Color.argb(30, Color.red(ink), Color.green(ink), Color.blue(ink)));
    _scope.setBackground(pill);
    LinearLayout.LayoutParams scopeParams = new LinearLayout.LayoutParams(0, dp(density, 34), 1f);
    scopeParams.gravity = Gravity.CENTER_VERTICAL;
    scopeParams.leftMargin = dp(density, 12);
    scopeParams.rightMargin = dp(density, 4);
    addView(_scope, scopeParams);

    _lang = new TextView(context);
    _lang.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    _lang.setTypeface(null, Typeface.BOLD);
    _lang.setTextColor(ink);
    _lang.setGravity(Gravity.CENTER);
    _lang.setSingleLine(true);
    _lang.setMinWidth(dp(density, 36));
    _lang.setPadding(dp(density, 8), 0, dp(density, 8), 0);
    GradientDrawable chip = new GradientDrawable();
    chip.setShape(GradientDrawable.RECTANGLE);
    chip.setCornerRadius(dp(density, 13));
    chip.setColor(Color.argb(42, Color.red(ink), Color.green(ink), Color.blue(ink)));
    _lang.setBackground(chip);
    _lang.setClickable(true);
    _lang.setVisibility(GONE);
    _lang.setOnClickListener(new OnClickListener()
    {
      @Override
      public void onClick(View v)
      {
        if (_listener != null)
          _listener.onVoiceLanguageTap();
      }
    });
    LinearLayout.LayoutParams langParams = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, dp(density, 26));
    langParams.gravity = Gravity.CENTER_VERTICAL;
    langParams.rightMargin = dp(density, 4);
    addView(_lang, langParams);

    _cancel = new TextView(context);
    _cancel.setText("\u2715");
    _cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
    _cancel.setTextColor(ink);
    _cancel.setGravity(Gravity.CENTER);
    _cancel.setContentDescription(getResources().getString(R.string.voice_bar_cancel));
    _cancel.setVisibility(GONE);
    _cancel.setOnClickListener(new OnClickListener()
    {
      @Override
      public void onClick(View v)
      {
        if (_listener != null)
          _listener.onVoiceCancel();
      }
    });
    addView(_cancel, new LinearLayout.LayoutParams(dp(density, 40), LayoutParams.MATCH_PARENT));

    _key = new FrameLayout(context);
    _key.setClickable(true);
    _key.setOnClickListener(new OnClickListener()
    {
      @Override
      public void onClick(View v)
      {
        if (_state != HexVoiceInput.State.FINISHING && _listener != null)
          _listener.onVoiceTap();
      }
    });
    _key.setOnTouchListener(new OnTouchListener()
    {
      @Override
      public boolean onTouch(View v, MotionEvent e)
      {
        return onKeyTouch(v, e);
      }
    });

    _mark = new TextView(context);
    _mark.setText("\uE015");
    _mark.setTypeface(Theme.getKeyFont(context));
    _mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
    _mark.setTextColor(ink);
    _mark.setGravity(Gravity.CENTER);
    _mark.setIncludeFontPadding(false);
    _mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    _key.addView(_mark, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

    _check = new TextView(context);
    _check.setText("\u2713");
    _check.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
    _check.setTextColor(ink);
    _check.setGravity(Gravity.CENTER);
    _check.setVisibility(GONE);
    _check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    _key.addView(_check, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

    _spinner = new ProgressBar(context, null, 0, android.R.style.Widget_Material_ProgressBar_Small);
    _spinner.getIndeterminateDrawable().setTint(ink);
    _spinner.setVisibility(GONE);
    _spinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    int spinnerSize = dp(density, 18);
    _key.addView(_spinner, new FrameLayout.LayoutParams(spinnerSize, spinnerSize, Gravity.CENTER));

    addView(_key, new LinearLayout.LayoutParams(dp(density, 43), LayoutParams.MATCH_PARENT));
    update_visuals();
  }

  public void set_listener(Listener listener)
  {
    _listener = listener;
  }

  /** Shows or hides the whole strip, per the "show voice bar" setting. */
  public void set_bar_enabled(boolean enabled)
  {
    setVisibility(enabled ? VISIBLE : GONE);
  }

  public void set_state(HexVoiceInput.State state)
  {
    boolean wasIdle = _state == HexVoiceInput.State.IDLE;
    HexVoiceInput.State previous = _state;
    _state = state;
    if (state == HexVoiceInput.State.IDLE || state == HexVoiceInput.State.CONNECTING)
      _scope.clear();
    if (state == HexVoiceInput.State.IDLE)
    {
      _lang.setText("");
      _lang.setAlpha(1f);
    }
    update_visuals();
    if (wasIdle != (state == HexVoiceInput.State.IDLE))
      show_idle(state == HexVoiceInput.State.IDLE);
    if (state == HexVoiceInput.State.LISTENING && previous != HexVoiceInput.State.LISTENING)
      performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
  }

  /** Updates the language chip ("HY", "EN", "AUTO"; ellipsis while detection is pending). */
  public void set_language(String language, boolean pending)
  {
    String label = VoiceLanguageChoice.label(language, pending);
    _lang.setText(label);
    _lang.setAlpha(pending ? 0.65f : 1f);
    _lang.setContentDescription(getResources().getString(R.string.voice_bar_language, label));
  }

  /** Feeds the latest capture frame's RMS level to the waveform. */
  public void push_level(float rms)
  {
    if (_state == HexVoiceInput.State.LISTENING)
      _scope.push(rms);
  }

  /** Idle: the mic only. Dictating: the well grows out of the key, leftwards, with ✕ beside ✓. */
  private void show_idle(boolean idle)
  {
    if (_reveal != null)
    {
      _reveal.cancel();
      _reveal = null;
    }
    _scope.setClipBounds(null);
    _cancel.setAlpha(1f);
    if (idle)
      return;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        && !ValueAnimator.areAnimatorsEnabled())
      return;
    _cancel.setAlpha(0f);
    _reveal = ValueAnimator.ofFloat(0f, 1f);
    _reveal.setDuration(240);
    _reveal.setInterpolator(new DecelerateInterpolator());
    _reveal.addUpdateListener(animation -> {
      float f = (float)animation.getAnimatedValue();
      int w = _scope.getWidth();
      if (w > 0)
        _scope.setClipBounds(new Rect(
            (int)(w * (1f - f)), 0, w, _scope.getHeight()));
      _cancel.setAlpha(f);
    });
    _reveal.addListener(new AnimatorListenerAdapter()
    {
      @Override
      public void onAnimationEnd(Animator animation)
      {
        if (_reveal == animation)
        {
          _scope.setClipBounds(null);
          _cancel.setAlpha(1f);
          _reveal = null;
        }
      }
    });
    _reveal.start();
  }

  private void update_visuals()
  {
    _scope.setVisibility(_state == HexVoiceInput.State.IDLE ? INVISIBLE : VISIBLE);
    _lang.setVisibility(_state == HexVoiceInput.State.IDLE ? GONE : VISIBLE);
    _cancel.setVisibility(_state == HexVoiceInput.State.IDLE ? GONE : VISIBLE);
    _mark.setVisibility(_state == HexVoiceInput.State.IDLE ? VISIBLE : GONE);
    _check.setVisibility(_state == HexVoiceInput.State.LISTENING ? VISIBLE : GONE);
    _spinner.setVisibility(_state == HexVoiceInput.State.CONNECTING
        || _state == HexVoiceInput.State.FINISHING ? VISIBLE : GONE);
    _scope.setAlpha(_state == HexVoiceInput.State.CONNECTING ? 0.45f : 1f);
    int description;
    switch (_state)
    {
      case IDLE:
        description = R.string.voice_bar_start;
        break;
      case CONNECTING:
        description = R.string.voice_bar_preparing;
        break;
      case FINISHING:
        description = R.string.voice_bar_transcribing;
        break;
      default:
        description = R.string.voice_bar_finish;
        break;
    }
    _key.setContentDescription(getResources().getString(description));
  }

  private boolean onKeyTouch(View v, MotionEvent e)
  {
    switch (e.getActionMasked())
    {
      case MotionEvent.ACTION_DOWN:
        _tracking = true;
        _held = false;
        _originX = e.getX();
        _originY = e.getY();
        v.setPressed(true);
        if (_state == HexVoiceInput.State.IDLE)
          postDelayed(_hold, HOLD_MS);
        return true;
      case MotionEvent.ACTION_MOVE:
        if (_tracking && !_held)
        {
          int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
          if (Math.abs(e.getX() - _originX) > slop
              || Math.abs(e.getY() - _originY) > slop)
          {
            _tracking = false;
            v.setPressed(false);
            removeCallbacks(_hold);
          }
        }
        return true;
      case MotionEvent.ACTION_UP:
        removeCallbacks(_hold);
        v.setPressed(false);
        boolean held = _held;
        boolean tracking = _tracking;
        _held = false;
        _tracking = false;
        if (held)
        {
          if (_listener != null)
            _listener.onVoiceHoldEnd();
        }
        else if (tracking && (_state == HexVoiceInput.State.IDLE
            || _state == HexVoiceInput.State.CONNECTING
            || _state == HexVoiceInput.State.LISTENING))
        {
          v.performClick();
        }
        return true;
      case MotionEvent.ACTION_CANCEL:
        removeCallbacks(_hold);
        v.setPressed(false);
        boolean wasHeld = _held;
        _held = false;
        _tracking = false;
        if (wasHeld && _listener != null)
          _listener.onVoiceCancel();
        return true;
      default:
        return true;
    }
  }

  @Override
  protected void onDetachedFromWindow()
  {
    removeCallbacks(_hold);
    _tracking = false;
    _held = false;
    if (_reveal != null)
    {
      _reveal.cancel();
      _reveal = null;
    }
    _scope.setClipBounds(null);
    super.onDetachedFromWindow();
  }

  private int resolveColor(int attr, int fallback)
  {
    TypedValue value = new TypedValue();
    if (getContext().getTheme().resolveAttribute(attr, value, true)
        && value.type >= TypedValue.TYPE_FIRST_COLOR_INT
        && value.type <= TypedValue.TYPE_LAST_COLOR_INT)
      return value.data;
    return fallback;
  }

  private static int dp(float density, float value)
  {
    return Math.round(value * density);
  }

  /** The recording bar's dot waveform: the latest levels, scrolling right to left. */
  private static final class DotScopeView extends View
  {
    private static final int LEVELS = 66;

    private final float[] _levels = new float[LEVELS];
    private final Paint _paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float _step;
    private final float _radius;
    private int _tick = 0;

    DotScopeView(Context context, int ink)
    {
      super(context);
      _paint.setColor(ink);
      float density = context.getResources().getDisplayMetrics().density;
      _step = density * 5f;
      _radius = density * .95f;
    }

    void clear()
    {
      _tick = 0;
      for (int i = 0; i < LEVELS; i++)
        _levels[i] = 0f;
      invalidate();
    }

    void push(float rms)
    {
      System.arraycopy(_levels, 1, _levels, 0, LEVELS - 1);
      _levels[LEVELS - 1] = Math.min(
          Math.max((float)Math.sqrt(Math.max(rms, 0f)) * 3.2f, 0f), 1f);
      _tick++;
      invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas)
    {
      float width = getWidth();
      float height = getHeight();
      if (width <= 0 || height <= 0)
        return;
      int columns = Math.max((int)(width / _step), 1);
      float middle = height / 2f;
      for (int x = 0; x < columns; x++)
      {
        // Right-aligned: the last column shows the newest level.
        int index = columns >= LEVELS
            ? x * LEVELS / columns
            : LEVELS - columns + x;
        float level = _levels[Math.min(index, LEVELS - 1)];
        float wave = level * (float)Math.sin((x + _tick) * .55f) * 2.65f;
        float cx = (x + .5f) * width / columns;
        for (int y = -3; y <= 3; y++)
        {
          float edge = Math.max(0f, Math.min(1f, 1f - Math.abs(y - wave)));
          _paint.setAlpha((int)(26 + 220 * edge));
          canvas.drawCircle(cx, middle + y * _step * .72f, _radius, _paint);
        }
      }
    }
  }
}
