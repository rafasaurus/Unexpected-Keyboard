package juloo.keyboard2.bubble;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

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

  /** Inserts [text] into the focused editable field. Returns false when the service is off or no
      editable field could be edited. */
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
    AccessibilityNodeInfo node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    if (node == null)
    {
      AccessibilityNodeInfo root = getRootInActiveWindow();
      if (root != null)
        node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    }
    if (node == null || !node.isEditable())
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
    if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
      return false;
    Bundle selection = new Bundle();
    selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor);
    selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor);
    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection);
    return true;
  }
}
