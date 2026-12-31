package juloo.keyboard2.bubble;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayList;
import java.util.List;

/** Inserts the floating bubble's transcript into the focused text field of any app. */
public final class VoiceBubbleAccessibilityService extends AccessibilityService
{
  private static volatile VoiceBubbleAccessibilityService _instance;

  @Override
  public void onAccessibilityEvent(AccessibilityEvent event)
  {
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
  }

  @Override
  public boolean onUnbind(Intent intent)
  {
    if (_instance == this)
      _instance = null;
    return super.onUnbind(intent);
  }

  @Override
  public void onDestroy()
  {
    if (_instance == this)
      _instance = null;
    super.onDestroy();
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
    if (service == null || text == null || text.isEmpty())
      return false;
    try
    {
      return service.insert(text);
    }
    catch (RuntimeException e)
    {
      return false;
    }
  }

  private boolean insert(String text)
  {
    AccessibilityNodeInfo root = getRootInActiveWindow();
    AccessibilityNodeInfo focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    if (focused == null && root != null)
      focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    if (focused != null && setText(focused, text))
      return true;
    if (root == null)
      return false;
    List<AccessibilityNodeInfo> nodes = new ArrayList<AccessibilityNodeInfo>();
    collect(root, nodes, 0);
    // Prefer any focused text node, then the remaining settable text nodes (web/Compose fields
    // often do not report isEditable but still accept ACTION_SET_TEXT).
    for (AccessibilityNodeInfo node : nodes)
      if (node.isFocused() && node != focused && setText(node, text))
        return true;
    for (AccessibilityNodeInfo node : nodes)
      if (node != focused && !node.isFocused() && setText(node, text))
        return true;
    return false;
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
