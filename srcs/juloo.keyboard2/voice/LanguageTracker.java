package juloo.keyboard2.voice;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** Transcribes speech that may change language at any moment. Every phrase is cut where the
    language changes, and each part is decoded in the language that explains it best: the
    detector's opinion first, and when it is unsure, the likeliest languages are all decoded and
    the one that fits the sound wins. A weak guess never decides what the next phrase may be. */
final class LanguageTracker
{
  /** What the tracker needs from the speech engine. */
  interface Ear
  {
    /** How likely each candidate is in [from, to), in the candidates' order; null when unknown. */
    float[] listen(short[] pcm, int from, int to);
    /** Null on failure or cancellation. */
    Heard decode(short[] pcm, int from, int to, String language);
    /** Armenian speech heard again for the Russian words in it; null when that is not possible. */
    List<Word> decode_russian_words(short[] pcm, int from, int to);
    /** The usual Russian words, see [RussianWords.merge]. */
    Set<String> common_russian();
    Set<String> common_armenian();
  }

  static final class Word
  {
    final String text;
    /** Seconds from the start of the decoded sound. */
    final float start;
    final float end;
    /** Log-probability of the least sure part of the word. */
    final float sure;
    /** Written without a space before it. */
    final boolean join;

    Word(String text, float start, float end, float sure, boolean join)
    {
      this.text = text;
      this.start = start;
      this.end = end;
      this.sure = sure;
      this.join = join;
    }

    Word with_text(String other)
    {
      return new Word(other, start, end, sure, join);
    }
  }

  static final class Heard
  {
    final String text;
    final List<Word> words;
    /** Mean log-probability of the text per 40 ms of sound; closer to 0 is a better fit. */
    final float fit;

    Heard(List<Word> words, float fit)
    {
      this.text = text_of(words);
      this.words = words;
      this.fit = fit;
    }
  }

  static String text_of(List<Word> words)
  {
    StringBuilder out = new StringBuilder();
    for (Word word : words)
      TinyAsrEngine.append_word_text(out, word.text, word.join);
    return out.toString().trim();
  }

  private static final int SAMPLE_RATE = PhraseSplitter.SAMPLE_RATE;
  /** The detector hears this much at a time when looking for a change of language. */
  static final int WINDOW = SAMPLE_RATE * 3 / 2;
  static final int STEP = SAMPLE_RATE * 3 / 10;
  /** Shorter phrases are taken as one language. */
  static final int SHORTEST_MIXED = SAMPLE_RATE * 11 / 5;
  /** Evidence needed to believe in a change inside a phrase (log-probability). */
  private static final float CHANGE_COST = 1.5f;
  /** Head start of the language spoken just before. */
  private static final float STAY = 0.7f;
  /** A lead this big over the next language needs no second opinion. */
  private static final float SURE = 2.5f;
  /** Weight of the decoder's fit, per second of speech up to [FIT_SECONDS]. */
  private static final float FIT_WEIGHT = 15f;
  private static final float FIT_SECONDS = 4f;
  /** Languages of one model (Russian and Ukrainian, Armenian and Georgian) sound alike to the
      detector, but their fits compare directly and count in full, per second of speech. */
  private static final float RELATED_FIT_WEIGHT = 25f;
  private static final float RELATED_HOPELESS = 6f;
  /** No text at all explains silence well, so a fitting empty answer must not beat words. */
  private static final float NO_TEXT = 5f;
  /** Price of every second of speech without words, and how much of it calls for other languages. */
  private static final float MISSED_WEIGHT = 5f;
  private static final float MISSED_TOO_MUCH = 0.4f;
  private static final float NEAR_A_WORD = 0.3f;
  private static final float SPEECH_LEVEL = 0.2f;
  private static final int FRAMES_PER_SECOND = 50;
  private static final int FRAME = SAMPLE_RATE / FRAMES_PER_SECOND;
  /** Missed speech this long is heard again, in 20 ms frames; shorter pauses do not split it. */
  private static final int GAP_FRAMES = 18;
  private static final int GAP_JOIN = 20;
  private static final int GAP_MARGIN = 12;
  private static final float LEAST = 1e-3f;
  private static final int QUIET_WINDOW = SAMPLE_RATE / 10;

  private final String[] _languages;
  private final Ear _ear;
  private int _last = -1;

  LanguageTracker(String[] languages, Ear ear)
  {
    this(languages, ear, false);
  }

  LanguageTracker(String[] languages, Ear ear, boolean preferFirst)
  {
    _languages = languages;
    _ear = ear;
    if (preferFirst && languages.length > 0)
      _last = 0;
  }

  /** The text of the next phrase of this dictation; null on failure or cancellation. */
  String decode(short[] pcm, int count)
  {
    if (_languages.length == 1)
    {
      Heard only = _ear.decode(pcm, 0, count, _languages[0]);
      return only == null ? null : only.text;
    }
    StringBuilder out = new StringBuilder();
    int from = 0;
    for (int to : parts(pcm, count))
    {
      List<Word> words = decode_part(pcm, from, to, true);
      if (words == null)
        return null;
      String text = text_of(words);
      if (out.length() > 0 && !text.isEmpty())
        out.append(' ');
      out.append(text);
      from = to;
    }
    return out.toString();
  }

