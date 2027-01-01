package juloo.keyboard2.voice;

import android.content.Context;
import java.util.Locale;

/** On-device speech recognition facade: tinyasr is the only speech model. */
public final class HexSpeech
{
  private static HexSpeech instance;

  private final TinyAsrEngine tinyAsr;

  private HexSpeech(Context context)
  {
    tinyAsr = new TinyAsrEngine(context.getApplicationContext());
  }

  public static synchronized HexSpeech get(Context context)
  {
    if (instance == null)
      instance = new HexSpeech(context);
    return instance;
  }

  /** Loads the engine for [languages]: one code, or a comma-separated list to detect among. */
  public boolean prepare(String languages)
  {
    return tinyAsr.prepare(languages);
  }

  /** Starts a live streaming recognition for [languages]: one code, or a list to detect among. */
  public TinyAsrEngine.Stream stream_start(String languages)
  {
    return tinyAsr.stream_start(languages);
  }

  /** Transcribes [pcm] in [languages]: one code, or a comma-separated list to detect among. [job] is
      the cooperative cancellation id passed to [abort] (0 = not cancellable). */
  public String decode(short[] pcm, int count, String languages, long job)
  {
    return tinyAsr.decode(pcm, count, languages, job);
  }

  /** Requests cooperative cancellation of the batch decode running for [job]. */
  public void abort(long job)
  {
    tinyAsr.abort(job);
  }

  /** Lowercase trimmed language code or comma-separated list; "auto" when none. */
  public static String normalizeLanguage(String language)
  {
    if (language == null)
      return "auto";
    StringBuilder out = new StringBuilder();
    for (String part : language.split(","))
    {
      String code = part.trim().toLowerCase(Locale.ROOT);
      if (code.isEmpty())
        continue;
      if (out.length() > 0)
        out.append(',');
      out.append(code);
    }
    return out.length() == 0 ? "auto" : out.toString();
  }
}
