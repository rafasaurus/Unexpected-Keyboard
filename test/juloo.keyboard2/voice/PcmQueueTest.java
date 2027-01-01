package juloo.keyboard2.voice;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PcmQueueTest
{
  @Test
  public void offersAndTakesChunksInOrder() throws Exception
  {
    PcmQueue queue = new PcmQueue(4);
    assertTrue(queue.offer(new short[] { 1, 2, 3 }, 0, 3));
    assertTrue(queue.offer(new short[] { 4, 5 }, 0, 2));
    assertEquals(2, queue.size());
    assertArrayEquals(new short[] { 1, 2, 3 }, queue.take(0));
    assertArrayEquals(new short[] { 4, 5 }, queue.take(0));
    assertEquals(0, queue.size());
    assertEquals(0, queue.droppedChunks());
    assertEquals(0, queue.droppedSamples());
  }

  @Test
  public void offerCopiesSamplesFromSourceArray() throws Exception
  {
    PcmQueue queue = new PcmQueue(2);
    short[] source = new short[] { 9, 7, 8, 9 };
    assertTrue(queue.offer(source, 1, 2));
    source[1] = 42;
    assertArrayEquals(new short[] { 7, 8 }, queue.take(0));
  }

  @Test
  public void overflowEvictsOldestAndCountsDrops() throws Exception
  {
    PcmQueue queue = new PcmQueue(2);
    assertTrue(queue.offer(new short[] { 1, 2, 3 }, 0, 3));
    assertTrue(queue.offer(new short[] { 4, 5 }, 0, 2));
    assertTrue(queue.offer(new short[] { 6 }, 0, 1));
    assertEquals(2, queue.size());
    assertEquals(1, queue.droppedChunks());
    assertEquals(3, queue.droppedSamples());
    assertArrayEquals(new short[] { 4, 5 }, queue.take(0));
    assertArrayEquals(new short[] { 6 }, queue.take(0));
  }

  @Test
  public void closeDrainsRemainingChunksThenSignalsEmpty() throws Exception
  {
    PcmQueue queue = new PcmQueue(2);
    assertTrue(queue.offer(new short[] { 1 }, 0, 1));
    queue.close();
    assertTrue(queue.isClosed());
    assertFalse(queue.isClosedAndEmpty());
    assertFalse(queue.offer(new short[] { 2 }, 0, 1));
    assertArrayEquals(new short[] { 1 }, queue.take(0));
    assertTrue(queue.isClosedAndEmpty());
    assertNull(queue.take(0));
    assertNull(queue.take(1));
  }

  @Test
  public void clearDiscardsQueuedChunks() throws Exception
  {
    PcmQueue queue = new PcmQueue(2);
    assertTrue(queue.offer(new short[] { 1 }, 0, 1));
    queue.clear();
    assertEquals(0, queue.size());
    assertNull(queue.take(1));
  }

  @Test
  public void takeTimesOutWhenEmptyAndOpen() throws Exception
  {
    PcmQueue queue = new PcmQueue(1);
    assertNull(queue.take(10));
  }
}
