package juloo.keyboard2.dict;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import juloo.cdict.Cdict;
import juloo.keyboard2.Config;
import juloo.keyboard2.DirectBootAwarePreferences;
import juloo.keyboard2.Logs;
import juloo.keyboard2.Utils;

/** Manage and load installed dictionaries. */
public final class Dictionaries
{
  public static Dictionaries instance(Context ctx)
  {
    if (_instance == null)
    {
      // Device protected storage so the installed dictionaries are known during
      // direct boot, when credential protected storage is locked.
      SharedPreferences prefs =
        DirectBootAwarePreferences.get_protected_prefs(ctx, "dictionaries");
      _instance = new Dictionaries(ctx, prefs);
    }
    return _instance;
  }

  /** Load the given dictionary and set it as the current dictionary in
      [config]. If [name] is null, unset the current dictionary. */
  public void set_current_dictionary(Config config, String name)
  {
    config.current_dictionary_name = null;
    config.current_dictionary = null;
    config.emoji_dictionary = null;
    if (name == null)
      return;
    Cdict[] dicts = load(name);
    if (dicts == null)
      return;
    config.current_dictionary_name = name;
    config.current_dictionary = find_by_name(dicts, "main");
    config.emoji_dictionary = find_by_name(dicts, "emoji");
  }

  /** Util for finding a dictionary by name. Returns [null] if not found. */
  public static Cdict find_by_name(Cdict[] dicts, String name)
  {
    for (Cdict d : dicts)
      if (d.name.equals(name))
        return d;
    return null;
  }

  /** Load an installed dictionary. Return [null] if the requested dictionary
      is not installed or the dictionary couldn't be loaded. */
  public Cdict[] load(String dict_name)
  {
    ensure_loaded();
    if (_loaded_dictionaries.containsKey(dict_name))
      return _loaded_dictionaries.get(dict_name);
    Cdict[] dict = load_uncached(dict_name);
    _loaded_dictionaries.put(dict_name, dict);
    return dict;
  }

  public Set<String> get_installed()
  {
    ensure_loaded();
    return _installed_dictionaries;
  }

  /** The selected dictionary for the current layout. */
  public String get_selected(Config config)
  {
    return _shared_prefs.getString(dict_selection_pref_name(config), null);
  }

  /** Set the dictionary returned by [get_selected()] for the current layout. */
  public void set_selected(Config config, String dict_name)
  {
    _shared_prefs.edit()
      .putString(dict_selection_pref_name(config), dict_name)
      .apply();
  }

  public void install(String dict_name, byte[] data) throws IOException
  {
    ensure_loaded();
    String file_name = dict_file_name(dict_name);
    File tmp = _context.getFileStreamPath(file_name + ".tmp");
    try (FileOutputStream outp = new FileOutputStream(tmp))
    {
      outp.write(data);
      outp.getFD().sync();
    }
    if (!tmp.renameTo(_context.getFileStreamPath(file_name)))
      throw new IOException("Failed to install dictionary " + dict_name);
    set_installed(dict_name);
  }

  /** Return the absolute path used to store the dictionary with the given
      name. Return the same result whether the dictionary is installed or not. */
  public File get_install_location(String dict_name)
  {
    return _context.getFileStreamPath(dict_file_name(dict_name));
  }

  /** Declare a dictionary as installed. A dictionary file must exist at the
      path returned by [get_install_location(dict_name)]. */
  public void set_installed(String dict_name)
  {
    ensure_loaded();
    _installed_dictionaries.add(dict_name);
    _loaded_dictionaries.remove(dict_name);
    save();
  }

  public void uninstall(String dict_name)
  {
    ensure_loaded();
    _context.deleteFile(dict_file_name(dict_name));
    _installed_dictionaries.remove(dict_name);
    _loaded_dictionaries.remove(dict_name);
    save();
  }

  /** Private */

