package juloo.keyboard2;

import java.util.List;

/** Resolves the dictation language from the current keyboard layout. */
final class VoiceLanguage
{
  private VoiceLanguage() {}

  /** The Whisper language code of the current layout when [follow_layout] is set, else "auto".
      [locale_layout] is used when the selected entry is the "system" layout (null in [layouts]). */
  static String resolve(boolean follow_layout, int layout_index,
      List<KeyboardData> layouts, KeyboardData locale_layout)
  {
    if (!follow_layout)
      return "auto";
    KeyboardData layout = null;
    if (layouts != null && !layouts.isEmpty())
    {
      int i = layout_index;
      if (i < 0 || i >= layouts.size())
        i = 0;
      layout = layouts.get(i);
    }
    if (layout == null)
      layout = locale_layout;
    if (layout == null || layout.lang == null)
      return "auto";
    return layout.lang;
  }
}
