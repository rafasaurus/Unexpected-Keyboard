package juloo.keyboard2.voice;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** On-device speech recognition with tinyasr (models bundled under assets/tinyasr; AGP decompresses
    the .gz files when packaging, so the APK's assets are the raw .tzf/.onnx files). The models are
    copied to private storage once and loaded lazily; one language group is kept loaded at a time and
    released after two minutes without a decode. */
public final class TinyAsrEngine
{
  private static final String TAG = "Unexpected/TinyASR";
  private static final long IDLE_RELEASE_DELAY_MS = 120000L;
  private static final String ASSET_DIR = "tinyasr";
  private static final String VAD_ASSET = "silero_vad.onnx";
  private static final long VAD_SIZE = 2204103L;
  private static final String EN_RU_UK_ASSET = "en-ru-uk.tzf";
  private static final long EN_RU_UK_SIZE = 38257705L;
  private static final String KA_HY_ASSET = "ka-hy.tzf";
  private static final long KA_HY_SIZE = 41183471L;

  private final Context _context;
  private final AssetManager _assets;
  private final Object _lock = new Object();
  private long _handle;
  private String _loaded_asset;
  private ScheduledExecutorService _scheduler;
  private ScheduledFuture<?> _pending_release;
  private long _release_generation;

  public TinyAsrEngine(Context context)
  {
    _context = context.getApplicationContext();
    _assets = _context.getAssets();
  }

  /** The small bundled model covering [language], or null when tinyasr has no model for it. */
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

  /** Loads the model for [language] ahead of a dictation. Call from a worker thread. */
  public boolean prepare(String language)
  {
    synchronized (_lock)
    {
      if (!ensure_loaded_locked(language))
        return false;
      schedule_release_locked();
      return true;
    }
  }

  /** Transcribes [pcm] (16 kHz mono shorts) in [language]; null on failure. */
  public String decode(short[] pcm, int count, String language)
  {
    synchronized (_lock)
    {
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

  private boolean ensure_loaded_locked(String language)
  {
    String asset = model_asset(language);
    if (asset == null)
      return false;
    if (_handle != 0 && asset.equals(_loaded_asset))
      return true;
    free_locked();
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

  private void free_locked()
  {
    if (_handle != 0)
      TinyAsrNative.free(_handle);
    _handle = 0;
    _loaded_asset = null;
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
