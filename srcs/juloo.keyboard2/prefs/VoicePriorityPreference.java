package juloo.keyboard2.prefs;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.preference.Preference;
import android.util.AttributeSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import juloo.keyboard2.R;
import juloo.keyboard2.voice.TinyAsrEngine;

/** Allows the user to order the languages selected in Languages I speak. */
public final class VoicePriorityPreference extends Preference
{
  public VoicePriorityPreference(Context context, AttributeSet attrs)
  {
    super(context, attrs);
  }

  @Override protected void onClick()
  {
    SharedPreferences prefs = getSharedPreferences();
    Set<String> chosen = prefs.getStringSet("voice_languages", null);
    List<String> supported = Arrays.asList(TinyAsrEngine.LANGUAGES);
    List<String> ordered = new ArrayList<String>();
    for (String code : prefs.getString("voice_language_order", "").split(","))
      if (supported.contains(code) && !ordered.contains(code)
          && (chosen == null || chosen.isEmpty() || chosen.contains(code)))
        ordered.add(code);
    for (String code : supported)
      if (!ordered.contains(code) && (chosen == null || chosen.isEmpty() || chosen.contains(code)))
        ordered.add(code);
    String[] names = getContext().getResources().getStringArray(R.array.pref_voice_languages_entries);
    CharSequence[] rows = new CharSequence[ordered.size()];
    for (int i = 0; i < ordered.size(); i++)
    {
      int index = supported.indexOf(ordered.get(i));
      rows[i] = (i + 1) + ". " + names[index];
    }
    new AlertDialog.Builder(getContext())
      .setTitle(R.string.pref_voice_priority_help)
      .setItems(rows, (dialog, index) -> {
        if (index > 0)
          Collections.swap(ordered, index, index - 1);
        prefs.edit().putString("voice_language_order",
            android.text.TextUtils.join(",", ordered)).apply();
        onClick();
      })
      .setPositiveButton(android.R.string.ok, null)
      .show();
  }
}
