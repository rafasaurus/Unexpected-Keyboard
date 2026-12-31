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
  /** OhanASR-v1-mini (Metric-AI, Apache-2.0): a TinyASR Armenian fine-tune with added en/ru
      language blocks. Selectable for Armenian in the Voice input settings. */
  private static final String OHANASR_ASSET = "ohanasr-v1-mini.tzf";
  private static final long OHANASR_SIZE = 43313753L;
  private static final String HY_MODEL_PREF = "voice_hy_model";
  private static final String HY_MODEL_DEFAULT = "tinyasr";
  /** Audio (2 s) buffered before tinylid picks the language of a multi-language stream. */
  private static final int DETECT_SAMPLES = 32000;
  /** Samples per push when replaying buffered audio into a new stream. */
  private static final int REPLAY_CHUNK = 3200;
  /** RMS (0..1) below which a chunk counts as silence for the language-switch pause check. */
  private static final float SILENCE_RMS = 0.012f;
  /** Silence after speech (0.5 s) that triggers a language check in primary mode. */
  private static final int PAUSE_SILENCE_SAMPLES = 8000;
  /** Confidence tinylid must have to switch the session's language during a dictation. */
  private static final float SWITCH_MIN_P = 0.8f;
  /** Held audio is abandoned back to the current language after 6 s without a decision. */
  private static final int MAX_HOLD_SAMPLES = 96000;
  /** Fresh audio required before asking the detector again while holding. */
  private static final int HOLD_DETECT_STEP = 6400;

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
    return model_asset(language, null);
  }

  /** The model for [language] with the chosen Armenian model preference ("ohanasr" or "tinyasr").
      With OhanASR selected its own en and ru blocks are used too, so switching between hy, en
      and ru stays inside one loaded model. */
  static String model_asset(String language, String hy_model)
  {
    if (language == null)
      return null;
    boolean ohanasr = "ohanasr".equals(hy_model);
    switch (language)
    {
      case "en": case "ru":
        return ohanasr ? OHANASR_ASSET : EN_RU_UK_ASSET;
      case "uk":
        return EN_RU_UK_ASSET;
      case "hy":
        return ohanasr ? OHANASR_ASSET : KA_HY_ASSET;
      case "ka":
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
    if (OHANASR_ASSET.equals(asset))
      return OHANASR_SIZE;
    return KA_HY_ASSET.equals(asset) ? KA_HY_SIZE : EN_RU_UK_SIZE;
  }

  private String selected_asset(String language)
  {
    String hy_model = juloo.keyboard2.DirectBootAwarePreferences.get_shared_preferences(_context)
        .getString(HY_MODEL_PREF, HY_MODEL_DEFAULT);
    return model_asset(language, hy_model);
  }

  /** Whether the spec marks its first language as primary ("!hy,en,ru"): the session opens in it
      at once and may switch to the other candidates while the speaker talks. */
  static boolean primary_mode(String spec)
  {
    return HexSpeech.normalizeLanguage(spec).startsWith("!");
  }

  /** Parses a language spec: one code, a comma-separated candidate list for automatic detection,
      or a "!"-prefixed list whose first language is primary. */
  static String[] candidates_of(String spec)
  {
    String normalized = HexSpeech.normalizeLanguage(spec);
    if (normalized.startsWith("!"))
      normalized = normalized.substring(1).trim();
    if ("auto".equals(normalized) || normalized.isEmpty())
      return LANGUAGES.clone();
    LinkedHashSet<String> out = new LinkedHashSet<String>();
    for (String code : normalized.split(","))
      if (supports(code))
        out.add(code);
    if (out.isEmpty())
      return LANGUAGES.clone();
    return out.toArray(new String[out.size()]);
  }

  /** The language code of a tinylid result ("hy" or "hy|0.93"). */
  static String lid_language(String raw)
  {
    if (raw == null)
      return null;
    int bar = raw.indexOf('|');
    return bar < 0 ? raw : raw.substring(0, bar);
  }

  /** The probability of a tinylid result ("hy|0.93"), 1 when absent, 0 when unreadable. */
  static float lid_probability(String raw)
  {
    if (raw == null)
      return 0f;
    int bar = raw.indexOf('|');
    if (bar < 0)
      return 1f;
    try
    {
      return Float.parseFloat(raw.substring(bar + 1));
    }
    catch (NumberFormatException e)
    {
      return 0f;
    }
  }

  /** Loads the engine ahead of a dictation: the one model for a single code, else the language
      detector. Call from a worker thread. */
  public boolean prepare(String language_spec)
  {
    synchronized (_lock)
    {
      String[] candidates = candidates_of(language_spec);
      boolean ok;
      if (primary_mode(language_spec) && candidates.length > 1)
        ok = ensure_loaded_locked(candidates[0]) && ensure_lid_locked();
      else
        ok = candidates.length == 1
            ? ensure_loaded_locked(candidates[0])
            : ensure_lid_locked();
      if (ok)
        schedule_release_locked();
      return ok;
    }
  }

  /** Starts a live streaming recognition. With one language the session opens at once; with several
      candidates the first two seconds are buffered until tinylid picks the language. A primary
      ("!") spec opens its first language at once and switches between candidates on pauses. */
  public Stream stream_start(String language_spec)
  {
    synchronized (_lock)
    {
      String[] candidates = candidates_of(language_spec);
      boolean primary = primary_mode(language_spec) && candidates.length > 1;
      Stream stream = new Stream(candidates, primary);
      if (primary)
      {
        if (!open_stream_locked(stream, candidates[0]))
          return null;
      }
      else if (candidates.length == 1 && !open_stream_locked(stream, candidates[0]))
      {
        return null;
      }
      schedule_release_locked();
      return stream;
    }
  }

  private boolean open_stream_locked(Stream stream, String language)
  {
    if (!ensure_loaded_locked(language))
      return false;
    long session = TinyAsrNative.sessionNew(_handle, language);
    if (session == 0)
    {
      Log.e(TAG, "Failed to start tinyasr session for " + language);
      return false;
    }
    stream._session = session;
    stream._language = language;
    return true;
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
        language = lid_language(TinyAsrNative.lidDetect(_lid_handle, pcm, count, join(candidates)));
        if (language == null || !contains(candidates, language))
        {
          if (primary_mode(language_spec))
            language = candidates[0];
          else
          {
            Log.w(TAG, "Language detection failed for " + language_spec);
            return null;
          }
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
    String asset = selected_asset(language);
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

  private static void append_words(StringBuilder out, JSONArray words)
  {
    if (words == null)
      return;
    for (int i = 0; i < words.length(); i++)
    {
      JSONObject word = words.optJSONObject(i);
      if (word == null)
        continue;
      String text = word.optString("text", "");
      if (text.isEmpty())
        continue;
      boolean join = word.optBoolean("join", false);
      if (out.length() > 0 && !join)
        out.append(' ');
      out.append(text);
    }
  }

  private static void copy_words(JSONArray dst, JSONArray src) throws JSONException
  {
    if (src == null)
      return;
    for (int i = 0; i < src.length(); i++)
      dst.put(src.opt(i));
  }

  /** A live streaming recognition: partial words are reported as they come, committed words when
      tinyasr freezes them, and the full text after [finish]. Only one thread calls it at a time.
      In primary mode the session opens in the first candidate at once; after a pause, tinylid
      checks the next speech and the session switches to another candidate language when it
      confidently hears one. */
  public final class Stream
  {
    private final String[] _candidates;
    private final boolean _primary_switch;
    private short[] _buffer;
    private int _buffered;
    private long _session;
    private String _language;
    private boolean _failed;
    private boolean _done;
    private final StringBuilder _committed = new StringBuilder();
    private JSONArray _partial = new JSONArray();
    private String _display = "";
    /** Primary mode: speech heard since the last check, silence accumulated since it ended. */
    private boolean _voiced;
    private int _silence;
    /** Primary mode: audio after a pause is held until its language is decided. */
    private boolean _hold;
    private boolean _hold_voiced;
    private int _last_detect_len;

    Stream(String[] candidates, boolean primary_switch)
    {
      _candidates = candidates;
      _primary_switch = primary_switch;
    }

    /** Pushes a chunk of 16 kHz mono audio; returns the display text when it changed, else null. */
    public String push(short[] pcm, int offset, int count)
    {
      if (_done || _failed || count <= 0)
        return null;
      synchronized (_lock)
      {
        if (_hold)
        {
          append_buffer(pcm, offset, count);
          if (rms(pcm, offset, count) >= SILENCE_RMS)
            _hold_voiced = true;
          schedule_release_locked();
          return hold_push_locked();
        }
        if (_session == 0)
        {
          append_buffer(pcm, offset, count);
          if (_buffered < DETECT_SAMPLES)
            return null;
          if (!open_from_buffer_locked())
            return null;
          schedule_release_locked();
          return update_display();
        }
        byte[] bytes = TinyAsrNative.sessionPush(_session, pcm, offset, count);
        schedule_release_locked();
        String result = apply_events(bytes);
        if (_primary_switch)
          track_pause_locked(pcm, offset, count);
        return result;
      }
    }

    /** Ends the recognition and returns the complete text, or null on failure. */
    public String finish()
    {
      synchronized (_lock)
      {
        if (_done)
          return _display;
        _done = true;
        if (_failed)
          return null;
        if (_hold && _buffered > 0)
        {
          if (!ensure_lid_locked())
            return null;
          String raw = TinyAsrNative.lidDetect(_lid_handle, _buffer, _buffered, join(_candidates));
          String detected = lid_language(raw);
          float p = lid_probability(raw);
          if (detected != null && !detected.equals(_language)
              && contains(_candidates, detected) && p >= SWITCH_MIN_P)
          {
            if (!switch_session_locked(detected))
              return null;
          }
          replay_buffer_locked();
        }
        if (_session == 0 && _buffered > 0 && !open_from_buffer_locked())
          return null;
        if (_session == 0)
          return null;
        byte[] bytes = TinyAsrNative.sessionFinish(_session);
        apply_events(bytes);
        close_session_locked();
        schedule_release_locked();
        _buffer = null;
        _buffered = 0;
        _display = build_display();
        return _display;
      }
    }

    /** Discards the stream, freeing the native session. */
    public void cancel()
    {
      synchronized (_lock)
      {
        _done = true;
        close_session_locked();
        _buffer = null;
        _buffered = 0;
        _hold = false;
        _hold_voiced = false;
        _partial = new JSONArray();
        _committed.setLength(0);
        _display = "";
      }
    }

    private float rms(short[] pcm, int offset, int count)
    {
      double sum = 0;
      for (int i = 0; i < count; i++)
      {
        double sample = pcm[offset + i] / 32768.0;
        sum += sample * sample;
      }
      return (float) Math.sqrt(sum / count);
    }

    private void track_pause_locked(short[] pcm, int offset, int count)
    {
      if (rms(pcm, offset, count) >= SILENCE_RMS)
      {
        _voiced = true;
        _silence = 0;
        return;
      }
      if (!_voiced)
        return;
      _silence += count;
      if (_silence >= PAUSE_SILENCE_SAMPLES)
      {
        _hold = true;
        _hold_voiced = false;
        _voiced = false;
        _silence = 0;
        _last_detect_len = 0;
        _buffer = null;
        _buffered = 0;
        Log.i(TAG, "Streaming pause: checking language");
      }
    }

    private String hold_push_locked()
    {
      if (_buffered < DETECT_SAMPLES)
        return null;
      if (_buffered < MAX_HOLD_SAMPLES && _buffered - _last_detect_len < HOLD_DETECT_STEP)
        return null;
      _last_detect_len = _buffered;
      if (!ensure_lid_locked())
      {
        _failed = true;
        return null;
      }
      String raw = TinyAsrNative.lidDetect(_lid_handle, _buffer, _buffered, join(_candidates));
      String detected = lid_language(raw);
      float p = lid_probability(raw);
      if (detected != null && contains(_candidates, detected))
      {
        if (detected.equals(_language))
        {
          replay_buffer_locked();
          return update_display();
        }
        if (p >= SWITCH_MIN_P)
        {
          if (!switch_session_locked(detected))
            return null;
          replay_buffer_locked();
          return update_display();
        }
      }
      if (_buffered >= MAX_HOLD_SAMPLES)
      {
        replay_buffer_locked();
        return update_display();
      }
      return null;
    }

    private void replay_buffer_locked()
    {
      for (int off = 0; off < _buffered; off += REPLAY_CHUNK)
      {
        int n = Math.min(_buffered - off, REPLAY_CHUNK);
        apply_events(TinyAsrNative.sessionPush(_session, _buffer, off, n));
      }
      _hold = false;
      _voiced = _hold_voiced;
      _hold_voiced = false;
      _silence = 0;
      _last_detect_len = 0;
      _buffer = null;
      _buffered = 0;
    }

    private boolean switch_session_locked(String language)
    {
      Log.i(TAG, "Streaming switch language=" + language);
      apply_events(TinyAsrNative.sessionFinish(_session));
      close_session_locked();
      if (!ensure_loaded_locked(language))
      {
        _failed = true;
        return false;
      }
      long session = TinyAsrNative.sessionNew(_handle, language);
      if (session == 0)
      {
        _failed = true;
        return false;
      }
      _session = session;
      _language = language;
      _partial = new JSONArray();
      return true;
    }

    private void append_buffer(short[] pcm, int offset, int count)
    {
      if (_buffer == null)
        _buffer = new short[Math.max(DETECT_SAMPLES * 2, count)];
      if (_buffered + count > _buffer.length)
        _buffer = java.util.Arrays.copyOf(_buffer,
            Math.max(_buffer.length * 2, _buffered + count));
      System.arraycopy(pcm, offset, _buffer, _buffered, count);
      _buffered += count;
    }

    private boolean open_from_buffer_locked()
    {
      if (!ensure_lid_locked())
      {
        _failed = true;
        return false;
      }
      String detected = lid_language(TinyAsrNative.lidDetect(_lid_handle, _buffer, _buffered, join(_candidates)));
      if (detected == null || !contains(_candidates, detected))
        return false; // no speech yet (or nothing matched): keep buffering and retry
      if (!open_stream_locked(this, detected))
      {
        _failed = true;
        return false;
      }
      Log.i(TAG, "Streaming language=" + detected);
      for (int off = 0; off < _buffered; off += REPLAY_CHUNK)
      {
        int n = Math.min(_buffered - off, REPLAY_CHUNK);
        apply_events(TinyAsrNative.sessionPush(_session, _buffer, off, n));
      }
      _buffer = null;
      _buffered = 0;
      return true;
    }

    private String apply_events(byte[] bytes)
    {
      if (bytes == null)
        return update_display();
      String json = new String(bytes, StandardCharsets.UTF_8);
      try
      {
        JSONArray events = new JSONArray(json);
        for (int i = 0; i < events.length(); i++)
        {
          JSONObject event = events.optJSONObject(i);
          if (event == null)
            continue;
          String type = event.optString("type", "");
          if ("commit".equals(type))
          {
            append_words(_committed, event.optJSONArray("words"));
          }
          else if ("replace".equals(type))
          {
            _committed.setLength(0);
            append_words(_committed, event.optJSONArray("words"));
          }
          else if ("partial".equals(type))
          {
            JSONArray partial = new JSONArray();
            copy_words(partial, event.optJSONArray("open"));
            copy_words(partial, event.optJSONArray("tail"));
            _partial = partial;
          }
        }
      }
      catch (JSONException e)
      {
        Log.w(TAG, "Bad tinyasr stream events", e);
      }
      return update_display();
    }

    private String build_display()
    {
      StringBuilder out = new StringBuilder(_committed);
      append_words(out, _partial);
      return out.toString().trim();
    }

    private String update_display()
    {
      String text = build_display();
      if (text.equals(_display))
        return null;
      _display = text;
      return text;
    }

    private void close_session_locked()
    {
      if (_session != 0)
        TinyAsrNative.sessionFree(_session);
      _session = 0;
      _language = null;
    }
  }
}
