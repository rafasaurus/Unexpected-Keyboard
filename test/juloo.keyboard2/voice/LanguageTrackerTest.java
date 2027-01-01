package juloo.keyboard2.voice;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class LanguageTrackerTest
{
  private static final int RATE = PhraseSplitter.SAMPLE_RATE;
  private static final String[] LANGUAGES = { "en", "ru", "hy" };

  /** Speech whose language is written in the samples: 1000 * (language + 1), 0 for a pause. The
      detector is right, with [sure] of the probability; only the right language fits well, and a
      wrong one of another alphabet gives no text at all, as the real models do. */
  private static class FakeEar implements LanguageTracker.Ear
  {
    final List<String> decoded = new ArrayList<String>();
    float sure = 0.9f;
    boolean deaf;
    boolean broken;
    int detector_is_wrong_about = -1;

    private static int language_in(short[] pcm, int from, int to)
    {
      int[] votes = new int[LANGUAGES.length + 1];
      for (int i = from; i < to; i++)
        votes[Math.abs(pcm[i]) / 1000]++;
      int best = 1;
      for (int l = 1; l < votes.length; l++)
        if (votes[l] > votes[best])
          best = l;
      return best - 1;
    }

    @Override
    public float[] listen(short[] pcm, int from, int to)
    {
      if (deaf)
        return null;
      int spoken = language_in(pcm, from, to);
      float[] p = new float[LANGUAGES.length];
      Arrays.fill(p, (1f - sure) / (LANGUAGES.length - 1));
      p[spoken == detector_is_wrong_about ? 0 : spoken] = sure;
      return p;
    }

    @Override
    public LanguageTracker.Heard decode(short[] pcm, int from, int to, String language)
    {
      decoded.add(language);
      if (broken)
        return null;
      boolean right = LANGUAGES[language_in(pcm, from, to)].equals(language);
      return new LanguageTracker.Heard(words(right ? language : ""), right ? -0.05f : -0.3f);
    }

    @Override
    public List<LanguageTracker.Word> decode_russian_words(short[] pcm, int from, int to)
    {
      return null;
    }

    @Override
    public Set<String> common_russian()
    {
      return new HashSet<String>();
    }

    @Override
    public Set<String> common_armenian()
    {
      return new HashSet<String>();
    }
  }

  private static List<LanguageTracker.Word> words(String text)
  {
    return text.isEmpty() ? new ArrayList<LanguageTracker.Word>()
      : Arrays.asList(new LanguageTracker.Word(text, 0f, 60f, 0f, false));
  }

  private final FakeEar _ear = new FakeEar();
  private final LanguageTracker _tracker = new LanguageTracker(LANGUAGES, _ear);

  /** Pairs of a language index (-1 for a pause) and milliseconds. */
  private static short[] speech(int... parts)
  {
    int size = 0;
    for (int i = 1; i < parts.length; i += 2)
      size += parts[i] * RATE / 1000;
    short[] pcm = new short[size];
    int at = 0;
    for (int i = 0; i < parts.length; i += 2)
      for (int n = parts[i + 1] * RATE / 1000; n > 0; n--, at++)
        pcm[at] = (short)((at % 2 == 0 ? 1000 : -1000) * (parts[i] + 1));
    return pcm;
  }

  private String say(int... parts)
  {
    short[] pcm = speech(parts);
    return _tracker.decode(pcm, pcm.length);
  }

  @Test
  public void preferred_first_language_is_tried_first_when_detector_is_uncertain()
  {
    _ear.sure = 0.5f;
    LanguageTracker preferred = new LanguageTracker(LANGUAGES, _ear, true);
    short[] pcm = speech(2, 1500);
    assertEquals("hy", preferred.decode(pcm, pcm.length));
    assertEquals("en", _ear.decoded.get(0));
  }

  @Test
  public void an_unsure_detector_does_not_keep_the_language_before()
  {
    // Version 3.0.0 needed 80% to leave a language, and lost these phrases completely.
    _ear.sure = 0.5f;
    assertEquals("en", say(0, 2000));
    assertEquals("hy", say(2, 1500));
    assertEquals("ru", say(1, 1500));
    assertEquals("hy", say(2, 2500));
  }

  @Test
  public void the_text_that_fits_wins_over_a_wrong_unsure_detector()
  {
    _ear.sure = 0.5f;
    _ear.detector_is_wrong_about = 2;
    assertEquals("hy", say(2, 2000));
  }

  @Test
  public void without_a_detector_the_fitting_language_is_still_found()
  {
    _ear.deaf = true;
    assertEquals("hy", say(2, 2000));
    assertEquals("ru", say(1, 2000));
  }

  @Test
  public void a_sure_detector_costs_one_decoding()
  {
    _ear.sure = 0.98f;
    assertEquals("ru", say(1, 2000));
    assertEquals(Arrays.asList("ru"), _ear.decoded);
  }

  @Test
  public void a_change_inside_a_phrase_is_cut_at_the_gap()
  {
    short[] pcm = speech(0, 4000, -1, 200, 2, 4000);
    int[] parts = _tracker.parts(pcm, pcm.length);
    assertEquals(2, parts.length);
    assertTrue("cut at " + parts[0], parts[0] >= 4 * RATE && parts[0] <= 4.2 * RATE);
    assertEquals(pcm.length, parts[1]);
    assertEquals("en hy", _tracker.decode(pcm, pcm.length));
  }

  @Test
  public void one_language_is_never_cut()
  {
    short[] pcm = speech(2, 9000, -1, 300, 2, 9000);
    assertArrayEquals(new int[] { pcm.length }, _tracker.parts(pcm, pcm.length));
  }

  @Test
  public void a_single_odd_window_is_not_a_change()
  {
    float[][] scores = new float[9][];
    for (int w = 0; w < scores.length; w++)
      scores[w] = w == 4 ? new float[] { -3f, -0.1f } : new float[] { -0.1f, -3f };
    assertArrayEquals(new int[9], LanguageTracker.likeliest_path(scores, 0.25f, 2.5f));
  }

  @Test
  public void russian_taken_for_ukrainian_is_corrected_by_the_fit()
  {
    LanguageTracker both = new LanguageTracker(new String[] { "ru", "uk" },
        new LanguageTracker.Ear()
        {
          @Override
          public float[] listen(short[] pcm, int from, int to)
          {
            return new float[] { 0.05f, 0.9f };
          }

          @Override
          public LanguageTracker.Heard decode(short[] pcm, int from, int to, String language)
          {
            return new LanguageTracker.Heard(words(language), language.equals("ru") ? -0.03f : -0.12f);
          }

          @Override
          public List<LanguageTracker.Word> decode_russian_words(short[] pcm, int from, int to)
          {
            return null;
          }

          @Override
          public Set<String> common_russian()
          {
            return new HashSet<String>();
          }

          @Override
          public Set<String> common_armenian()
          {
            return new HashSet<String>();
          }
        });
    short[] pcm = speech(1, 2000);
    assertEquals("ru", both.decode(pcm, pcm.length));
  }

  @Test
  public void silence_about_speech_is_missed_speech()
  {
    boolean[] speech = new boolean[200];
    Arrays.fill(speech, 0, 150, true);
    assertEquals(3f, LanguageTracker.missed_seconds(speech, words("")), 0.01f);
    // A word from 2 s to 3 s explains the speech from 1.7 s on.
    assertEquals(1.7f, LanguageTracker.missed_seconds(speech, Arrays.asList(
            new LanguageTracker.Word("application", 2f, 3f, 0f, false))), 0.03f);
  }

  @Test
  public void a_sure_detector_is_doubted_when_its_model_stays_silent()
  {
    _ear.sure = 0.97f;
    _ear.detector_is_wrong_about = 2;
    assertEquals("hy", say(2, 2000));
  }

  @Test
  public void speech_left_without_words_is_heard_again_in_its_place()
  {
    final List<String> asked = new ArrayList<String>();
    LanguageTracker tracker = new LanguageTracker(new String[] { "en", "hy" }, new FakeEar()
        {
          @Override
          public float[] listen(short[] pcm, int from, int to)
          {
            return to - from > 2 * RATE ? new float[] { 0.95f, 0.01f } : new float[] { 0.1f, 0.5f };
          }

          @Override
          public LanguageTracker.Heard decode(short[] pcm, int from, int to, String language)
          {
            asked.add(language + (to - from > 2 * RATE ? " whole" : " gap"));
            boolean whole = to - from > 2 * RATE;
            if (whole == language.equals("hy"))
              return new LanguageTracker.Heard(words(""), -0.01f);
            return new LanguageTracker.Heard(Arrays.asList(whole
                  ? new LanguageTracker.Word("report", 1.5f, 2.9f, 0f, false)
                  : new LanguageTracker.Word("Բարեւ", 0.2f, 0.9f, 0f, false)), -0.02f);
          }
        });
    short[] pcm = speech(0, 2900);
    assertEquals("Բարեւ report", tracker.decode(pcm, pcm.length));
    assertTrue(asked.contains("hy gap"));
  }

  @Test
  public void failure_is_reported()
  {
    _ear.broken = true;
    assertNull(say(0, 2000));
  }

  @Test
  public void one_chosen_language_needs_no_detector()
  {
    _ear.deaf = true;
    LanguageTracker one = new LanguageTracker(new String[] { "hy" }, _ear);
    short[] pcm = speech(2, 6000);
    assertEquals("hy", one.decode(pcm, pcm.length));
    assertEquals(Arrays.asList("hy"), _ear.decoded);
  }
}
