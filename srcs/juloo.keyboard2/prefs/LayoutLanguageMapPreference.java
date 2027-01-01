package juloo.keyboard2.prefs;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.preference.Preference;
import android.util.AttributeSet;
import android.view.View;
import java.util.ArrayList;
import java.util.List;
import juloo.keyboard2.DeviceLocales;
import juloo.keyboard2.KeyboardData;
import juloo.keyboard2.R;

/** Voice input setting: shows which speech-model language the current keyboard layout selects and
    opens the list of every layout's language mapping. Greyed out while "follow keyboard layout
    language" is off. */
public class LayoutLanguageMapPreference extends Preference
{
  public LayoutLanguageMapPreference(Context context, AttributeSet attrs)
  {
    super(context, attrs);
  }

  @Override
  protected void onBindView(View view)
  {
    super.onBindView(view);
    update_summary();
  }

  @Override
  public void onDependencyChanged(Preference dependency, boolean disableDependent)
  {
    super.onDependencyChanged(dependency, disableDependent);
    update_summary();
  }

  private void update_summary()
  {
    KeyboardData current = current_layout();
    String summary;
    if (current == null)
      summary = getContext().getString(R.string.pref_voice_layout_map_none);
    else
      summary = getContext().getString(R.string.pref_voice_layout_map_summary,
          current.name == null ? "?" : current.name,
          current.lang == null ? "auto" : current.lang);
    setSummary(summary);
  }

  /** The layout the keyboard would dictate in, resolved like Keyboard2.voice_language(). */
  private KeyboardData current_layout()
  {
    Context context = getContext();
    Resources res = context.getResources();
    SharedPreferences prefs = getSharedPreferences();
    List<KeyboardData> layouts = LayoutsPreference.load_from_preferences(res, prefs);
    int layout_i = prefs.getInt(
        res.getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE
          ? "current_layout_landscape" : "current_layout_portrait", 0);
    if (layout_i >= layouts.size())
      layout_i = 0;
    KeyboardData layout = layout_i >= 0 && layout_i < layouts.size()
        ? layouts.get(layout_i) : null;
    if (layout != null)
      return layout;
    DeviceLocales locales = DeviceLocales.load(context);
    String name = locales.default_ != null ? locales.default_.default_layout : null;
    layout = name != null ? LayoutsPreference.layout_of_string(res, name) : null;
    if (layout == null)
      layout = KeyboardData.load(res, R.xml.latn_qwerty_us);
    return layout;
  }

  @Override
  protected void onClick()
  {
    Context context = getContext();
    Resources res = context.getResources();
    KeyboardData current = current_layout();
    List<CharSequence> rows = new ArrayList<CharSequence>();
    for (String name : LayoutsPreference.get_layout_names(res))
    {
      if (name.equals("system") || name.equals("custom"))
        continue;
      KeyboardData layout = LayoutsPreference.layout_of_string(res, name);
      if (layout == null || layout.lang == null)
        continue;
      String layout_name = layout.name == null ? name : layout.name;
      boolean is_current = current != null && layout_name.equals(current.name)
          && layout.lang.equals(current.lang);
      rows.add(context.getString(is_current
          ? R.string.pref_voice_layout_map_item_current
          : R.string.pref_voice_layout_map_item, layout_name, layout.lang));
    }
    new AlertDialog.Builder(context)
      .setTitle(R.string.pref_voice_layout_map_title)
      .setItems(rows.toArray(new CharSequence[rows.size()]),
          new DialogInterface.OnClickListener()
          {
            @Override
            public void onClick(DialogInterface dialog, int which) {}
          })
      .setPositiveButton(android.R.string.ok, null)
      .show();
  }
}
