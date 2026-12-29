package juloo.keyboard2.voice;

import android.content.Context;
import android.content.res.AssetManager;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import ly.anoma.hex.speech.Whisper;

public final class HexSpeech
{
  private static final long IDLE_RELEASE_DELAY_MS = 120000L;

  private static HexSpeech instance;

  private final Context context;
  private final AssetManager assets;
  private final TinyAsrEngine tinyAsr;
  private final Object lock = new Object();
  private volatile long handle;
  private int threads;
  private ScheduledExecutorService scheduler;
  private ScheduledFuture<?> pendingRelease;
  private long releaseGeneration;

  private HexSpeech(Context context)
  {
    this.context = context.getApplicationContext();
    assets = this.context.getAssets();
    tinyAsr = new TinyAsrEngine(this.context);
  }

  public static synchronized HexSpeech get(Context context)
  {
    if (instance == null)
      instance = new HexSpeech(context);
    return instance;
  }

  public boolean isLoaded()
  {
    return handle != 0;
  }

  public void load()
  {
    synchronized (lock)
    {
      if (handle != 0)
      {
        scheduleReleaseLocked();
        return;
      }
      long loaded = Whisper.load(assets, null);
      if (loaded == 0)
        return;
      handle = loaded;
      threads = threadCount();
      scheduleReleaseLocked();
    }
  }

  /** Loads the engine for [model] and [language] ahead of a dictation. */
  public boolean prepare(String language, String model)
  {
    if (use_tinyasr(model, language))
      return tinyAsr.prepare(normalizeLanguage(language));
    load();
    return isLoaded();
  }

  public String decode(short[] pcm, int count, String language, long job, String model)
  {
    if (use_tinyasr(model, language))
      return tinyAsr.decode(pcm, count, normalizeLanguage(language));
    synchronized (lock)
    {
      if (handle == 0)
      {
        load();
        if (handle == 0)
          return null;
      }
      cancelReleaseLocked();
      try
      {
        byte[] bytes = Whisper.decode(handle, false, pcm, count, threads,
            normalizeLanguage(language), false, null, job);
        return bytesToText(bytes);
      }
      finally
      {
        scheduleReleaseLocked();
      }
    }
  }

  /** Whether [model] is tinyasr and it has a bundled model for [language]. */
  public static boolean use_tinyasr(String model, String language)
  {
    return "tinyasr".equals(model)
        && TinyAsrEngine.supports(normalizeLanguage(language));
  }

  /** Whisper's code for [language], "auto" when none was chosen. */
  public static String normalizeLanguage(String language)
  {
    if (language == null)
      return "auto";
    String code = language.trim().toLowerCase(java.util.Locale.ROOT);
    return code.isEmpty() ? "auto" : code;
  }

  public void abort(long job)
  {
    // Not synchronized: abort must reach the native engine while decode holds lock.
    Whisper.abort(job);
  }

  public static String bytesToText(byte[] bytes)
  {
    if (bytes == null)
      return null;
    return new String(bytes, StandardCharsets.UTF_8).trim();
  }

  private static int threadCount()
  {
    return Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
  }

  private void scheduleReleaseLocked()
  {
    cancelReleaseLocked();
    if (scheduler == null)
    {
      scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory()
      {
        @Override
        public Thread newThread(Runnable runnable)
        {
          Thread thread = new Thread(runnable, "hex-speech-release");
          thread.setDaemon(true);
          return thread;
        }
      });
    }
    final long generation = ++releaseGeneration;
    pendingRelease = scheduler.schedule(new Runnable()
    {
      @Override
      public void run()
      {
        releaseIfDue(generation);
      }
    }, IDLE_RELEASE_DELAY_MS, TimeUnit.MILLISECONDS);
  }

  private void cancelReleaseLocked()
  {
    if (pendingRelease != null)
    {
      pendingRelease.cancel(false);
      pendingRelease = null;
    }
  }

  private void releaseIfDue(long generation)
  {
    ScheduledExecutorService toShutdown;
    synchronized (lock)
    {
      if (generation != releaseGeneration)
        return;
      pendingRelease = null;
      if (handle != 0)
      {
        Whisper.free(handle);
        handle = 0;
      }
      threads = 0;
      toShutdown = scheduler;
      scheduler = null;
    }
    if (toShutdown != null)
      toShutdown.shutdown();
  }
}
