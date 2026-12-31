package juloo.keyboard2;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build.VERSION;
import android.os.Handler;
import android.os.IBinder;
import android.text.InputType;
import android.util.Log;
import android.util.LogPrinter;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import androidx.core.content.ContextCompat;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import juloo.cdict.Cdict;
import juloo.keyboard2.dict.Dictionaries;
import juloo.keyboard2.dict.DictionariesActivity;
import juloo.keyboard2.prefs.LayoutsPreference;
import juloo.keyboard2.suggestions.CandidatesView;
import juloo.keyboard2.suggestions.Suggestions;

public class Keyboard2 extends InputMethodService
  implements SharedPreferences.OnSharedPreferenceChangeListener
{
  /** The bound IME instance, used by the floating voice bubble as a text insertion fallback. */
  private static volatile Keyboard2 _instance;

  /** The view containing the keyboard and candidates view. */
  private ViewGroup _keyboard_container_view;
  private Keyboard2View _keyboard_layout_view;
  private CandidatesView _candidates_view;
  private VoiceBarView _voice_bar;
  private HexVoiceInput.State _voice_state = HexVoiceInput.State.IDLE;
  private Suggestions _suggestions;
  private KeyEventHandler _keyeventhandler;
  /** If not 'null', the layout to use instead of [_config.current_layout]. */
  private KeyboardData _currentSpecialLayout;
  /** Layout associated with the currently selected locale. Not 'null'. */
  private KeyboardData _localeTextLayout;
  /** Installed and current locales. */
  private Dictionaries _dictionaries;
  private ViewGroup _emojiPane = null;
  private ViewGroup _clipboard_pane = null;
  private Handler _handler;
  private HexVoiceInput _hexVoiceInput;
  private boolean _startVoiceAfterPermission;
  private boolean _voicePushToTalkActive;
  private boolean _voiceComposing;
  private Toast _voiceStateToast;

  private Config _config;

  private FoldStateTracker _foldStateTracker;

  /** Layout currently visible before it has been modified. */
  KeyboardData current_layout_unmodified()
  {
    if (_currentSpecialLayout != null)
      return _currentSpecialLayout;
    KeyboardData layout = null;
    int layout_i = _config.get_current_layout();
    if (layout_i >= _config.layouts.size())
      layout_i = 0;
    if (layout_i < _config.layouts.size())
      layout = _config.layouts.get(layout_i);
    if (layout == null)
      layout = _localeTextLayout;
    return layout;
  }

  /** Layout currently visible. */
  KeyboardData current_layout()
  {
    if (_currentSpecialLayout != null)
      return _currentSpecialLayout;
    return LayoutModifier.modify_layout(current_layout_unmodified());
  }

  void setTextLayout(int l)
  {
    _config.set_current_layout(l);
    _currentSpecialLayout = null;
    _keyboard_layout_view.setKeyboard(current_layout());
  }

  void incrTextLayout(int delta)
  {
    int s = _config.layouts.size();
    setTextLayout((_config.get_current_layout() + delta + s) % s);
  }

  void setSpecialLayout(KeyboardData l)
  {
    _currentSpecialLayout = l;
    _keyboard_layout_view.setKeyboard(l);
  }

  KeyboardData loadLayout(int layout_id)
  {
    return KeyboardData.load(getResources(), layout_id);
  }

  /** Load a layout that contains a numpad. */
  KeyboardData loadNumpad(int layout_id)
  {
    return LayoutModifier.modify_numpad(KeyboardData.load(getResources(), layout_id),
        current_layout_unmodified());
  }

  KeyboardData loadNumericLayout()
  {
    return loadNumpad(_config.orientation_landscape ?
        R.xml.numeric_landscape : R.xml.numeric);
  }

  KeyboardData loadPinentry(int layout_id)
  {
    return LayoutModifier.modify_pinentry(KeyboardData.load(getResources(), layout_id),
        current_layout_unmodified());
  }

  @Override
  public void onCreate()
  {
    super.onCreate();
    _instance = this;
    SharedPreferences prefs = DirectBootAwarePreferences.get_shared_preferences(this);
    _handler = new Handler(getMainLooper());
    _foldStateTracker = new FoldStateTracker(this);
    _dictionaries = Dictionaries.instance(this);
    Config.initGlobalConfig(prefs, getResources(),
        _foldStateTracker.isUnfolded(), _dictionaries);
    _config = Config.globalConfig();
    Receiver recvr = this.new Receiver();
    _hexVoiceInput = new HexVoiceInput(this, recvr);
    _suggestions = new Suggestions(recvr, _config);
    _keyeventhandler = new KeyEventHandler(recvr, _suggestions);
    KeyValue.Stateful._handler = recvr;
    _config.handler = _keyeventhandler;
    prefs.registerOnSharedPreferenceChangeListener(this);
    Logs.set_debug_logs(getResources().getBoolean(R.bool.debug_logs));
    refreshSubtypeImm();
    create_keyboard_view();
    ClipboardHistoryService.on_startup(this, _keyeventhandler);
    _foldStateTracker.setChangedCallback(() -> { refresh_config(); });
  }

  @Override
  public void onDestroy() {
    if (_instance == this)
      _instance = null;
    _voicePushToTalkActive = false;
    _hexVoiceInput.shutdown();
    _foldStateTracker.close();
    super.onDestroy();
  }

  /** Commits [text] through this keyboard's active InputConnection when it is bound to the
      focused text field (used by the floating voice bubble). Never commits into a password
      field, and requires [expectedPackage] to match the current editor when known. */
  public static boolean commitTextToActiveField(String text, String expectedPackage)
  {
    Keyboard2 keyboard = _instance;
    if (keyboard == null || text == null || text.isEmpty())
      return false;
    try
    {
      EditorInfo info = keyboard.getCurrentInputEditorInfo();
      if (info == null)
        return false;
      int inputType = info.inputType;
      int typeClass = inputType & InputType.TYPE_MASK_CLASS;
      int variation = inputType & InputType.TYPE_MASK_VARIATION;
      if (typeClass == InputType.TYPE_CLASS_TEXT
          && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
              || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
              || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        return false;
      if (typeClass == InputType.TYPE_CLASS_NUMBER
          && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        return false;
      if (expectedPackage != null && info.packageName != null
          && !expectedPackage.equals(info.packageName.toString()))
        return false;
      InputConnection connection = keyboard.getCurrentInputConnection();
      if (connection == null)
        return false;
      return connection.commitText(text, 1);
    }
    catch (RuntimeException e)
    {
      Log.w("Unexpected/VoiceBubble", "keyboard commitText failed", e);
      return false;
    }
  }

  private void create_keyboard_view()
  {
    _keyboard_container_view = (ViewGroup)inflate_view(R.layout.keyboard);
    _keyboard_layout_view = (Keyboard2View)_keyboard_container_view.findViewById(R.id.keyboard_view);
    _candidates_view = (CandidatesView)_keyboard_container_view.findViewById(R.id.candidates_view);
    _voice_bar = (VoiceBarView)_keyboard_container_view.findViewById(R.id.voice_bar);
    _voice_bar.set_listener(new VoiceBarView.Listener()
    {
      @Override
      public void onVoiceTap() { toggle_voice_input(); }

      @Override
      public void onVoiceHoldStart() { start_voice_hold(); }

      @Override
      public void onVoiceHoldEnd() { stop_voice_hold(); }

      @Override
      public void onVoiceCancel() { cancel_voice_input(); }

      @Override
      public void onVoiceLanguageTap()
      {
        run_voice_action(() -> _hexVoiceInput.cycleLanguage());
      }
    });
    _voice_bar.set_state(_voice_state);
    _voice_bar.set_bar_enabled(_config.voice_bar);
  }

  InputMethodManager get_imm()
  {
    return (InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
  }

  private void refreshSubtypeImm()
  {
    _config.shouldOfferVoiceTyping = true;
    KeyboardData default_layout = null;
    _config.device_locales = DeviceLocales.load(this);
    if (_config.device_locales.default_ != null)
    {
      String layout_name = _config.device_locales.default_.default_layout;
      if (layout_name != null)
        default_layout = LayoutsPreference.layout_of_string(getResources(), layout_name);
    }
    _config.extra_keys_subtype = _config.device_locales.extra_keys();
    if (default_layout == null)
      default_layout = loadLayout(R.xml.latn_qwerty_us);
    _localeTextLayout = default_layout;
  }

  private void refresh_current_dictionary()
  {
    _config.current_dictionary = null;
    _config.emoji_dictionary = null;
    if (_config.device_locales.default_ == null)
      return;
    String current = _config.device_locales.default_.dictionary;
    if (current == null)
      return;
    Cdict[] dicts = _dictionaries.load(current);
    if (dicts == null)
      return;
    _config.current_dictionary = Dictionaries.find_by_name(dicts, "main");
    _config.emoji_dictionary = Dictionaries.find_by_name(dicts, "emoji");
  }

  private void refresh_candidates_view()
  {
    boolean should_show =
      _config.suggestions_enabled
      && _config.editor_config.should_show_candidates_view
      && !_config.split_layout;
    if (should_show)
      _candidates_view.refresh_config(_config);
    _candidates_view.setVisibility(should_show ? View.VISIBLE : View.GONE);
  }

  /** Might re-create the keyboard view. [_keyboard_layout_view.setKeyboard()] and
      [setInputView()] must be called soon after. */
  private void refresh_config()
  {
    int prev_theme = _config.theme;
    _config.refresh(getResources(), _foldStateTracker.isUnfolded(), _dictionaries);
    refresh_current_dictionary();
    // Refreshing the theme config requires re-creating the views
    if (prev_theme != _config.theme)
    {
      create_keyboard_view();
      _emojiPane = null;
      _clipboard_pane = null;
      setInputView(_keyboard_container_view);
    }
    // Set keyboard background opacity
    Drawable bg = _keyboard_container_view.getBackground().mutate();
    bg.setAlpha(_config.keyboardOpacity);
    _keyboard_container_view.setBackground(bg);
    _keyboard_layout_view.reset();
    refresh_candidates_view();
    if (_voice_bar != null)
      _voice_bar.set_bar_enabled(_config.voice_bar);
  }

  private KeyboardData refresh_special_layout()
  {
    if (_config.editor_config.numeric_layout)
    {
      switch (_config.selected_number_layout)
      {
        case PIN:
          return loadPinentry(_config.orientation_landscape ?
              R.xml.pin_landscape : R.xml.pin);
        case NUMBER:
          return loadNumericLayout();
      }
    }
    return null;
  }

  @Override
  public void onStartInputView(EditorInfo info, boolean restarting)
  {
    _voicePushToTalkActive = false;
    _hexVoiceInput.cancel();
    _config.editor_config.refresh(info, getResources());
    refresh_config();
    _currentSpecialLayout = refresh_special_layout();
    _keyboard_layout_view.setKeyboard(current_layout());
    _keyeventhandler.started(_config);
    setInputView(_keyboard_container_view);
    Logs.debug_startup_input_view(info, _config);
    if (_startVoiceAfterPermission)
    {
      _startVoiceAfterPermission = false;
      if (has_record_audio_permission())
        _handler.post(() -> start_voice_input());
    }
  }

  @Override
  public void setInputView(View v)
  {
    ViewParent parent = v.getParent();
    if (parent != null && parent instanceof ViewGroup)
      ((ViewGroup)parent).removeView(v);
    super.setInputView(v);
    updateSoftInputWindowLayoutParams();
    v.requestApplyInsets();
  }

  @Override
  public void updateFullscreenMode() {
    super.updateFullscreenMode();
    updateSoftInputWindowLayoutParams();
  }

  private void updateSoftInputWindowLayoutParams() {
    final Window window = getWindow().getWindow();
    // On API >= 35, Keyboard2View behaves as edge-to-edge
    // APIs 30 to 34 have visual artifact when edge-to-edge is enabled
    if (VERSION.SDK_INT >= 35)
    {
      WindowManager.LayoutParams wattrs = window.getAttributes();
      wattrs.layoutInDisplayCutoutMode =
        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
      // Allow to draw behind system bars
      wattrs.setFitInsetsTypes(0);
      window.setDecorFitsSystemWindows(false);
    }
    updateLayoutHeightOf(window, ViewGroup.LayoutParams.MATCH_PARENT);
    final View inputArea = window.findViewById(android.R.id.inputArea);

    updateLayoutHeightOf(
            (View) inputArea.getParent(),
            isFullscreenMode()
                    ? ViewGroup.LayoutParams.MATCH_PARENT
                    : ViewGroup.LayoutParams.WRAP_CONTENT);
    updateLayoutGravityOf((View) inputArea.getParent(), Gravity.BOTTOM);

  }

  private static void updateLayoutHeightOf(final Window window, final int layoutHeight) {
    final WindowManager.LayoutParams params = window.getAttributes();
    if (params != null && params.height != layoutHeight) {
      params.height = layoutHeight;
      window.setAttributes(params);
    }
  }

  private static void updateLayoutHeightOf(final View view, final int layoutHeight) {
    final ViewGroup.LayoutParams params = view.getLayoutParams();
    if (params != null && params.height != layoutHeight) {
      params.height = layoutHeight;
      view.setLayoutParams(params);
    }
  }

  private static void updateLayoutGravityOf(final View view, final int layoutGravity) {
    final ViewGroup.LayoutParams lp = view.getLayoutParams();
    if (lp instanceof LinearLayout.LayoutParams) {
      final LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) lp;
      if (params.gravity != layoutGravity) {
        params.gravity = layoutGravity;
        view.setLayoutParams(params);
      }
    } else if (lp instanceof FrameLayout.LayoutParams) {
      final FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) lp;
      if (params.gravity != layoutGravity) {
        params.gravity = layoutGravity;
        view.setLayoutParams(params);
      }
    }
  }

  @Override
  public void onCurrentInputMethodSubtypeChanged(InputMethodSubtype subtype)
  {
    refreshSubtypeImm();
    refresh_current_dictionary();
    refresh_candidates_view();
    _keyboard_layout_view.setKeyboard(current_layout());
    _keyeventhandler.ime_subtype_changed();
  }

  @Override
  public void onUpdateSelection(int oldSelStart, int oldSelEnd, int newSelStart, int newSelEnd, int candidatesStart, int candidatesEnd)
  {
    super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd);
    _keyeventhandler.selection_updated(oldSelStart, newSelStart, newSelEnd);
    if ((oldSelStart == oldSelEnd) != (newSelStart == newSelEnd))
      _keyboard_layout_view.set_selection_state(newSelStart != newSelEnd);
  }

  @Override
  public void onFinishInputView(boolean finishingInput)
  {
    _voicePushToTalkActive = false;
    _hexVoiceInput.cancel();
    super.onFinishInputView(finishingInput);
    _keyboard_layout_view.reset();
  }

  private boolean has_record_audio_permission()
  {
    return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
      == PackageManager.PERMISSION_GRANTED;
  }

  /** The dictation language spec, driven by the chosen "Languages I speak": in layout mode the
      layout's language is primary ("!") when it is one of the chosen languages; otherwise (and in
      automatic mode) the chosen languages are detected among and switched between while
      speaking. No language outside the chosen list is forced. */
  private String voice_language()
  {
    boolean layout = "layout".equals(_config.voice_language_mode);
    String lang = layout
        ? VoiceLanguage.resolve(true, _config.get_current_layout(),
            _config.layouts, _localeTextLayout)
        : "auto";
    return VoiceLanguage.spec_for(layout, lang, _config.voice_languages,
        juloo.keyboard2.voice.TinyAsrEngine.LANGUAGES);
  }

  private void toggle_voice_input()
  {
    _voicePushToTalkActive = false;
    if (_hexVoiceInput.isActive())
    {
      run_voice_action(() -> _hexVoiceInput.toggle(voice_language(), _config.voice_streaming));
      return;
    }
    if (!has_record_audio_permission())
    {
      _startVoiceAfterPermission = true;
      Intent intent = new Intent(this, VoicePermissionActivity.class);
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      startActivity(intent);
      return;
    }
    _startVoiceAfterPermission = false;
    run_voice_action(() -> _hexVoiceInput.start(voice_language(), _config.voice_streaming));
  }

  private void start_voice_input()
  {
    _voicePushToTalkActive = false;
    run_voice_action(() -> _hexVoiceInput.start(voice_language(), _config.voice_streaming));
  }

  private void start_voice_hold()
  {
    if (_hexVoiceInput.isActive())
    {
      Log.i("Unexpected/HexASR", "voice_hold_ignored_already_active");
      return;
    }
    if (!has_record_audio_permission())
    {
      _startVoiceAfterPermission = false;
      Intent intent = new Intent(this, VoicePermissionActivity.class);
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      startActivity(intent);
      return;
    }
    run_voice_action(() -> {
      _hexVoiceInput.start(voice_language(), _config.voice_streaming);
      _voicePushToTalkActive = true;
    });
  }

  private void stop_voice_hold()
  {
    if (!_voicePushToTalkActive)
      return;
    _voicePushToTalkActive = false;
    run_voice_action(() -> _hexVoiceInput.stop());
  }

  /** The voice bar's ✕: discard the dictation without inserting anything. */
  private void cancel_voice_input()
  {
    _voicePushToTalkActive = false;
    run_voice_action(() -> _hexVoiceInput.cancel());
  }

  private void run_voice_action(Runnable action)
  {
    try
    {
      action.run();
    }
    catch (RuntimeException error)
    {
      Log.e("Unexpected/HexASR", "Voice input action failed", error);
      Toast.makeText(this,
          getString(R.string.toast_voice_input_failed,
            error.getMessage() == null
              ? error.getClass().getSimpleName() : error.getMessage()),
          Toast.LENGTH_LONG).show();
    }
  }

  @Override
  public void onSharedPreferenceChanged(SharedPreferences _prefs, String _key)
  {
    refresh_config();
    _keyboard_layout_view.setKeyboard(current_layout());
  }

  @Override
  public boolean onEvaluateFullscreenMode()
  {
    /* Entirely disable fullscreen mode. */
    return false;
  }

  @Override
  public boolean onEvaluateInputViewShown()
  {
    // Since Android 16, this method returns [false] for unknown reasons.
    if (super.onEvaluateInputViewShown())
      return true;
    if (getResources().getConfiguration().hardKeyboardHidden
        == Configuration.HARDKEYBOARDHIDDEN_NO
        && _config.physical_keyboard_hide)
    {
      Logs.debug("Physical keyboard is present");
      return false;
    }
    return true;
  }

  /** Called from [onClick] attributes. */
  public void launch_dictionaries_activity(View v)
  {
    start_activity(DictionariesActivity.class);
  }

  void start_activity(Class cls)
  {
    Intent intent = new Intent(this, cls);
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    startActivity(intent);
  }

  /** Not static */
  public class Receiver implements KeyEventHandler.IReceiver,
         HexVoiceInput.Host,
         KeyValue.Stateful.Symbol_provider
  {
    public void handle_event_key(KeyValue.Event ev)
    {
      switch (ev)
      {
        case CONFIG:
          start_activity(SettingsActivity.class);
          break;

        case SWITCH_TEXT:
          _currentSpecialLayout = null;
          _keyboard_layout_view.setKeyboard(current_layout());
          break;

        case SWITCH_NUMERIC:
          setSpecialLayout(loadNumericLayout());
          break;

        case SWITCH_EMOJI:
          if (_emojiPane == null)
            _emojiPane = (ViewGroup)inflate_view(R.layout.emoji_pane);
          setInputView(_emojiPane);
          break;

        case SWITCH_CLIPBOARD:
          if (_clipboard_pane == null)
            _clipboard_pane = (ViewGroup)inflate_view(R.layout.clipboard_pane);
          setInputView(_clipboard_pane);
          break;

        case SWITCH_BACK_EMOJI:
        case SWITCH_BACK_CLIPBOARD:
          setInputView(_keyboard_container_view);
          break;

        case CHANGE_METHOD_PICKER:
          get_imm().showInputMethodPicker();
          break;

        case CHANGE_METHOD_PREV:
          if (VERSION.SDK_INT < 28)
            get_imm().switchToLastInputMethod(getConnectionToken());
          else
            switchToPreviousInputMethod();
          break;

        case CHANGE_METHOD_NEXT:
          if (VERSION.SDK_INT < 28)
            get_imm().switchToNextInputMethod(getConnectionToken(), false);
          else
            switchToNextInputMethod(false);
          break;

        case ACTION:
          InputConnection conn = getCurrentInputConnection();
          if (conn != null)
            conn.performEditorAction(_config.editor_config.actionId);
          break;

        case SWITCH_FORWARD:
          incrTextLayout(1);
          break;

        case SWITCH_BACKWARD:
          incrTextLayout(-1);
          break;

        case SWITCH_GREEKMATH:
          setSpecialLayout(loadNumpad(R.xml.greekmath));
          break;

        case CAPS_LOCK:
          set_shift_state(true, true);
          break;

        case SWITCH_VOICE_TYPING:
          Log.i("Unexpected/HexASR", "voice_key_event=toggle");
          toggle_voice_input();
          break;

        case SWITCH_VOICE_TYPING_CHOOSER:
          Log.i("Unexpected/HexASR", "voice_key_event=hold_start");
          start_voice_hold();
          break;

        case STOP_VOICE_TYPING_HOLD:
          Log.i("Unexpected/HexASR", "voice_key_event=hold_stop");
          stop_voice_hold();
          break;
        case HIDE_SELF:
          Keyboard2.this.requestHideSelf(0);
          break;
      }
    }

    public void set_shift_state(boolean state, boolean lock)
    {
      _keyboard_layout_view.set_shift_state(state, lock);
    }

    public void set_compose_pending(boolean pending)
    {
      _keyboard_layout_view.set_compose_pending(pending);
    }

    public void selection_state_changed(boolean selection_is_ongoing)
    {
      _keyboard_layout_view.set_selection_state(selection_is_ongoing);
    }

    public InputConnection getCurrentInputConnection()
    {
      return Keyboard2.this.getCurrentInputConnection();
    }

    public void onVoiceStateChanged(HexVoiceInput.State state)
    {
      if (state == HexVoiceInput.State.IDLE)
        _voiceComposing = false;
      _keyboard_layout_view.set_voice_input_active(
          state == HexVoiceInput.State.CONNECTING
          || state == HexVoiceInput.State.LISTENING);
      _voice_state = state;
      _voice_bar.set_state(state);
      if (_voiceStateToast != null)
      {
        _voiceStateToast.cancel();
        _voiceStateToast = null;
      }
      // The bar shows the state, no toast needed while it is visible.
      if (_config.voice_bar && _voice_bar.isShown())
        return;
      int message;
      switch (state)
      {
        case CONNECTING:
          message = R.string.toast_voice_connecting;
          break;
        case LISTENING:
          message = R.string.toast_voice_listening;
          break;
        case FINISHING:
        case IDLE:
        default:
          return;
      }
      _voiceStateToast =
        Toast.makeText(Keyboard2.this, message, Toast.LENGTH_SHORT);
      _voiceStateToast.show();
    }

    public void onVoiceFailure(String message)
    {
      Toast.makeText(Keyboard2.this,
          getString(R.string.toast_voice_input_failed, message),
          Toast.LENGTH_LONG).show();
    }

    public void onVoiceLevel(float rms)
    {
      if (_config.voice_bar && _voice_bar.isShown())
        _voice_bar.push_level(rms);
    }

    public void onVoiceComposing(String text)
    {
      boolean empty = text == null || text.isEmpty();
      if (empty && !_voiceComposing)
        return;
      InputConnection conn = getCurrentInputConnection();
      if (conn != null)
        conn.setComposingText(empty ? "" : text, 1);
      _voiceComposing = !empty;
    }

    public void onVoiceLanguage(String language, boolean pending)
    {
      if (_voice_bar != null)
        _voice_bar.set_language(language, pending);
    }

    public void onVoiceLimitWarning(int secondsRemaining)
    {
      Toast.makeText(Keyboard2.this,
          getString(R.string.toast_voice_limit_warning, secondsRemaining),
          Toast.LENGTH_SHORT).show();
    }

    public Handler getHandler()
    {
      return _handler;
    }

    public void set_suggestions(Suggestions suggestions)
    {
      _candidates_view.set_candidates(suggestions);
    }

    public String provide_stateful_key_symbol(KeyValue.Stateful q)
    {
      switch (q)
      {
        case Complete_first: return _suggestions.suggestions[0];
        case Complete_second: return _suggestions.suggestions[1];
        case Complete_third: return _suggestions.suggestions[2];
        case Complete_emoji: return _suggestions.emoji_suggestion;
      }
      return "";
    }
  }

  private IBinder getConnectionToken()
  {
    return getWindow().getWindow().getAttributes().token;
  }

  private View inflate_view(int layout)
  {
    return View.inflate(new ContextThemeWrapper(this, _config.theme), layout, null);
  }
}
