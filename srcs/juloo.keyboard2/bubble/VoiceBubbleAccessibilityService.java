package juloo.keyboard2.bubble;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.List;

/** Tracks whether a text field has input focus (so the bubble is only shown when useful) and
    inserts the bubble's transcript into the focused text field of any app. */
public final class VoiceBubbleAccessibilityService extends AccessibilityService
{
  private static final long FOCUS_DEBOUNCE_MS = 80L;
  /** Poll interval used only while a text field is considered active, to catch focus losses that
      do not fire an accessibility event. */
  private static final long POLL_MS = 1000L;
  private static volatile VoiceBubbleAccessibilityService _instance;
  private final Handler _handler = new Handler(Looper.getMainLooper());
  private final Runnable _evaluateTask = new Runnable()
  {
    @Override
    public void run()
    {
      evaluateAndNotify();
    }
  };
  private final Runnable _pollTask = new Runnable()
  {
    @Override
    public void run()
    {
      evaluateAndNotify();
    }
  };
  private boolean _published;
  private boolean _lastPublished;

  private boolean bubbleEnabled()
  {
    try
    {
      return PreferenceManager.getDefaultSharedPreferences(this)
          .getBoolean("voice_bubble", false);
    }
    catch (RuntimeException e)
    {
      return false;
    }
  }

