package juloo.keyboard2.voice;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PcmBufferTest
{
  @Test
  public void appendsMultipleFramesInOrder()
  {
    PcmBuffer buffer = new PcmBuffer(10);
    assertTrue(buffer.append(new short[]{1, 2, 3}, 0, 3));
    assertTrue(buffer.append(new short[]{4, 5}, 0, 2));
    assertEquals(5, buffer.size());
    assertFalse(buffer.isFull());
    assertArrayEquals(new short[]{1, 2, 3, 4, 5}, buffer.toArray());
  }

  @Test
  public void partialAppendToCapReturnsFalse()
  {
    PcmBuffer buffer = new PcmBuffer(5);
    assertTrue(buffer.append(new short[]{1, 2, 3}, 0, 3));
    assertFalse(buffer.append(new short[]{4, 5, 6, 7}, 0, 4));
    assertEquals(5, buffer.size());
    assertTrue(buffer.isFull());
    assertArrayEquals(new short[]{1, 2, 3, 4, 5}, buffer.toArray());
  }

  @Test
  public void truncatesAppendBeyondCap()
  {
    PcmBuffer buffer = new PcmBuffer(3);
    assertFalse(buffer.append(new short[]{1, 2, 3, 4, 5}, 0, 5));
    assertEquals(3, buffer.size());
    assertTrue(buffer.isFull());
    assertFalse(buffer.append(new short[]{6}, 0, 1));
    assertArrayEquals(new short[]{1, 2, 3}, buffer.toArray());
  }

  @Test
  public void appendExactlyFillingCapReturnsFalse()
  {
    PcmBuffer buffer = new PcmBuffer(3);
    assertFalse(buffer.append(new short[]{1, 2, 3}, 0, 3));
    assertTrue(buffer.isFull());
    assertArrayEquals(new short[]{1, 2, 3}, buffer.toArray());
  }

  @Test
  public void resetClearsContentAndFullState()
  {
    PcmBuffer buffer = new PcmBuffer(3);
    assertFalse(buffer.append(new short[]{1, 2, 3}, 0, 3));
    buffer.reset();
    assertEquals(0, buffer.size());
    assertFalse(buffer.isFull());
    assertArrayEquals(new short[0], buffer.toArray());
    assertTrue(buffer.append(new short[]{7, 8}, 0, 2));
    assertArrayEquals(new short[]{7, 8}, buffer.toArray());
  }

  @Test
  public void toArrayReturnsCopyOfFirstSizeSamples()
  {
    PcmBuffer buffer = new PcmBuffer(8);
    assertTrue(buffer.append(new short[]{10, 20, 30}, 0, 3));
    short[] copy = buffer.toArray();
    assertEquals(3, copy.length);
    assertArrayEquals(new short[]{10, 20, 30}, copy);
    copy[0] = 99;
    assertArrayEquals(new short[]{10, 20, 30}, buffer.toArray());
  }

  @Test
  public void appendRespectsOffsetAndLength()
  {
    PcmBuffer buffer = new PcmBuffer(4);
    assertTrue(buffer.append(new short[]{9, 1, 2, 3, 9}, 1, 3));
    assertArrayEquals(new short[]{1, 2, 3}, buffer.toArray());
  }

  @Test
  public void defaultCapacityIsSixtySecondsAt16kHz()
  {
    PcmBuffer buffer = new PcmBuffer();
    assertFalse(buffer.append(new short[960000], 0, 960000));
    assertEquals(960000, buffer.size());
    assertTrue(buffer.isFull());
    assertFalse(buffer.append(new short[]{1}, 0, 1));
  }
}
