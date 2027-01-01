package juloo.keyboard2;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Resolves the dictation language from the current keyboard layout. */
public final class VoiceLanguage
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

  /** Builds the dictation language spec from the chosen "Languages I speak" ([chosen], empty =
      all supported). In layout mode the layout's language is marked primary ("!") only when the
      user chose it; no language outside the chosen list is forced. A single candidate needs no
      detection; several candidates are detected among and can be switched between while speaking. */
  public static String spec_for(boolean layout_mode, String layout_lang, Set<String> chosen,
      String[] supported)
  {
    java.util.LinkedHashSet<String> candidates = new java.util.LinkedHashSet<String>();
    for (String code : supported)
      if (chosen == null || chosen.isEmpty() || chosen.contains(code))
        candidates.add(code);
    if (candidates.isEmpty())
      for (String code : supported)
        candidates.add(code);
    String primary = null;
    if (layout_mode && layout_lang != null)
    {
      String lang = layout_lang.trim().toLowerCase(Locale.ROOT);
      if (candidates.contains(lang))
        primary = lang;
    }
    if (primary != null)
    {
      StringBuilder spec = new StringBuilder("!");
      spec.append(primary);
      for (String code : candidates)
        if (!code.equals(primary))
          spec.append(',').append(code);
      return spec.toString();
    }
    StringBuilder spec = new StringBuilder();
    for (String code : candidates)
    {
      if (spec.length() > 0)
        spec.append(',');
      spec.append(code);
    }
    return spec.toString();
  }
}
