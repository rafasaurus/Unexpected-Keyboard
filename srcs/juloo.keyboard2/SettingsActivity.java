package juloo.keyboard2;

import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.preference.ListPreference;
import android.preference.Preference;
import android.preference.PreferenceActivity;
import android.preference.PreferenceManager;

public class SettingsActivity extends PreferenceActivity
{
  @Override
  public void onCreate(Bundle savedInstanceState)
  {
    super.onCreate(savedInstanceState);
    // The preferences can't be read when in direct-boot mode. Avoid crashing
    // and don't allow changing the settings.
    // Run the config migration on this prefs as it might be different from the
    // one used by the keyboard, which have been migrated.
    try
    {
      Config.migrate(getPreferenceManager().getSharedPreferences());
    }
    catch (Exception _e) { fallbackEncrypted(); return; }
    addPreferencesFromResource(R.xml.settings);

    boolean foldableDevice = FoldStateTracker.isFoldableDevice(this);
    findPreference("margin_bottom_portrait_unfolded").setEnabled(foldableDevice);
    findPreference("margin_bottom_landscape_unfolded").setEnabled(foldableDevice);
    findPreference("horizontal_margin_portrait_unfolded").setEnabled(foldableDevice);
    findPreference("horizontal_margin_landscape_unfolded").setEnabled(foldableDevice);
    findPreference("keyboard_height_unfolded").setEnabled(foldableDevice);
    findPreference("keyboard_height_landscape_unfolded").setEnabled(foldableDevice);

    // The two dictation language sources are alternatives: only the one selected in
    // "voice_language_mode" stays enabled.
    final ListPreference language_mode = (ListPreference) findPreference("voice_language_mode");
    final Preference voice_languages = findPreference("voice_languages");
    final Preference voice_layout_map = findPreference("voice_layout_map");
    if (language_mode != null && voice_languages != null && voice_layout_map != null)
    {
      final SharedPreferences prefs = getPreferenceManager().getSharedPreferences();
      boolean auto = "auto".equals(prefs.getString("voice_language_mode", "auto"));
      voice_languages.setEnabled(auto);
      voice_layout_map.setEnabled(!auto);
      language_mode.setOnPreferenceChangeListener((pref, value) -> {
        boolean is_auto = "auto".equals(value);
        voice_languages.setEnabled(is_auto);
        voice_layout_map.setEnabled(!is_auto);
        return true;
      });
    }
  }

  void fallbackEncrypted()
  {
    // Can't communicate with the user here.
    finish();
  }

  protected void onStop()
  {
    DirectBootAwarePreferences
      .copy_preferences_to_protected_storage(this,
          getPreferenceManager().getSharedPreferences());
    super.onStop();
  }
}
