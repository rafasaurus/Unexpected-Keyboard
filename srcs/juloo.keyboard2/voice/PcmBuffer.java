package juloo.keyboard2.voice;

import java.util.Arrays;

public final class PcmBuffer
{
  private static final int DEFAULT_MAX_SAMPLES = 960000;

  private final short[] samples;
  private int size;

  public PcmBuffer()
  {
    this(DEFAULT_MAX_SAMPLES);
  }

  public PcmBuffer(int maxSamples)
  {
    if (maxSamples < 0)
      throw new IllegalArgumentException("maxSamples must be non-negative: " + maxSamples);
    samples = new short[maxSamples];
  }

  public boolean append(short[] src, int offset, int length)
  {
    if (size >= samples.length)
      return false;
    int room = samples.length - size;
    int count = Math.min(length, room);
    System.arraycopy(src, offset, samples, size, count);
    size += count;
    return count == length && size < samples.length;
  }

  public int size()
  {
    return size;
  }

  public boolean isFull()
  {
    return size >= samples.length;
  }

  public short[] toArray()
  {
    return Arrays.copyOf(samples, size);
  }

  public void reset()
  {
    size = 0;
  }
}
