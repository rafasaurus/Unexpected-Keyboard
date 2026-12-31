package juloo.keyboard2.bubble;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.ArrayList;
import java.util.List;

/** Inserts the floating bubble's transcript into the focused text field of any app, and tracks
    whether a text field currently has input focus so the bubble is only shown when useful. */
public final class VoiceBubbleAccessibilityService extends AccessibilityService
{
  private static final String TAG = "Unexpected/VoiceBubble";
  private static final long FOCUS_DEBOUNCE_MS = 80L;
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
  private boolean _published;
  private boolean _lastPublished;

  @Override
  public void onAccessibilityEvent(AccessibilityEvent event)
  {
    if (event == null)
      return;
    int type = event.getEventType();
    if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED
        || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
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
    Log.i(TAG, "accessibility service connected");
    // Initial evaluation: the bubble service may already be running and needs the current focus.
    evaluateAndNotify();
    // The active window content can still be settling right after binding; check again shortly.
    _handler.removeCallbacks(_evaluateTask);
    _handler.postDelayed(_evaluateTask, 300L);
  }

  @Override
  public boolean onUnbind(Intent intent)
  {
    Log.i(TAG, "accessibility service unbind");
    _handler.removeCallbacks(_evaluateTask);
    if (_instance == this)
      _instance = null;
    // Without the accessibility service the bubble falls back to always visible.
    VoiceBubbleService.refreshBubbleVisibility();
    return super.onUnbind(intent);
  }

