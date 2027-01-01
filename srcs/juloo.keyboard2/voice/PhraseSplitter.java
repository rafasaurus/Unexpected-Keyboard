package juloo.keyboard2.voice;

import java.util.Arrays;

/** Cuts a running recording into phrases at natural pauses, so that finished phrases are decoded
    while the speaker is still talking and only the last one is left when they stop. No audio is
    ever dropped: every sample goes into exactly one phrase, however quiet it is. */
final class PhraseSplitter
{
  static final int SAMPLE_RATE = 16000;
  /** A pause this long usually ends a phrase. */
  static final int PAUSE_SAMPLES = SAMPLE_RATE * 7 / 10;
  /** Part of the pause that opens the next phrase, so a soft first sound is not cut off. */
  static final int LEAD_IN_SAMPLES = SAMPLE_RATE * 3 / 10;
  /** A phrase is cut at its quietest recent moment when nobody pauses for this long. */
  static final int MAX_PHRASE_SAMPLES = SAMPLE_RATE * 25;
  private static final int CUT_SEARCH_SAMPLES = SAMPLE_RATE * 4;
  private static final int CUT_WINDOW_SAMPLES = SAMPLE_RATE / 50;
  /** A moment is a pause when it is this much softer than the speaker, whatever their volume. */
  private static final float PAUSE_LEVEL = 0.2f;
  /** How fast the speaker's loudness is learned, per second: quickly up, slowly down. */
  private static final float LOUDER_PER_SECOND = 5f;
  private static final float SOFTER_PER_SECOND = 0.15f;

  private final int _min_voiced;
  private final int _pause;
  private short[] _pcm = new short[SAMPLE_RATE * 10];
  private int _size;
  private int _voiced;
  private int _silence;
  private float _loudness;

  PhraseSplitter(int min_voiced)
  {
    this(min_voiced, PAUSE_SAMPLES);
  }

  /** [min_voiced] samples of speech are needed before [pause] samples of silence end a phrase. */
  PhraseSplitter(int min_voiced, int pause)
  {
    _min_voiced = min_voiced;
    _pause = pause;
  }

  /** Adds audio; returns a finished phrase when this audio completed one, else null. */
  short[] add(short[] frame, int count)
  {
    if (_size + count > _pcm.length)
      _pcm = Arrays.copyOf(_pcm, Math.max(_pcm.length * 2, _size + count));
    System.arraycopy(frame, 0, _pcm, _size, count);
    _size += count;
    float level = TinyAsrEngine.rms_of(frame, 0, count);
    _loudness += (level - _loudness) * count / SAMPLE_RATE
      * (level > _loudness ? LOUDER_PER_SECOND : SOFTER_PER_SECOND);
    if (level > _loudness * PAUSE_LEVEL)
    {
      _voiced += count;
      _silence = 0;
    }
    else
      _silence += count;
    if (_voiced >= _min_voiced && _silence >= _pause)
      return cut_at(_size - LEAD_IN_SAMPLES);
    if (_size >= MAX_PHRASE_SAMPLES)
      return cut_at(quietest_moment());
    return null;
  }

  /** The audio after the last cut; the splitter is empty afterwards. */
  short[] rest()
  {
    return cut_at(_size);
  }

  private short[] cut_at(int end)
  {
    short[] phrase = Arrays.copyOf(_pcm, end);
    System.arraycopy(_pcm, end, _pcm, 0, _size - end);
    _size -= end;
    _voiced = 0;
    _silence = 0;
    return phrase;
  }

  private int quietest_moment()
  {
    int best = _size;
    float best_level = Float.MAX_VALUE;
    for (int i = _size - CUT_SEARCH_SAMPLES; i + CUT_WINDOW_SAMPLES <= _size;
        i += CUT_WINDOW_SAMPLES)
    {
      float level = TinyAsrEngine.rms_of(_pcm, i, CUT_WINDOW_SAMPLES);
      if (level < best_level)
      {
        best_level = level;
        best = i + CUT_WINDOW_SAMPLES / 2;
      }
    }
    return best;
  }
}