  Context _context;
  Set<String> _installed_dictionaries;
  SharedPreferences _shared_prefs;
  Map<String, Cdict[]> _loaded_dictionaries;

  static Dictionaries _instance = null;

  static final String PREF_INSTALLED_DICTS = "installed";
  static final String PREF_BUNDLED_SEEN = "bundled_seen";
  /** Dictionaries shipped in the APK under assets/dictionaries, gzip-compressed. */
  static final String BUNDLED_DIR = "dictionaries";

  Dictionaries(Context ctx, SharedPreferences prefs)
  {
    _context = ctx;
    _installed_dictionaries = new HashSet();
    _loaded_dictionaries = new TreeMap<String, Cdict[]>();
    ensure_loaded();
  }

  /** Loads preferences and bundled dictionaries when storage is readable. Called again from the
      public methods when the first attempt happened during locked boot (prefs unavailable). */
  void ensure_loaded()
  {
    if (_shared_prefs != null)
      return;
    load_prefs();
    if (_shared_prefs != null)
      preinstall_bundled();
  }

  /** Installs the dictionaries bundled in the APK once each, so they work offline. A dictionary
      the user removes later is not installed again ([PREF_BUNDLED_SEEN]). */
  void preinstall_bundled()
  {
    if (_shared_prefs == null)
      return;
    Set<String> seen = _shared_prefs.getStringSet(PREF_BUNDLED_SEEN, null);
    Set<String> seen_new = seen == null ? new HashSet<String>() : new HashSet<String>(seen);
    boolean changed = false;
    try
    {
      String[] assets = _context.getAssets().list(BUNDLED_DIR);
      if (assets == null)
        return;
      for (String asset : assets)
      {
        if (!asset.endsWith(".dict"))
          continue;
        String dict_name = asset.substring(0, asset.length() - ".dict".length());
        if (seen_new.contains(dict_name))
          continue;
        try
        {
          byte[] data;
          try (InputStream inp = new GZIPInputStream(
              _context.getAssets().open(BUNDLED_DIR + "/" + asset)))
          {
            data = Utils.read_all_bytes(inp);
          }
          Cdict.of_bytes(data); // Check that the dictionary can load.
          install(dict_name, data);
          seen_new.add(dict_name);
          changed = true;
        }
        catch (Exception e)
        {
          Logs.exn("Bundled dictionary " + dict_name, e);
        }
      }
    }
    catch (IOException e)
    {
      Logs.exn("Bundled dictionaries", e);
    }
    if (changed)
      _shared_prefs.edit().putStringSet(PREF_BUNDLED_SEEN, seen_new).commit();
  }

  void load_prefs()
  {
    _shared_prefs = null;
    try
    {
      _shared_prefs =
        _context.getSharedPreferences("dictionaries", Context.MODE_PRIVATE);
      Set<String> s = _shared_prefs.getStringSet(PREF_INSTALLED_DICTS, null);
      if (s != null)
        _installed_dictionaries.addAll(s);
    }
    catch (Exception e)
    {
      Logs.exn("", e);
    }
  }

  Cdict[] load_uncached(String dict_name)
  {
    if (!_installed_dictionaries.contains(dict_name))
      return null;
    try
    {
      byte[] data = Utils.read_all_bytes(
          _context.openFileInput(dict_file_name(dict_name)));
      return Cdict.of_bytes(data);
    }
    catch (IOException e) { return null; }
    catch (Cdict.ConstructionError e) { return null; }
  }

  void save()
  {
    _shared_prefs.edit()
      .putStringSet(PREF_INSTALLED_DICTS, _installed_dictionaries)
      .commit();
  }

  static String dict_file_name(String dict_name)
  {
    return dict_name + ".dict";
  }

  static String dict_selection_pref_name(Config config)
  {
    String lang_tag = (config.device_locales.default_ != null) ?
      config.device_locales.default_.lang_tag : "";
    return "selection:" + lang_tag + "-" + config.current_layout_index();
  }
}
