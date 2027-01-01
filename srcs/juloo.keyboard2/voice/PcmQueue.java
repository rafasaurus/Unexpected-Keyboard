package juloo.keyboard2.voice;

import java.util.ArrayDeque;
import java.util.Arrays;

/** Bounded FIFO of PCM chunks carrying captured audio from the capture thread to the inference
    worker. When full, the oldest chunk is evicted so the worker stays as close to live audio as
    possible; drops are counted for diagnostics. All methods are thread-safe. */
public final class PcmQueue
{
  private final int capacityChunks;
  private final ArrayDeque<short[]> chunks;
  private boolean closed;
  private long droppedChunks;
  private long droppedSamples;

  public PcmQueue(int capacityChunks)
  {
    if (capacityChunks <= 0)
      throw new IllegalArgumentException("capacityChunks must be positive: " + capacityChunks);
    this.capacityChunks = capacityChunks;
    this.chunks = new ArrayDeque<short[]>(capacityChunks);
  }

  /** Appends a copy of [count] samples starting at [offset]. Returns false when the queue is
      closed (or count is negative). When full, the oldest queued chunk is evicted to make room and
      counted in [droppedChunks] / [droppedSamples]. */
  public synchronized boolean offer(short[] pcm, int offset, int count)
  {
    if (closed || count < 0)
      return false;
    if (count == 0)
      return true;
    short[] copy = Arrays.copyOfRange(pcm, offset, offset + count);
    while (chunks.size() >= capacityChunks)
    {
      short[] evicted = chunks.pollFirst();
      droppedChunks++;
      droppedSamples += evicted.length;
    }
    chunks.addLast(copy);
    notifyAll();
    return true;
  }

  /** Returns and removes the oldest chunk, waiting up to [timeoutMs] for one to arrive (<= 0
      waits without a timeout). Returns null on timeout, or when the queue is closed and empty. */
  public synchronized short[] take(long timeoutMs) throws InterruptedException
  {
    long deadline = timeoutMs > 0 ? System.nanoTime() + timeoutMs * 1000000L : 0L;
    while (chunks.isEmpty())
    {
      if (closed)
        return null;
      if (timeoutMs <= 0)
      {
        wait();
      }
      else
      {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0L)
          return null;
        wait(remaining / 1000000L, (int) (remaining % 1000000L));
      }
    }
    return chunks.pollFirst();
  }

  /** Marks that no more chunks will be offered (capture stopped); queued chunks stay readable. */
  public synchronized void close()
  {
    closed = true;
    notifyAll();
  }

  /** Discards queued chunks (used when a recording is cancelled). */
  public synchronized void clear()
  {
    chunks.clear();
    notifyAll();
  }

  public synchronized boolean isClosed()
  {
    return closed;
  }

  public synchronized boolean isClosedAndEmpty()
  {
    return closed && chunks.isEmpty();
  }

  public synchronized int size()
  {
    return chunks.size();
  }

  public synchronized long droppedChunks()
  {
    return droppedChunks;
  }

  public synchronized long droppedSamples()
  {
    return droppedSamples;
  }
}
