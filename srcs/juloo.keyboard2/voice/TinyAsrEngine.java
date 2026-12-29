package juloo.keyboard2.voice;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** On-device speech recognition with tinyasr (the only speech model). Models are bundled under
    assets/tinyasr (gzip sources in the repo; AGP decompresses them when packaging, so the APK's
    assets are the raw .tzf/.onnx/.bin files). They are copied to private storage once and loaded
    lazily; one language model is kept loaded at a time and released after two minutes without a
    decode. With several candidate languages, tinylid (bundled with tinyasr) detects which one is
    spoken before the tinyasr decode. */
public final class TinyAsrEngine
{
  private static final String TAG = "Unexpected/TinyASR";
  private static final long IDLE_RELEASE_DELAY_MS = 120000L;
  private static final String ASSET_DIR = "tinyasr";
  private static final String VAD_ASSET = "silero_vad.onnx";
  private static final long VAD_SIZE = 2204103L;
  private static final String TINYLID_ASSET = "tinylid.bin";
  private static final long TINYLID_SIZE = 4443098L;
  private static final String EN_RU_UK_ASSET = "en-ru-uk.tzf";
  private static final long EN_RU_UK_SIZE = 38257705L;
  private static final String KA_HY_ASSET = "ka-hy.tzf";
  private static final long KA_HY_SIZE = 41183471L;

  /** Languages the bundled tinyasr models cover, in the order automatic detection lists them. */
  public static final String[] LANGUAGES = { "en", "ru", "uk", "hy", "ka" };
  public static final String ALL_LANGUAGES_SPEC = "en,ru,uk,hy,ka";

  private final Context _context;
  private final AssetManager _assets;
  private final Object _lock = new Object();
  private long _handle;
  private String _loaded_asset;
  private long _lid_handle;
  private ScheduledExecutorService _scheduler;
  private ScheduledFuture<?> _pending_release;
  private long _release_generation;

  public TinyAsrEngine(Context context)
  {
    _context = context.getApplicationContext();
    _assets = _context.getAssets();
  }

  /** The bundled model covering [language], or null when tinyasr has no model for it. */
  static String model_asset(String language)
  {
    if (language == null)
      return null;
    switch (language)
    {
      case "en": case "ru": case "uk":
        return EN_RU_UK_ASSET;
      case "hy": case "ka":
        return KA_HY_ASSET;
      default:
        return null;
    }
  }

  public static boolean supports(String language)
  {
    return model_asset(language) != null;
  }

  private static long model_size(String asset)
  {
    return KA_HY_ASSET.equals(asset) ? KA_HY_SIZE : EN_RU_UK_SIZE;
  }

  /** Parses a language spec: one code, or a comma-separated candidate list for automatic detection. */
  static String[] candidates_of(String spec)
  {
    String normalized = HexSpeech.normalizeLanguage(spec);
    if ("auto".equals(normalized))
      return LANGUAGES.clone();
    LinkedHashSet<String> out = new LinkedHashSet<String>();
    for (String code : normalized.split(","))
      if (supports(code))
        out.add(code);
    if (out.isEmpty())
      return LANGUAGES.clone();
    return out.toArray(new String[out.size()]);
  }

  /** Loads the engine ahead of a dictation: the one model for a single code, else the language
      detector. Call from a worker thread. */
  public boolean prepare(String language_spec)
  {
    synchronized (_lock)
    {
      String[] candidates = candidates_of(language_spec);
      boolean ok = candidates.length == 1
          ? ensure_loaded_locked(candidates[0])
          : ensure_lid_locked();
      if (ok)
        schedule_release_locked();
      return ok;
    }
  }

  /** Transcribes [pcm] (16 kHz mono shorts) in the given language spec; null on failure. */
  public String decode(short[] pcm, int count, String language_spec)
  {
    synchronized (_lock)
    {
      String[] candidates = candidates_of(language_spec);
      String language;
      if (candidates.length == 1)
      {
        language = candidates[0];
      }
      else
      {
        if (!ensure_lid_locked())
          return null;
        language = TinyAsrNative.lidDetect(_lid_handle, pcm, count, join(candidates));
        if (language == null || !contains(candidates, language))
        {
          Log.w(TAG, "Language detection failed for " + language_spec);
          return null;
        }
        Log.i(TAG, "Detected language=" + language);
      }
      if (!ensure_loaded_locked(language))
        return null;
      byte[] json = TinyAsrNative.decode(_handle, pcm, count, language);
      schedule_release_locked();
      if (json == null)
      {
        Log.w(TAG, "tinyasr decode failed");
        return null;
      }
      try
      {
        return join_text(new String(json, StandardCharsets.UTF_8));
      }
      catch (JSONException e)
      {
        Log.w(TAG, "Unreadable tinyasr transcript", e);
        return null;
      }
    }
  }

