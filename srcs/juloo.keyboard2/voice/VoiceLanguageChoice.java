package juloo.keyboard2.voice;

import java.util.Locale;

/** Pure voice-bar language chip logic: candidate list, initial language, cycling and label. */
public final class VoiceLanguageChoice
{
  public static final String AUTO = "auto";

  private VoiceLanguageChoice()
  {
  }

  /** Candidate languages for a recording started with [spec]. */
  public static String[] candidates(String spec)
  {
    return TinyAsrEngine.candidates_of(spec);
  }

  public static String[] orderedCandidates(String spec, String order)
  {
    String[] candidates = candidates(spec);
    java.util.LinkedHashSet<String> ordered = new java.util.LinkedHashSet<String>();
    if (order != null)
      for (String code : order.split(","))
      {
        String match = TinyAsrEngine.candidate_language(candidates, code);
        if (match != null)
          ordered.add(match);
      }
    java.util.Collections.addAll(ordered, candidates);
    return ordered.toArray(new String[0]);
  }

  /** The candidate matching [language] (case-insensitive), or null when unlisted. */
  public static String resolve(String[] candidates, String language)
  {
    return TinyAsrEngine.candidate_language(candidates, language);
  }

  /** Multi-language recognition starts in AUTO even when it has a preferred starting language. */
  public static String initial(String spec, String[] candidates)
  {
    if (candidates == null || candidates.length == 0)
      return AUTO;
    if (candidates.length == 1)
      return candidates[0];
    return AUTO;
  }

  /** Next candidate for a tap on the language chip; null when there is nothing to switch to. */
  public static String next(String[] candidates, String current)
  {
    if (candidates == null || candidates.length < 2)
      return null;
    String found = TinyAsrEngine.candidate_language(candidates, current);
    if (found == null)
      return candidates[0];
    for (int i = 0; i < candidates.length; i++)
      if (candidates[i].equals(found))
        return i + 1 < candidates.length ? candidates[i + 1] : AUTO;
    return candidates[0];
  }

  /** Display text for the chip: "HY", "EN", "AUTO", with an ellipsis while detection is pending. */
  public static String label(String language, boolean pending)
  {
    String base = (language == null || language.isEmpty() || AUTO.equalsIgnoreCase(language))
        ? "AUTO" : language.toUpperCase(Locale.ROOT);
    return pending ? base + "\u2026" : base;
  }
}