  @Override
  public void onAccessibilityEvent(AccessibilityEvent event)
  {
    if (event == null || !bubbleEnabled())
      return;
    int type = event.getEventType();
    if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED
        || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED)
    {
      _handler.removeCallbacks(_evaluateTask);
      _handler.postDelayed(_evaluateTask, FOCUS_DEBOUNCE_MS);
    }
  }

  @Override
  public void onInterrupt()
  {
  }

  @Override
  protected void onServiceConnected()
  {
    super.onServiceConnected();
    _instance = this;
    if (bubbleEnabled())
    {
      evaluateAndNotify();
      _handler.removeCallbacks(_evaluateTask);
      _handler.postDelayed(_evaluateTask, 300L);
    }
  }

  @Override
  public boolean onUnbind(Intent intent)
  {
    _handler.removeCallbacks(_evaluateTask);
    _handler.removeCallbacks(_pollTask);
    if (_instance == this)
      _instance = null;
    VoiceBubbleService.refreshBubbleVisibility();
    return super.onUnbind(intent);
  }

  @Override
  public void onDestroy()
  {
    _handler.removeCallbacks(_evaluateTask);
    _handler.removeCallbacks(_pollTask);
    boolean cleared = false;
    if (_instance == this)
    {
      _instance = null;
      cleared = true;
    }
    if (cleared)
      VoiceBubbleService.refreshBubbleVisibility();
    super.onDestroy();
  }

  /** Recomputes whether an editable text field is focused and the input method is showing. */
  static boolean queryTextFieldFocus()
  {
    VoiceBubbleAccessibilityService service = _instance;
    if (service == null)
      return false;
    return service.editingActive();
  }

  /** Whether a text field is actively being edited: editable input focus plus a visible input
      method window. A field can keep input focus after the keyboard is closed, so both are
      required. */
  private boolean editingActive()
  {
    if (focusedInput() == null)
      return false;
    Boolean ime = imeVisible();
    return ime == null || ime.booleanValue();
  }

  /** Whether the input method window is visible; null when the window list is unavailable. */
  private Boolean imeVisible()
  {
    try
    {
      List<AccessibilityWindowInfo> windows = getWindows();
      if (windows == null || windows.isEmpty())
        return null;
      for (AccessibilityWindowInfo window : windows)
        if (window != null && window.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD)
          return Boolean.TRUE;
      return Boolean.FALSE;
    }
    catch (RuntimeException e)
    {
      return null;
    }
  }

  /** Snapshot of the currently focused editable node (used to verify it is still the same field
      when the transcript is delivered), or null. */
  static AccessibilityNodeInfo captureTarget()
  {
    VoiceBubbleAccessibilityService service = _instance;
    if (service == null)
      return null;
    return service.focusedInput();
  }

  /** The package of the currently active window, or null when unknown. */
  static String focusedPackage()
  {
    VoiceBubbleAccessibilityService service = _instance;
    if (service == null)
      return null;
    try
    {
      AccessibilityNodeInfo root = service.getRootInActiveWindow();
      if (root == null)
        return null;
      CharSequence name = root.getPackageName();
      return name == null ? null : name.toString();
    }
    catch (RuntimeException e)
    {
      return null;
    }
  }

  /** Whether the user enabled this accessibility service. */
  public static boolean isConnected()
  {
    return _instance != null;
  }

  /** Inserts [text] into the focused editable field (replacing its selection) of the active app.
      When [expectedKey] is not null the focused node must still be the same one captured when the
      recording started. Returns false when the service is off or no focused text field could be
      edited. */
  public static boolean insertText(String text, AccessibilityNodeInfo expectedTarget)
  {
    VoiceBubbleAccessibilityService service = _instance;
    if (service == null || text == null || text.isEmpty())
      return false;
    try
    {
      return service.insert(text, expectedTarget);
    }
    catch (RuntimeException e)
    {
      return false;
    }
  }

  /** The input-focused node (or its editable ancestor); never an unfocused node. */
  private AccessibilityNodeInfo focusedInput()
  {
    AccessibilityNodeInfo node = null;
    try
    {
      node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    }
    catch (RuntimeException ignored)
    {
    }
    if (node == null)
    {
      try
      {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null)
          node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
      }
      catch (RuntimeException ignored)
      {
      }
    }
    for (int depth = 0; node != null && depth < 6 && !settable(node); depth++)
    {
      try
      {
        node = node.getParent();
      }
      catch (RuntimeException e)
      {
        return null;
      }
    }
    if (node == null || !settable(node) || node.isPassword())
      return null;
    return node;
  }

  private boolean insert(String text, AccessibilityNodeInfo expectedTarget)
  {
    AccessibilityNodeInfo node = focusedInput();
    if (node == null)
      return false;
    if (expectedTarget != null && !expectedTarget.equals(node))
      return false;
    return setText(node, text);
  }

  private static boolean settable(AccessibilityNodeInfo node)
  {
    if (node == null)
      return false;
    if (node.isEditable())
      return true;
    CharSequence cls = node.getClassName();
    if (cls != null && cls.toString().contains("EditText"))
      return true;
    return (node.getActions() & AccessibilityNodeInfo.ACTION_SET_TEXT) != 0;
  }

  private static boolean setText(AccessibilityNodeInfo node, String text)
  {
    if (node == null || text == null || text.isEmpty() || !settable(node))
      return false;
    try
    {
      if (!node.refresh())
        return false;
      if (node.isPassword() || !node.isEnabled() || !node.isVisibleToUser())
        return false;
      int selStart = node.getTextSelectionStart();
      int selEnd = node.getTextSelectionEnd();
      String base;
      if (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText())
        base = "";
      else
      {
        CharSequence existing = node.getText();
        if (existing == null)
        {
          // Unavailable text may hide real content; only trust it when the selection says empty.
          if (selStart != 0 || selEnd != 0)
            return false;
          base = "";
        }
        else
          base = existing.toString();
      }
      if (selStart < 0 || selEnd < 0 || selStart > base.length() || selEnd > base.length())
      {
        if (!base.isEmpty())
          return false; // existing text with an unknown selection: do not rewrite it blind
        selStart = base.length();
        selEnd = base.length();
      }
      if (selEnd < selStart)
      {
        int t = selStart;
        selStart = selEnd;
        selEnd = t;
      }
      String combined = base.substring(0, selStart) + text + base.substring(selEnd);
      int cursor = selStart + text.length();
      Bundle args = new Bundle();
      args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined);
      if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        return false;
      node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection(cursor));
      return true;
    }
    catch (RuntimeException e)
    {
      return false;
    }
  }

  private static Bundle selection(int cursor)
  {
    Bundle bundle = new Bundle();
    bundle.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor);
    bundle.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor);
    return bundle;
  }

  private void evaluateAndNotify()
  {
    boolean focused = editingActive();
    _handler.removeCallbacks(_pollTask);
    if (focused && bubbleEnabled())
      _handler.postDelayed(_pollTask, POLL_MS);
    if (_published && focused == _lastPublished)
      return;
    _published = true;
    _lastPublished = focused;
    VoiceBubbleService.onTextFieldFocusChanged(focused);
  }
}