  /** Joins the "text" fields of tinyasr's word events into one space-separated transcript. */
  static String join_text(String json) throws JSONException
  {
    JSONArray events = new JSONArray(json);
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < events.length(); i++)
    {
      JSONObject event = events.optJSONObject(i);
      if (event == null)
        continue;
      String text = event.optString("text", "");
      if (text.isEmpty())
        continue;
      if (out.length() > 0)
        out.append(' ');
      out.append(text);
    }
    return out.toString().trim();
  }

  private static String join(String[] values)
  {
    StringBuilder out = new StringBuilder();
    for (String value : values)
    {
      if (out.length() > 0)
        out.append(',');
      out.append(value);
    }
    return out.toString();
  }

  private static boolean contains(String[] values, String value)
  {
    for (String candidate : values)
      if (candidate.equalsIgnoreCase(value))
        return true;
    return false;
  }

  private boolean ensure_lid_locked()
  {
    if (_lid_handle != 0)
      return true;
    try
    {
      File vad = extract(VAD_ASSET, VAD_SIZE);
      File lid = extract(TINYLID_ASSET, TINYLID_SIZE);
      long handle = TinyAsrNative.lidLoad(lid.getAbsolutePath(), vad.getAbsolutePath());
      if (handle == 0)
      {
        Log.e(TAG, "Failed to load language detector");
        return false;
      }
      _lid_handle = handle;
      return true;
    }
    catch (IOException | RuntimeException | UnsatisfiedLinkError e)
    {
      Log.e(TAG, "Failed to prepare language detector", e);
      return false;
    }
  }

  private boolean ensure_loaded_locked(String language)
  {
    String asset = model_asset(language);
    if (asset == null)
      return false;
    if (_handle != 0 && asset.equals(_loaded_asset))
      return true;
    free_model_locked();
    try
    {
      File vad = extract(VAD_ASSET, VAD_SIZE);
      File asr = extract(asset, model_size(asset));
      long handle = TinyAsrNative.load(asr.getAbsolutePath(), vad.getAbsolutePath());
      if (handle == 0)
      {
        Log.e(TAG, "Failed to load model " + asset);
        return false;
      }
      _handle = handle;
      _loaded_asset = asset;
      return true;
    }
    catch (IOException | RuntimeException | UnsatisfiedLinkError e)
    {
      Log.e(TAG, "Failed to prepare model " + asset, e);
      return false;
    }
  }

  private File extract(String asset, long expected_size) throws IOException
  {
    File dir = new File(_context.getFilesDir(), ASSET_DIR);
    if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
      throw new IOException("Cannot create " + dir);
    File out = new File(dir, asset);
    if (out.isFile() && out.length() == expected_size)
      return out;
    File tmp = new File(dir, asset + ".tmp");
    try (InputStream in = _assets.open(ASSET_DIR + "/" + asset);
         FileOutputStream os = new FileOutputStream(tmp))
    {
      byte[] buf = new byte[65536];
      int n;
      while ((n = in.read(buf)) > 0)
        os.write(buf, 0, n);
      os.getFD().sync();
    }
    if (!tmp.renameTo(out))
      throw new IOException("Cannot move " + tmp + " to " + out);
    if (out.length() != expected_size)
      throw new IOException("Unexpected size for " + asset + ": " + out.length());
    return out;
  }

  private void free_model_locked()
  {
    if (_handle != 0)
      TinyAsrNative.free(_handle);
    _handle = 0;
    _loaded_asset = null;
  }

  private void free_locked()
  {
    free_model_locked();
    if (_lid_handle != 0)
      TinyAsrNative.lidFree(_lid_handle);
    _lid_handle = 0;
  }

  private void schedule_release_locked()
  {
    cancel_release_locked();
    if (_scheduler == null)
    {
      _scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory()
      {
        @Override
        public Thread newThread(Runnable runnable)
        {
          Thread thread = new Thread(runnable, "tinyasr-release");
          thread.setDaemon(true);
          return thread;
        }
      });
    }
    final long generation = ++_release_generation;
    _pending_release = _scheduler.schedule(new Runnable()
    {
      @Override
      public void run()
      {
        release_if_due(generation);
      }
    }, IDLE_RELEASE_DELAY_MS, TimeUnit.MILLISECONDS);
  }

  private void cancel_release_locked()
  {
    if (_pending_release != null)
    {
      _pending_release.cancel(false);
      _pending_release = null;
    }
  }

  private void release_if_due(long generation)
  {
    synchronized (_lock)
    {
      if (generation != _release_generation)
        return;
      free_locked();
      _pending_release = null;
      if (_scheduler != null)
      {
        _scheduler.shutdown();
        _scheduler = null;
      }
    }
  }
}