  /** The words of one part, with times from its start; null on failure. [fill] hears the speech
      left without words again. */
  private List<Word> decode_part(short[] pcm, int from, int to, boolean fill)
  {
    float[] scores = scores_of(_ear.listen(pcm, from, to), _languages.length);
    if (_last >= 0)
      scores[_last] += STAY;
    float seconds = (to - from) / (float)SAMPLE_RATE;
    boolean[] speech = speech_in(pcm, from, to);
    Heard[] heard = new Heard[scores.length];
    float[] missed = new float[scores.length];
    int chosen = -1;
    for (int tried = 0; tried < scores.length; tried++)
    {
      int next = next_to_try(scores, heard, chosen, chosen < 0 ? 0f : missed[chosen]);
      if (next < 0)
        break;
      heard[next] = _ear.decode(pcm, from, to, _languages[next]);
      if (heard[next] == null)
        return null;
      missed[next] = missed_seconds(speech, heard[next].words);
      if (chosen < 0 || score(next, chosen, scores, heard, missed, seconds)
          > score(chosen, next, scores, heard, missed, seconds))
        chosen = next;
    }
    if (!heard[chosen].text.isEmpty())
      _last = chosen;
    List<Word> words = heard[chosen].words;
    if ("hy".equals(_languages[chosen]))
      words = with_russian_words(pcm, from, to, words);
    return fill && !words.isEmpty() ? with_missed_speech(pcm, from, speech, words) : words;
  }

  /** A few words of another language next to a long sentence get no words at all from the model of
      that sentence. Each such stretch is decoded alone, and its words go where they were said. */
  private List<Word> with_missed_speech(short[] pcm, int from, boolean[] speech, List<Word> words)
  {
    boolean[] missing = without_words(speech, words);
    List<Word> out = new ArrayList<Word>(words);
    int last = _last;
    for (int i = 0; i < missing.length; i++)
    {
      if (!missing[i])
        continue;
      int end = i + 1;
      int frames = 1;
      for (int j = end; j < missing.length && j - end < GAP_JOIN; j++)
        if (missing[j])
        {
          end = j + 1;
          frames++;
        }
      if (frames >= GAP_FRAMES)
      {
        int start = Math.max(0, i - GAP_MARGIN);
        List<Word> found = decode_part(pcm, from + start * FRAME,
            from + Math.min(missing.length, end + GAP_MARGIN) * FRAME, false);
        if (found == null)
          return null;
        insert(out, found, start / (float)FRAMES_PER_SECOND, i / (float)FRAMES_PER_SECOND);
      }
      i = end;
    }
    _last = last;
    return out;
  }

  /** Inserts [found], whose times count from [shift], before the first word after [at]. */
  private static void insert(List<Word> out, List<Word> found, float shift, float at)
  {
    int place = 0;
    while (place < out.size() && out.get(place).start < at)
      place++;
    for (Word word : found)
      out.add(place++, new Word(word.text, word.start + shift, word.end + shift, word.sure,
            word.join));
  }

  /** The likeliest language not decoded yet that is worth it; -1 when there is none. A model stays
      silent about speech of another language, so while speech is missing every language is. */
  private int next_to_try(float[] scores, Heard[] heard, int chosen, float missed)
  {
    int next = -1;
    float best = max(scores);
    for (int l = 0; l < scores.length; l++)
    {
      if (heard[l] != null || (next >= 0 && scores[l] <= scores[next]))
        continue;
      if (chosen < 0 || missed > MISSED_TOO_MUCH || scores[l] > best - SURE
          || (are_related(l, chosen) && scores[l] > best - RELATED_HOPELESS))
        next = l;
    }
    return next;
  }

  private float score(int language, int against, float[] scores, Heard[] heard, float[] missed,
      float seconds)
  {
    float weight = are_related(language, against) ? RELATED_FIT_WEIGHT * seconds
        : FIT_WEIGHT * Math.min(FIT_SECONDS, seconds);
    return scores[language] + weight * heard[language].fit - MISSED_WEIGHT * missed[language]
        - (heard[language].text.isEmpty() ? NO_TEXT : 0f);
  }

  /** Which 20 ms frames of [from, to) have a voice, judged by the loudest of them. */
  private static boolean[] speech_in(short[] pcm, int from, int to)
  {
    float[] levels = new float[(to - from) / FRAME];
    for (int i = 0; i < levels.length; i++)
      levels[i] = TinyAsrEngine.rms_of(pcm, from + i * FRAME, FRAME);
    float[] sorted = levels.clone();
    Arrays.sort(sorted);
    float loud = levels.length == 0 ? 0f : sorted[levels.length * 9 / 10];
    boolean[] speech = new boolean[levels.length];
    for (int i = 0; i < levels.length; i++)
      speech[i] = levels[i] > loud * SPEECH_LEVEL;
    return speech;
  }