  @Override
  public void onDestroy()
  {
    Log.i(TAG, "accessibility service destroyed");
    _handler.removeCallbacks(_evaluateTask);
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

  /** Recomputes the active-window input focus and returns whether a settable field is focused.
      Returns true (always-show fallback) when the accessibility service is not connected. */
  static boolean queryTextFieldFocus()
  {
    VoiceBubbleAccessibilityService service = _instance;
    if (service == null)
      return true;
    return service.computeTextFieldFocus();
  }

  /** Whether the active window currently has an input-focused editable/settable field. */
  private boolean computeTextFieldFocus()
  {
    try
    {
      AccessibilityNodeInfo root = getRootInActiveWindow();
      if (root == null)
        root = rootFromWindows();
      if (root == null)
        return false;
      AccessibilityNodeInfo focused = null;
      try
      {
        focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
      }
      catch (RuntimeException e)
      {
        Log.w(TAG, "focus: service findFocus failed", e);
      }
      if (focused == null)
      {
        try
        {
          focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        }
        catch (RuntimeException e)
        {
          Log.w(TAG, "focus: root findFocus failed", e);
        }
      }
      if (focused == null)
        return false;
      if (settable(focused))
        return true;
      // Some apps focus a child of the editable node.
      try
      {
        AccessibilityNodeInfo parent = focused.getParent();
        for (int depth = 0; parent != null && depth < 4; depth++)
        {
          if (settable(parent))
            return true;
          parent = parent.getParent();
        }
      }
      catch (RuntimeException ignored)
      {
      }
      return false;
    }
    catch (RuntimeException e)
    {
      Log.w(TAG, "focus: evaluation failed", e);
      return false;
    }
  }

  private void evaluateAndNotify()
  {
    boolean focused = computeTextFieldFocus();
    if (_published && focused == _lastPublished)
      return;
    _published = true;
    _lastPublished = focused;
    Log.i(TAG, "text field focus changed focused=" + focused);
    VoiceBubbleService.onTextFieldFocusChanged(focused);
  }

  /** Whether the user enabled this accessibility service. */
  public static boolean isConnected()
  {
    return _instance != null;
  }

  /** Inserts [text] into the focused editable field (or the selected text) of the active app.
      Returns false when the service is off or no text field could be edited. */
  public static boolean insertText(String text)
  {
    VoiceBubbleAccessibilityService service = _instance;
    if (service == null)
    {
      Log.w(TAG, "insertText: accessibility service not connected");
      return false;
    }
    if (text == null || text.isEmpty())
    {
      Log.w(TAG, "insertText: empty text");
      return false;
    }
    try
    {
      boolean ok = service.insert(text);
      Log.i(TAG, "insertText len=" + text.length() + " ok=" + ok);
      return ok;
    }
    catch (RuntimeException e)
    {
      Log.w(TAG, "insertText failed", e);
      return false;
    }
  }

  private boolean insert(String text)
  {
    AccessibilityNodeInfo root = getRootInActiveWindow();
    if (root == null)
    {
      root = rootFromWindows();
      if (root != null)
        Log.w(TAG, "insert: active window root was null; using window root fallback");
    }
    AccessibilityNodeInfo focused = null;
    try
    {
      focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    }
    catch (RuntimeException e)
    {
      Log.w(TAG, "insert: service findFocus failed", e);
    }
    if (focused == null && root != null)
    {
      try
      {
        focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
      }
      catch (RuntimeException e)
      {
        Log.w(TAG, "insert: root findFocus failed", e);
      }
    }
    if (focused != null)
    {
      if (setText(focused, text))
      {
        Log.i(TAG, "insert: set focused node class=" + focused.getClassName());
        return true;
      }
      // Some apps expose the editable node just above the focused child.
      AccessibilityNodeInfo parent = null;
      try
      {
        parent = focused.getParent();
      }
      catch (RuntimeException e)
      {
        Log.w(TAG, "insert: getParent failed", e);
      }
      for (int depth = 0; parent != null && depth < 6; depth++)
      {
        if (setText(parent, text))
        {
          Log.i(TAG, "insert: set focused ancestor class=" + parent.getClassName());
          return true;
        }
        try
        {
          parent = parent.getParent();
        }
        catch (RuntimeException e)
        {
          break;
        }
      }
    }
    if (root == null)
    {
      Log.w(TAG, "insert: no root in active window");
      return false;
    }
    List<AccessibilityNodeInfo> nodes = new ArrayList<AccessibilityNodeInfo>();
    collect(root, nodes, 0);
    Log.i(TAG, "insert: scanning " + nodes.size() + " settable node(s)");
    // Prefer any focused text node, then the remaining settable text nodes (web/Compose fields
    // often do not report isEditable but still accept ACTION_SET_TEXT).
    for (AccessibilityNodeInfo node : nodes)
      if (node.isFocused() && setText(node, text))
      {
        Log.i(TAG, "insert: set focused candidate class=" + node.getClassName());
        return true;
      }
    for (AccessibilityNodeInfo node : nodes)
      if (!node.isFocused() && setText(node, text))
      {
        Log.i(TAG, "insert: set fallback node class=" + node.getClassName());
        return true;
      }
    Log.w(TAG, "insert: no node accepted the text");
    return false;
  }

  /** Fallback for getRootInActiveWindow(): use the active/focused application window. */
  private AccessibilityNodeInfo rootFromWindows()
  {
    try
    {
      List<AccessibilityWindowInfo> windows = getWindows();
      if (windows == null)
        return null;
      AccessibilityWindowInfo active = null;
      AccessibilityWindowInfo focused = null;
      AccessibilityWindowInfo app = null;
      for (AccessibilityWindowInfo window : windows)
      {
        if (window == null)
          continue;
        if (window.isActive())
          active = window;
        else if (window.isFocused())
          focused = window;
        if (app == null && window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION)
          app = window;
      }
      AccessibilityWindowInfo chosen =
          active != null ? active : (focused != null ? focused : app);
      return chosen == null ? null : chosen.getRoot();
    }
    catch (RuntimeException e)
    {
      Log.w(TAG, "rootFromWindows failed", e);
      return null;
    }
  }

  private static void collect(AccessibilityNodeInfo node,
      List<AccessibilityNodeInfo> out, int depth)
  {
    if (node == null || depth > 80)
      return;
    if (settable(node))
      out.add(node);
    int count = node.getChildCount();
    for (int i = 0; i < count; i++)
    {
      AccessibilityNodeInfo child = node.getChild(i);
      if (child != null)
        collect(child, out, depth + 1);
    }
  }

  private static boolean settable(AccessibilityNodeInfo node)
  {
    if (node.isEditable())
      return true;
    CharSequence cls = node.getClassName();
    if (cls != null && cls.toString().contains("EditText"))
      return true;
    return (node.getActions() & AccessibilityNodeInfo.ACTION_SET_TEXT) != 0;
  }

  private static boolean setText(AccessibilityNodeInfo node, String text)
  {
    if (!settable(node))
      return false;
    CharSequence existing = node.getText();
    String base = existing == null ? "" : existing.toString();
    int selStart = node.getTextSelectionStart();
    int selEnd = node.getTextSelectionEnd();
    if (selStart < 0 || selEnd < 0 || selStart > base.length() || selEnd > base.length())
    {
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
    boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    if (!ok)
    {
      node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
      ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }
    if (ok)
    {
      Bundle selection = new Bundle();
      selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor);
      selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor);
      node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection);
    }
    return ok;
  }
}
