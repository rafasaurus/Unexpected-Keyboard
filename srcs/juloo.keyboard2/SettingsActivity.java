package juloo.keyboard2;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.preference.CheckBoxPreference;
import android.preference.ListPreference;
import android.preference.Preference;
import android.preference.PreferenceActivity;
import android.preference.PreferenceManager;
import android.provider.Settings;
import android.widget.Toast;
import androidx.core.content.ContextCompat;
import juloo.keyboard2.bubble.VoiceBubbleService;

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

    // "Languages I speak" applies in both modes: automatic detection picks among them; layout
    // mode uses the layout language as primary and them as switchable languages while
    // speaking. The layout language map only matters in layout mode.
    final ListPreference language_mode = (ListPreference) findPreference("voice_language_mode");
    final Preference voice_layout_map = findPreference("voice_layout_map");
    if (language_mode != null && voice_layout_map != null)
    {
      final SharedPreferences prefs = getPreferenceManager().getSharedPreferences();
      boolean auto = "auto".equals(prefs.getString("voice_language_mode", "auto"));
      voice_layout_map.setEnabled(!auto);
      language_mode.setOnPreferenceChangeListener((pref, value) -> {
        voice_layout_map.setEnabled(!"auto".equals(value));
        return true;
      });
    }

    // Experimental floating voice bubble over other keyboards.
    final CheckBoxPreference voice_bubble =
        (CheckBoxPreference) findPreference("voice_bubble");
    if (voice_bubble != null)
    {
      voice_bubble.setOnPreferenceChangeListener((pref, value) -> {
        boolean enable = Boolean.TRUE.equals(value);
        if (!enable)
        {
          VoiceBubbleService.stop(this);
          return true;
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this))
        {
          Toast.makeText(this, R.string.toast_voice_bubble_no_overlay,
              Toast.LENGTH_LONG).show();
          startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
              Uri.parse("package:" + getPackageName())));
          return false;
        }
        if (Build.VERSION.SDK_INT >= 23
            && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED)
        {
          requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
          Toast.makeText(this, R.string.toast_voice_permission_denied,
              Toast.LENGTH_SHORT).show();
          return false;
        }
        VoiceBubbleService.start(this);
        return true;
      });
    }
    Preference bubble_accessibility = findPreference("voice_bubble_accessibility");
    if (bubble_accessibility != null)
    {
      bubble_accessibility.setOnPreferenceClickListener(pref -> {
        try
        {
          startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        }
        catch (RuntimeException ignored)
        {
        }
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