  /** How many seconds of speech have no word near them. */
  static float missed_seconds(boolean[] speech, List<Word> words)
  {
    int frames = 0;
    for (boolean frame : without_words(speech, words))
      if (frame)
        frames++;
    return frames / (float)FRAMES_PER_SECOND;
  }

  private static boolean[] without_words(boolean[] speech, List<Word> words)
  {
    boolean[] missing = speech.clone();
    for (Word word : words)
    {
      int end = Math.min(missing.length, (int)((word.end + NEAR_A_WORD) * FRAMES_PER_SECOND));
      for (int i = Math.max(0, (int)((word.start - NEAR_A_WORD) * FRAMES_PER_SECOND)); i < end; i++)
        missing[i] = false;
    }
    return missing;
  }

  private List<Word> with_russian_words(short[] pcm, int from, int to, List<Word> armenian)
  {
    if (!Arrays.asList(_languages).contains("ru") || !RussianWords.worth_a_look(armenian))
      return armenian;
    List<Word> russian = _ear.decode_russian_words(pcm, from, to);
    return russian == null ? armenian
        : RussianWords.merge(armenian, russian, _ear.common_russian(), _ear.common_armenian());
  }

  /** Languages that share one model. */
  private boolean are_related(int a, int b)
  {
    String pair = _languages[a] + _languages[b];
    return pair.equals("ruuk") || pair.equals("ukru") || pair.equals("hyka")
        || pair.equals("kahy");
  }

  /** The ends of the parts of a phrase that are each in one language; the last is [count]. */
  int[] parts(short[] pcm, int count)
  {
    int windows = count < SHORTEST_MIXED ? 0 : (count - WINDOW) / STEP + 1;
    if (windows < 2)
      return new int[] { count };
    float[][] heard = new float[windows][];
    for (int w = 0; w < windows; w++)
      heard[w] = scores_of(_ear.listen(pcm, w * STEP, w * STEP + WINDOW), _languages.length);
    int[] path = likeliest_path(heard, STEP / (float)WINDOW, CHANGE_COST);
    int[] ends = new int[windows];
    int n = 0;
    for (int w = 1; w < windows; w++)
      if (path[w] != path[w - 1] && !are_related(path[w], path[w - 1]))
        ends[n++] = quietest_moment(pcm, count, w * STEP + (WINDOW - STEP) / 2,
            n == 0 ? 0 : ends[n - 1]);
    ends[n++] = count;
    return Arrays.copyOf(ends, n);
  }

  /** The likeliest language of each window when every change costs [change]. The windows overlap,
      so each one counts for [share] of its evidence. */
  static int[] likeliest_path(float[][] scores, float share, float change)
  {
    int languages = scores[0].length;
    int[][] came_from = new int[scores.length][languages];
    float[] total = new float[languages];
    for (int w = 0; w < scores.length; w++)
    {
      int best = index_of_max(total);
      float[] next = new float[languages];
      for (int l = 0; l < languages; l++)
      {
        boolean stays = total[l] >= total[best] - change;
        came_from[w][l] = stays ? l : best;
        next[l] = (stays ? total[l] : total[best] - change) + share * scores[w][l];
      }
      total = next;
    }
    int[] path = new int[scores.length];
    path[scores.length - 1] = index_of_max(total);
    for (int w = scores.length - 1; w > 0; w--)
      path[w - 1] = came_from[w][path[w]];
    return path;
  }

  /** The middle of the quietest 100 ms within a second of [near], after [after]. */
  private static int quietest_moment(short[] pcm, int count, int near, int after)
  {
    int best = Math.max(near, after);
    float best_level = Float.MAX_VALUE;
    int end = Math.min(count, near + SAMPLE_RATE) - QUIET_WINDOW;
    for (int i = Math.max(after, near - SAMPLE_RATE); i <= end; i += QUIET_WINDOW / 5)
    {
      float level = TinyAsrEngine.rms_of(pcm, i, QUIET_WINDOW);
      if (level < best_level)
      {
        best_level = level;
        best = i + QUIET_WINDOW / 2;
      }
    }
    return best;
  }

  /** Log-probabilities; all equal when the detector could not tell. */
  private static float[] scores_of(float[] probabilities, int languages)
  {
    float[] scores = new float[languages];
    if (probabilities == null)
      return scores;
    float sum = 0f;
    for (float p : probabilities)
      sum += p + LEAST;
    for (int l = 0; l < languages; l++)
      scores[l] = (float)Math.log((probabilities[l] + LEAST) / sum);
    return scores;
  }

  private static float max(float[] values)
  {
    return values[index_of_max(values)];
  }

  private static int index_of_max(float[] values)
  {
    int best = 0;
    for (int i = 1; i < values.length; i++)
      if (values[i] > values[best])
        best = i;
    return best;
  }
}
