package juloo.keyboard2.voice;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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
  /** Adaptive voice threshold is max(SILENCE_RMS, noise floor * this factor). */
  private static final float NOISE_FLOOR_FACTOR = 2.5f;
  /** Slow background-RMS envelope rates per chunk (quiet chunks fall fast, loud ones barely rise). */
  private static final float NOISE_FLOOR_UP = 0.005f;
  private static final float NOISE_FLOOR_DOWN = 0.25f;
  /** Silence after speech (0.5 s) that triggers a language check in primary mode. */
  private static final int PAUSE_SILENCE_SAMPLES = 8000;
  /** Confidence tinylid must have to switch the session's language during a dictation. */
  private static final float SWITCH_MIN_P = 0.8f;
  /** Held audio is abandoned back to the current language after 6 s without a decision. */
  private static final int MAX_HOLD_SAMPLES = 96000;
  /** Fresh audio required before asking the detector again while holding. */
  private static final int HOLD_DETECT_STEP = 6400;
  /** Batch segmentation frame (20 ms at 16 kHz). */
  private static final int SEGMENT_FRAME_SAMPLES = 320;
  /** Short silence kept in front of speech when bounding buffered audio. */
  private static final int PREROLL_SAMPLES = 3200;

  /** Languages the bundled tinyasr models cover, in the order automatic detection lists them. */
  public static final String[] LANGUAGES = { "en", "ru", "uk", "hy", "ka" };
  public static final String ALL_LANGUAGES_SPEC = "en,ru,uk,hy,ka";

  private final Context _context;
  private final AssetManager _assets;
  private final Object _lock = new Object();
  private long _handle;
  private String _loaded_asset;
  private final HashMap<String, Long> _spare = new HashMap<String, Long>();
  private String _english_words;
  private Set<String> _russian_words;
  private Set<String> _armenian_words;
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

  /** The candidate matching [language] (case-insensitive), or null when it is not listed. */
  static String candidate_language(String[] candidates, String language)
  {
    if (candidates == null || language == null)
      return null;
    String trimmed = language.trim();
    for (String candidate : candidates)
      if (candidate.equalsIgnoreCase(trimmed))
        return candidate;
    return null;
  }

  /** The listed candidate tinylid confidently identified in [raw] ("hy|0.93"), or null when the result
      is missing, unlisted, or below SWITCH_MIN_P. Confidence is required both to keep and to switch. */
  static String confident_detection(String[] candidates, String raw)
  {
    String detected = lid_language(raw);
    if (detected == null || lid_probability(raw) < SWITCH_MIN_P)
      return null;
    return candidate_language(candidates, detected);
  }

  /** Language for a batch speech segment in a primary ("!") spec: keep [current] unless tinylid
      confidently detects another listed candidate. */
  static String segment_language(String current, String[] candidates, String raw)
  {
    String confident = confident_detection(candidates, raw);
    return confident != null ? confident : current;
  }

  /** Retry an empty segment with the detector's other listed language, even when uncertain.
      Never retry a failed decode or override a nonempty result. */
  static String empty_retry_language(String current, String[] candidates, String raw, String text)
  {
    if (text == null || !text.trim().isEmpty())
      return null;
    String detected = candidate_language(candidates, lid_language(raw));
    return detected == null || detected.equals(current) ? null : detected;
  }

  /** Root-mean-square level (0..1) of [count] samples starting at [offset]. */
  static float rms_of(short[] pcm, int offset, int count)
  {
    if (count <= 0)
      return 0f;
    double sum = 0;
    for (int i = 0; i < count; i++)
    {
      double sample = pcm[offset + i] / 32768.0;
      sum += sample * sample;
    }
    return (float) Math.sqrt(sum / count);
  }

  /** Splits [pcm] into speech segments separated by at least PAUSE_SILENCE_SAMPLES of silence, using
      fixed SILENCE_RMS frames. Returns {start, end} pairs (end exclusive); empty when all is silent. */
  static int[][] speech_segments(short[] pcm, int count)
  {
    if (pcm == null || count <= 0)
      return new int[0][];
    if (count > pcm.length)
      count = pcm.length;
    ArrayList<int[]> segments = new ArrayList<int[]>();
    int segment_start = -1;
    int segment_end = -1;
    int silence_run = 0;
    for (int start = 0; start < count; start += SEGMENT_FRAME_SAMPLES)
    {
      int n = Math.min(SEGMENT_FRAME_SAMPLES, count - start);
      boolean voiced = rms_of(pcm, start, n) >= SILENCE_RMS;
      if (voiced)
      {
        if (segment_start < 0)
          segment_start = start;
        segment_end = start + n;
        silence_run = 0;
      }
      else if (segment_start >= 0)
      {
        silence_run += n;
        if (silence_run >= PAUSE_SILENCE_SAMPLES)
        {
          segments.add(new int[] { segment_start, segment_end });
          segment_start = -1;
          segment_end = -1;
          silence_run = 0;
        }
      }
    }
    if (segment_start >= 0)
      segments.add(new int[] { segment_start, segment_end });
    return segments.toArray(new int[segments.size()][]);
  }

  /** Adaptive voice-activity threshold: never below the fixed silence floor. */
  static float voice_threshold(float noise_floor)
  {
    return Math.max(SILENCE_RMS, noise_floor * NOISE_FLOOR_FACTOR);
  }

  static boolean is_voiced(float level, float noise_floor)
  {
    return level >= voice_threshold(noise_floor);
  }

  /** Slow background-RMS envelope: rises slowly on loud chunks (so speech barely raises it), falls
      quickly toward quieter ones. */
  static float update_noise_floor(float floor, float level)
  {
    float alpha = level < floor ? NOISE_FLOOR_DOWN : NOISE_FLOOR_UP;
    return floor + (level - floor) * alpha;
  }

  /** Whether [voiced_samples] of newly held/auto audio justify a tinylid attempt. */
  static boolean detect_due(int voiced_samples, int last_detect_voiced)
  {
    return voiced_samples >= DETECT_SAMPLES
        && voiced_samples - last_detect_voiced >= HOLD_DETECT_STEP;
  }

  /** Voiced audio or the bounded stored window ends a primary-mode hold. */
  static boolean hold_cap_reached(int voiced_samples, int stored_samples)
  {
    return voiced_samples >= MAX_HOLD_SAMPLES
        || stored_samples >= MAX_HOLD_SAMPLES + PREROLL_SAMPLES;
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
      Stream stream = new Stream(candidates);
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
    return decode(pcm, count, language_spec, 0L);
  }

  /** Transcribes [pcm] (16 kHz mono shorts) in the given language spec; [job] is the cooperative
      cancellation id passed to [abort] (0 = not cancellable); null on failure or cancellation. */
  public String decode(short[] pcm, int count, String language_spec, long job)
  {
    synchronized (_lock)
    {
      if (pcm == null || count <= 0)
        return null;
      if (count > pcm.length)
        count = pcm.length;
      String[] candidates = candidates_of(language_spec);
      if (candidates.length > 1 || "hy".equals(candidates[0]))
        return decode_tracked_locked(pcm, count, language_spec, job);
      return decode_one_locked(pcm, count, candidates[0], job);
    }
  }

  /** Track each phrase with Munvard's detector and decoder-fit based language selection. */
  private String decode_tracked_locked(short[] pcm, int count, String spec, long job)
  {
    String[] candidates = candidates_of(spec);
    LanguageTracker tracker = track(spec, job);
    PhraseSplitter splitter = candidates.length > 1
        ? new PhraseSplitter(19200, 8000) : new PhraseSplitter(64000);
    StringBuilder result = new StringBuilder();
    for (int offset = 0; offset < count; offset += 320)
    {
      int n = Math.min(320, count - offset);
      short[] frame = Arrays.copyOfRange(pcm, offset, offset + n);
      short[] phrase = splitter.add(frame, n);
      if (phrase != null && !append_tracked(result, tracker, phrase))
        return null;
    }
    short[] tail = splitter.rest();
    if (tail.length > 0 && !append_tracked(result, tracker, tail))
      return null;
    return result.toString().trim();
  }

  private static boolean append_tracked(StringBuilder result, LanguageTracker tracker, short[] pcm)
  {
    if (pcm.length == 0)
      return true;
    String text = tracker.decode(pcm, pcm.length);
    if (text == null)
      return false;
    if (!text.isEmpty())
    {
      if (result.length() > 0)
        result.append(' ');
      result.append(text);
    }
    return true;
  }

  private LanguageTracker track(String language_spec, final long job)
  {
    final String[] candidates = candidates_of(language_spec);
    return new LanguageTracker(candidates, new LanguageTracker.Ear()
    {
      public float[] listen(short[] pcm, int from, int to)
      {
        if (!ensure_lid_locked())
          return null;
        return TinyAsrNative.lidProbabilities(_lid_handle, pcm, from, to - from,
            join(candidates));
      }

      public LanguageTracker.Heard decode(short[] pcm, int from, int to, String language)
      {
        short[] part = from == 0 ? pcm : Arrays.copyOfRange(pcm, from, to);
        if (!ensure_loaded_locked(language))
          return null;
        TinyAsrNative.takeFit();
        List<LanguageTracker.Word> words =
            decode_words_locked(part, to - from, language, english_words(), job);
        if (words == null)
          return null;
        return new LanguageTracker.Heard(words, TinyAsrNative.takeFit());
      }

      public List<LanguageTracker.Word> decode_russian_words(short[] pcm, int from, int to)
      {
        short[] part = from == 0 ? pcm : Arrays.copyOfRange(pcm, from, to);
        if (!ensure_model_locked(OHANASR_ASSET))
          return null;
        return decode_words_locked(part, to - from, "ru", null, job);
      }

      public Set<String> common_russian()
      {
        if (_russian_words == null)
          _russian_words = word_set("russian_words.txt");
        return _russian_words;
      }

      public Set<String> common_armenian()
      {
        if (_armenian_words == null)
          _armenian_words = word_set("armenian_words.txt");
        return _armenian_words;
      }
    }, primary_mode(language_spec));
  }

  /** Batch decode for any multi-language spec: split at pauses. A primary ("!") spec starts in
      its first language; an automatic one takes the first segment's tinylid language (or the
      first candidate when detection fails). Later segments switch only when tinylid is
      confident about another candidate. */
  private String decode_segmented_locked(short[] pcm, int count, String[] candidates,
      boolean primary, long job)
  {
    int[][] segments = speech_segments(pcm, count);
    boolean lid_ready = ensure_lid_locked();
    if (!lid_ready)
      Log.w(TAG, "Language detector unavailable");
    String current = primary ? candidates[0] : null;
    if (segments.length == 0)
    {
      String fallback = current != null ? current : candidates[0];
      Log.i(TAG, "No speech segments; falling back to " + fallback);
      return decode_one_locked(pcm, count, fallback, job);
    }
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < segments.length; i++)
    {
      int start = segments[i][0];
      int end = segments[i][1];
      short[] segment = (start == 0 && end == count)
          ? pcm : Arrays.copyOfRange(pcm, start, end);
      int segment_count = end - start;
      String raw = null;
      if (lid_ready)
      {
        raw = TinyAsrNative.lidDetect(_lid_handle, segment, segment_count,
            join(candidates));
        if (current == null)
        {
          String detected = candidate_language(candidates, lid_language(raw));
          current = detected != null ? detected : candidates[0];
          Log.i(TAG, "First segment language=" + current);
        }
        else
        {
          String chosen = segment_language(current, candidates, raw);
          if (!chosen.equals(current))
            Log.i(TAG, "Segment language=" + chosen);
          current = chosen;
        }
      }
      else if (current == null)
      {
        current = candidates[0];
      }
      String text = decode_one_locked(segment, segment_count, current, job);
      if (text == null)
        return null;
      String retry = empty_retry_language(current, candidates, raw, text);
      if (retry != null)
      {
        String retried = decode_one_locked(segment, segment_count, retry, job);
        if (retried == null)
          return null;
        if (!retried.trim().isEmpty())
        {
          current = retry;
          text = retried;
        }
      }
      if (!text.isEmpty())
      {
        if (out.length() > 0)
          out.append(' ');
        out.append(text);
      }
    }
    return out.toString().trim();
  }

  private String decode_one_locked(short[] pcm, int count, String language, long job)
  {
    if (!ensure_loaded_locked(language))
      return null;
    byte[] json = TinyAsrNative.decode(_handle, pcm, count, language, null, job);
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

  /** Requests cooperative cancellation of the batch decode running for [job]. */
  public void abort(long job)
  {
    TinyAsrNative.abort(job);
  }

  private List<LanguageTracker.Word> decode_words_locked(short[] pcm, int count,
      String language, String phrases, long job)
  {
    byte[] json = TinyAsrNative.decode(_handle, pcm, count, language, phrases, job);
    schedule_release_locked();
    if (json == null)
      return null;
    try
    {
      JSONArray events = new JSONArray(new String(json, StandardCharsets.UTF_8));
      List<LanguageTracker.Word> words = new ArrayList<LanguageTracker.Word>();
      for (int i = 0; i < events.length(); i++)
      {
        JSONObject word = events.getJSONObject(i);
        words.add(new LanguageTracker.Word(word.optString("text", ""),
            (float)word.optDouble("start", 0.), (float)word.optDouble("end", 0.),
            (float)word.optDouble("sure", 0.), word.optBoolean("join", false)));
      }
      return words;
    }
    catch (JSONException e)
    {
      Log.w(TAG, "Unreadable tinyasr transcript", e);
      return null;
    }
  }

  private String english_words()
  {
    if (_english_words == null)
      _english_words = read_words("english_words.txt");
    return _english_words;
  }

  private Set<String> word_set(String asset)
  {
    return new HashSet<String>(Arrays.asList(read_words(asset).split("\n")));
  }

  private String read_words(String asset)
  {
    try (InputStream in = _assets.open(ASSET_DIR + "/" + asset))
    {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[65536];
      int n;
      while ((n = in.read(buf)) > 0)
        out.write(buf, 0, n);
      return out.toString("UTF-8");
    }
    catch (IOException e)
    {
      Log.e(TAG, "Cannot read " + asset, e);
      return "";
    }
  }

  /** Joins the "text" fields of tinyasr's word events into one transcript, honouring "join". */
  static String join_text(String json) throws JSONException
  {
    JSONArray events = new JSONArray(json);
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < events.length(); i++)
      append_word(out, events.optJSONObject(i));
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
    return ensure_model_locked(selected_asset(language));
  }

  private boolean ensure_model_locked(String asset)
  {
    if (asset == null)
      return false;
    if (_handle != 0 && asset.equals(_loaded_asset))
      return true;
    if (_handle != 0)
      _spare.put(_loaded_asset, _handle);
    Long spare = _spare.remove(asset);
    _handle = spare == null ? 0 : spare;
    _loaded_asset = spare == null ? null : asset;
    if (_handle != 0)
      return true;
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
    for (long handle : _spare.values())
      TinyAsrNative.free(handle);
    _spare.clear();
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

  /** Appends one word's text, omitting the separating space when tinyasr marked it "join". */
  static void append_word_text(StringBuilder out, String text, boolean join)
  {
    if (text == null || text.isEmpty())
      return;
    if (out.length() > 0 && !join)
      out.append(' ');
    out.append(text);
  }

  private static void append_word(StringBuilder out, JSONObject word)
  {
    if (word == null)
      return;
    append_word_text(out, word.optString("text", ""), word.optBoolean("join", false));
  }

  private static void append_words(StringBuilder out, JSONArray words)
  {
    if (words == null)
      return;
    for (int i = 0; i < words.length(); i++)
      append_word(out, words.optJSONObject(i));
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
      With several candidates the session opens in the first one at once (a primary "!" spec) or
      after tinylid picks the first language (automatic); after a pause, tinylid checks the next
      speech and the session switches to another candidate language when it confidently hears
      one — this works for any multi-language spec, not just a primary one. */
  public final class Stream
  {
    private final String[] _candidates;
    private final boolean _switch_enabled;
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
    private int _hold_voiced_samples;
    private int _hold_leading_silence;
    private int _last_detect_voiced;
    /** Adaptive background-RMS envelope, starting at the fixed silence threshold. */
    private float _noise_floor = SILENCE_RMS / NOISE_FLOOR_FACTOR;
    /** Auto mode before the session opens: voiced audio and leading silence tracking. */
    private int _auto_voiced_samples;
    private int _auto_last_detect_voiced;
    private int _auto_leading_silence;

    Stream(String[] candidates)
    {
      _candidates = candidates;
      _switch_enabled = candidates.length > 1;
    }

    /** Pushes a chunk of 16 kHz mono audio; returns the display text when it changed, else null. */
    public String push(short[] pcm, int offset, int count)
    {
      if (_done || _failed || count <= 0)
        return null;
      synchronized (_lock)
      {
        if (_done || _failed)
          return null;
        boolean voiced = false;
        if (_switch_enabled || _session == 0)
          voiced = classify_voiced_locked(pcm, offset, count);
        if (_hold)
        {
          append_buffer(pcm, offset, count);
          if (voiced)
            _hold_voiced_samples += count;
          else if (_hold_voiced_samples == 0)
            _hold_leading_silence += count;
          trim_hold_silence_locked();
          schedule_release_locked();
          return hold_push_locked();
        }
        if (_session == 0)
        {
          append_buffer(pcm, offset, count);
          track_auto_buffer_locked(voiced, count);
          if (!detect_due(_auto_voiced_samples, _auto_last_detect_voiced))
            return null;
          _auto_last_detect_voiced = _auto_voiced_samples;
          if (!open_from_buffer_locked())
            return null;
          if (_switch_enabled)
            track_pause_locked(voiced, count);
          schedule_release_locked();
          return update_display();
        }
        byte[] bytes = TinyAsrNative.sessionPush(_session, pcm, offset, count);
        schedule_release_locked();
        String result = apply_events(bytes);
        if (_switch_enabled)
          track_pause_locked(voiced, count);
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
        try
        {
          if (_failed)
            return null;
          if (_hold && _buffered > 0)
          {
            String chosen = null;
            if (_hold_voiced_samples >= DETECT_SAMPLES)
            {
              if (!ensure_lid_locked())
                return null;
              String raw = TinyAsrNative.lidDetect(_lid_handle, _buffer, _buffered,
                  join(_candidates));
              chosen = confident_detection(_candidates, raw);
            }
            if (chosen != null && !chosen.equals(_language))
            {
              if (!switch_session_locked(chosen))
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
          _display = build_display();
          return _display;
        }
        finally
        {
          close_session_locked();
          _buffer = null;
          _buffered = 0;
          _hold = false;
          _hold_voiced_samples = 0;
          _hold_leading_silence = 0;
          _last_detect_voiced = 0;
          _auto_voiced_samples = 0;
          _auto_last_detect_voiced = 0;
          _auto_leading_silence = 0;
          schedule_release_locked();
        }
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
        _hold_voiced_samples = 0;
        _hold_leading_silence = 0;
        _last_detect_voiced = 0;
        _auto_voiced_samples = 0;
        _auto_last_detect_voiced = 0;
        _auto_leading_silence = 0;
        _voiced = false;
        _silence = 0;
        _partial = new JSONArray();
        _committed.setLength(0);
        _display = "";
      }
    }

    /** The open session's language, or null when no session is open. */
    public String current_language()
    {
      synchronized (_lock)
      {
        return _language;
      }
    }

    /** True while held audio awaits a language decision in primary mode. */
    public boolean detection_pending()
    {
      synchronized (_lock)
      {
        return _hold;
      }
    }

    /** Forces [language] (one of the candidates) for the rest of the recording: finishes the current
        session, opens the target and drops any held audio without replay. */
    public boolean override_language(String language)
    {
      synchronized (_lock)
      {
        if (_done || _failed)
          return false;
        String target = candidate_language(_candidates, language);
        if (target == null)
          return false;
        clear_hold_locked();
        if (!switch_session_locked(target))
          return false;
        schedule_release_locked();
        return true;
      }
    }

    private void clear_hold_locked()
    {
      _hold = false;
      _hold_voiced_samples = 0;
      _hold_leading_silence = 0;
      _last_detect_voiced = 0;
      _voiced = false;
      _silence = 0;
      _buffer = null;
      _buffered = 0;
    }

    private boolean classify_voiced_locked(short[] pcm, int offset, int count)
    {
      float level = rms_of(pcm, offset, count);
      boolean voiced = is_voiced(level, _noise_floor);
      _noise_floor = update_noise_floor(_noise_floor, level);
      return voiced;
    }

    private void trim_hold_silence_locked()
    {
      if (_hold_voiced_samples == 0 && _hold_leading_silence > PREROLL_SAMPLES)
      {
        int drop = _hold_leading_silence - PREROLL_SAMPLES;
        drop_buffer_prefix(drop);
        _hold_leading_silence -= drop;
      }
    }

    private void track_auto_buffer_locked(boolean voiced, int count)
    {
      if (voiced)
      {
        _auto_voiced_samples += count;
      }
      else if (_auto_voiced_samples == 0)
      {
        _auto_leading_silence += count;
        if (_auto_leading_silence > PREROLL_SAMPLES)
        {
          int drop = _auto_leading_silence - PREROLL_SAMPLES;
          drop_buffer_prefix(drop);
          _auto_leading_silence -= drop;
        }
      }
      if (_buffered > MAX_HOLD_SAMPLES)
      {
        int excess = _buffered - MAX_HOLD_SAMPLES;
        int drop_silence = Math.min(excess,
            Math.max(0, _auto_leading_silence - PREROLL_SAMPLES));
        if (drop_silence > 0)
        {
          drop_buffer_prefix(drop_silence);
          _auto_leading_silence -= drop_silence;
          excess -= drop_silence;
        }
        if (excess > 0)
        {
          drop_buffer_prefix(excess);
          _auto_leading_silence = Math.max(0, _auto_leading_silence - excess);
        }
      }
    }

    private void drop_buffer_prefix(int drop)
    {
      if (drop <= 0)
        return;
      if (drop >= _buffered)
      {
        _buffered = 0;
        return;
      }
      System.arraycopy(_buffer, drop, _buffer, 0, _buffered - drop);
      _buffered -= drop;
    }

    private void track_pause_locked(boolean voiced, int count)
    {
      if (voiced)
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
        _hold_voiced_samples = 0;
        _hold_leading_silence = 0;
        _last_detect_voiced = 0;
        _voiced = false;
        _silence = 0;
        _buffer = null;
        _buffered = 0;
        Log.i(TAG, "Streaming pause: checking language");
      }
    }

    private String hold_push_locked()
    {
      if (detect_due(_hold_voiced_samples, _last_detect_voiced))
      {
        _last_detect_voiced = _hold_voiced_samples;
        if (!ensure_lid_locked())
        {
          _failed = true;
          return null;
        }
        String raw = TinyAsrNative.lidDetect(_lid_handle, _buffer, _buffered,
            join(_candidates));
        String confident = confident_detection(_candidates, raw);
        if (confident != null)
        {
          if (!confident.equals(_language) && !switch_session_locked(confident))
            return null;
          replay_buffer_locked();
          return update_display();
        }
      }
      if (hold_cap_reached(_hold_voiced_samples, _buffered))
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
      _voiced = _hold_voiced_samples > 0;
      _hold_voiced_samples = 0;
      _hold_leading_silence = 0;
      _last_detect_voiced = 0;
      _silence = 0;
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
      String raw = TinyAsrNative.lidDetect(_lid_handle, _buffer, _buffered,
          join(_candidates));
      String detected = candidate_language(_candidates, lid_language(raw));
      if (detected == null)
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
      _auto_voiced_samples = 0;
      _auto_last_detect_voiced = 0;
      _auto_leading_silence = 0;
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
