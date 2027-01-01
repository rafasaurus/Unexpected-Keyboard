package juloo.keyboard2.voice;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class PhraseSplitterTest
{
  private static final int RATE = PhraseSplitter.SAMPLE_RATE;
  private static final int FRAME = RATE / 50;

  private final List<Integer> _phrases = new ArrayList<Integer>();
  private int _fed;

  /** Feeds [ms] of syllables of [level]: 160 ms of sound, 40 ms ten times softer. Collects the
      sizes of finished phrases. */
  private void feed(PhraseSplitter s, int ms, int level)
  {
    short[] frame = new short[FRAME];
    for (int t = 0; t < ms; t += 20)
    {
      int now = t % 200 < 160 ? level : level / 10;
      for (int i = 0; i < FRAME; i++)
        frame[i] = (short)(i % 2 == 0 ? now : -now);
      short[] phrase = s.add(frame, FRAME);
      _fed += FRAME;
      if (phrase != null)
        _phrases.add(phrase.length);
    }
  }

  private int total(PhraseSplitter s)
  {
    int sum = s.rest().length;
    for (int size : _phrases)
      sum += size;
    return sum;
  }

  @Test
  public void a_pause_ends_a_phrase_and_no_sound_is_lost()
  {
    PhraseSplitter s = new PhraseSplitter(RATE);
    feed(s, 2000, 4000);
    feed(s, 1000, 0);
    feed(s, 2000, 4000);
    assertEquals(1, _phrases.size());
    // The phrase keeps 0.4 s of the pause; the other 0.3 s opens the next one.
    assertEquals(2 * RATE + PhraseSplitter.PAUSE_SAMPLES - PhraseSplitter.LEAD_IN_SAMPLES,
        _phrases.get(0), RATE / 20);
    assertEquals(_fed, total(s));
  }

  @Test
  public void a_short_pause_or_a_short_word_does_not()
  {
    PhraseSplitter s = new PhraseSplitter(RATE);
    feed(s, 2000, 4000);
    feed(s, 400, 0);
    feed(s, 400, 4000);
    assertTrue(_phrases.isEmpty());
    s = new PhraseSplitter(4 * RATE);
    feed(s, 1000, 4000);
    feed(s, 3000, 0);
    assertTrue(_phrases.isEmpty());
  }

  @Test
  public void a_whisper_is_kept()
  {
    PhraseSplitter s = new PhraseSplitter(RATE);
    feed(s, 3000, 100);
    assertTrue(_phrases.isEmpty());
    assertEquals(3 * RATE, s.rest().length);
    assertEquals(0, s.rest().length);
  }

  /** Someone who talks on and on is not background noise. */
  @Test
  public void steady_speech_is_not_taken_for_noise()
  {
    PhraseSplitter s = new PhraseSplitter(RATE);
    feed(s, 20000, 4000);
    assertTrue(_phrases.isEmpty());
  }

  @Test
  public void endless_speech_is_cut_at_its_quietest_moment()
  {
    PhraseSplitter s = new PhraseSplitter(RATE);
    feed(s, 23000, 4000);
    feed(s, 100, 0);
    feed(s, 5000, 4000);
    assertEquals(1, _phrases.size());
    int cut = _phrases.get(0);
    assertTrue("cut at " + cut, cut >= 23 * RATE && cut <= 23 * RATE + RATE / 10);
    assertEquals(_fed, total(s));
  }
}
