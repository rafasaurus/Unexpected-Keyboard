package juloo.keyboard2;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.inputmethod.InputConnection;
import androidx.core.content.ContextCompat;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import juloo.keyboard2.voice.HexSpeech;
import juloo.keyboard2.voice.PcmBuffer;
import juloo.keyboard2.voice.TinyAsrEngine;

/** Coordinates microphone capture, local Hex ASR, and InputConnection updates. */
public final class HexVoiceInput
{
  private static final String TAG = "Unexpected/HexASR";
  private static final int SAMPLE_RATE = 16000;
  private static final int SAMPLES_PER_FRAME = 320;
  private static final int PCM_BYTES_PER_FRAME = SAMPLES_PER_FRAME * 2;
  private static final int MAX_SAMPLES = SAMPLE_RATE * 60;
  /** Samples accumulated (200 ms) between live streaming pushes. */
  private static final int STREAM_CHUNK_SAMPLES = 3200;

  public enum State
  {
    IDLE,
    CONNECTING,
    LISTENING,
    FINISHING
  }

  public interface Host
  {
    InputConnection getCurrentInputConnection();
    void onVoiceStateChanged(State state);
    void onVoiceFailure(String message);
    /** The latest capture frame's RMS level (0..1), on the main thread. */
    void onVoiceLevel(float rms);
    /** The live transcript so far; "" clears the composing text. On the main thread. */
    void onVoiceComposing(String text);
  }

  private final Context context;
  private final Host host;
  private final Handler mainHandler;
  private final HexSpeech speech;
  private final ExecutorService executor;
  private final Object lock = new Object();

  private SessionRun activeRun;
  private boolean destroyed;

  public HexVoiceInput(Context context, Host host)
  {
    this.context = context.getApplicationContext();
    this.host = host;
    mainHandler = new Handler(Looper.getMainLooper());
    speech = HexSpeech.get(this.context);
    executor = Executors.newSingleThreadExecutor(new ThreadFactory()
    {
      @Override
      public Thread newThread(Runnable runnable)
      {
        Thread thread = new Thread(runnable, "hex-voice");
        thread.setDaemon(true);
        return thread;
      }
    });
  }

  public boolean isActive()
  {
    synchronized (lock)
    {
      return activeRun != null;
    }
  }

  /** [language] is a language code, or a comma-separated candidate list for automatic detection.
      [streaming] shows words live while talking; off decodes everything after the recording stops. */
  public void start(String language, boolean streaming)
  {
    synchronized (lock)
    {
      if (activeRun != null)
        return;
      if (destroyed)
        throw new IllegalStateException("Hex voice input was destroyed");
      if (ContextCompat.checkSelfPermission(context,
          Manifest.permission.RECORD_AUDIO)
          != PackageManager.PERMISSION_GRANTED)
        throw new SecurityException("Microphone permission is not granted");
      SessionRun run = new SessionRun(language, streaming);
      activeRun = run;
      Log.i(TAG, "voice_start_requested language=" + HexSpeech.normalizeLanguage(language)
          + " streaming=" + streaming);
      postState(run, State.CONNECTING);
      executor.execute(run);
    }
  }

  public void stop()
  {
    SessionRun run;
    synchronized (lock)
    {
      run = activeRun;
      if (run == null || run.stopRequested)
        return;
      run.stopRequested = true;
    }
    Log.i(TAG, "voice_stop_requested");
    stopRecorder(run);
  }

  /** Stops an active session (decoding what was said), else starts one in [language]. */
  public void toggle(String language, boolean streaming)
  {
    boolean active;
    synchronized (lock)
    {
      active = activeRun != null;
    }
    if (active)
      stop();
    else
      start(language, streaming);
  }

  /** Stops an active session from any thread, discarding its audio and result. */
  public void cancel()
  {
    SessionRun run;
    synchronized (lock)
    {
      run = activeRun;
      if (run == null)
        return;
      activeRun = null;
      run.cancelled = true;
      run.stopRequested = true;
      run.buffer.reset();
    }
    Log.i(TAG, "voice_cancel");
    stopRecorder(run);
    postCancelledIdle(run);
  }

  public void shutdown()
  {
    synchronized (lock)
    {
      if (destroyed)
        return;
      destroyed = true;
    }
    cancel();
    executor.shutdownNow();
  }

  private void postState(final SessionRun run, final State state)
  {
    mainHandler.post(() -> {
      synchronized (lock)
      {
        if (activeRun != run || run.cancelled)
          return;
        if (state == State.LISTENING && run.stopRequested)
          return;
      }
      host.onVoiceStateChanged(state);
    });
  }

  private void postLevel(final SessionRun run, final float rms)
  {
    mainHandler.post(() -> {
      synchronized (lock)
      {
        if (activeRun != run || run.cancelled)
          return;
      }
      host.onVoiceLevel(rms);
    });
  }

  private void postComposing(final SessionRun run, final String text)
  {
    mainHandler.post(() -> {
      synchronized (lock)
      {
        if (activeRun != run || run.cancelled)
          return;
      }
      host.onVoiceComposing(text);
    });
  }

  private void postCancelledIdle(final SessionRun run)
  {
    mainHandler.post(() -> {
      synchronized (lock)
      {
        if (activeRun != null && activeRun != run)
          return;
      }
      host.onVoiceComposing("");
      host.onVoiceStateChanged(State.IDLE);
    });
  }

  private void terminate(final SessionRun run, final String failure)
  {
    synchronized (lock)
    {
      if (activeRun != run)
        return;
      activeRun = null;
      run.stopRequested = true;
      run.buffer.reset();
    }
    mainHandler.post(() -> {
      synchronized (lock)
      {
        if (activeRun != null && activeRun != run)
          return;
      }
      host.onVoiceComposing("");
      if (failure != null)
        host.onVoiceFailure(failure);
      host.onVoiceStateChanged(State.IDLE);
    });
  }

  private void deliverText(final SessionRun run, final String text)
  {
    mainHandler.post(() -> {
      synchronized (lock)
      {
        if (activeRun != run || run.cancelled)
          return;
        activeRun = null;
        run.stopRequested = true;
        run.buffer.reset();
        InputConnection connection = host.getCurrentInputConnection();
        if (connection != null)
          connection.commitText(text, 1);
      }
      host.onVoiceStateChanged(State.IDLE);
    });
  }

  private void stopRecorder(SessionRun run)
  {
    AudioRecord audioRecord;
    synchronized (lock)
    {
      audioRecord = run.recorder;
    }
    if (audioRecord == null)
      return;
    synchronized (run.recorderLock)
    {
      stopQuietly(audioRecord);
    }
  }

  private static void stopQuietly(AudioRecord audioRecord)
  {
    if (audioRecord == null)
      return;
    try
    {
      if (audioRecord.getRecordingState()
          == AudioRecord.RECORDSTATE_RECORDING)
        audioRecord.stop();
    }
    catch (Throwable error)
    {
      Log.w(TAG, "Failed to stop recorder", error);
    }
  }

  private static String failureMessage(Throwable problem)
  {
    String message = problem.getMessage();
    if (message == null || message.isEmpty())
      return problem.getClass().getSimpleName();
    return message;
  }

  private final class SessionRun implements Runnable
  {
    final String language;
    final boolean streaming;
    final PcmBuffer buffer = new PcmBuffer(MAX_SAMPLES);
    final Object recorderLock = new Object();

    volatile AudioRecord recorder;
    volatile boolean stopRequested;
    volatile boolean cancelled;
    /** When the waveform last got a level; Hex's recorder meters every 75 ms. */
    long lastLevelAt;

    SessionRun(String language, boolean streaming)
    {
      this.language = HexSpeech.normalizeLanguage(language);
      this.streaming = streaming;
    }

    @Override
    public void run()
    {
      try
      {
        runSession();
      }
      catch (Throwable error)
      {
        if (!cancelled)
        {
          Log.e(TAG, "Voice input failed", error);
          terminate(this, failureMessage(error));
        }
      }
    }

    private void runSession()
    {
      if (cancelled)
        return;
      Log.i(TAG, "voice_load_model");
      boolean loaded;
      try
      {
        loaded = speech.prepare(language);
      }
      catch (Throwable error)
      {
        if (!cancelled)
        {
          Log.e(TAG, "Failed to load speech model", error);
          terminate(this, "Failed to load speech model");
        }
        return;
      }
      if (cancelled)
        return;
      if (!loaded)
      {
        Log.e(TAG, "Failed to load speech model");
        terminate(this, "Failed to load speech model");
        return;
      }
      if (stopRequested)
      {
        terminate(this, null);
        return;
      }

      TinyAsrEngine.Stream stream = null;
      if (streaming)
      {
        try
        {
          stream = speech.stream_start(language);
        }
        catch (Throwable error)
        {
          Log.e(TAG, "Failed to start voice input", error);
        }
        if (cancelled)
        {
          if (stream != null)
            stream.cancel();
          return;
        }
        if (stream == null)
        {
          Log.e(TAG, "Failed to load speech model");
          terminate(this, "Failed to load speech model");
          return;
        }
      }

      String recorderFailure = null;
      try
      {
        recordAudio(stream);
      }
      catch (Throwable error)
      {
        if (cancelled)
        {
          if (stream != null)
            stream.cancel();
          return;
        }
        if (stopRequested)
          Log.w(TAG, "Recorder stopped with error", error);
        else
          recorderFailure = failureMessage(error);
      }
      if (cancelled)
      {
        if (stream != null)
          stream.cancel();
        return;
      }
      if (recorderFailure != null)
      {
        if (stream != null)
          stream.cancel();
        Log.e(TAG, "Recorder failed: " + recorderFailure);
        terminate(this, recorderFailure);
        return;
      }

      int count;
      synchronized (lock)
      {
        if (cancelled || activeRun != this)
          count = -1;
        else
          count = buffer.size();
      }
      if (count < 0)
      {
        if (stream != null)
          stream.cancel();
        return;
      }
      if (count == 0)
      {
        if (stream != null)
          stream.cancel();
        Log.i(TAG, "voice_empty_audio");
        terminate(this, null);
        return;
      }

      postState(this, State.FINISHING);
      String text = null;
      if (streaming)
      {
        Log.i(TAG, "voice_stream_finish samples=" + count);
        try
        {
          if (!cancelled)
            text = stream.finish();
        }
        catch (Throwable error)
        {
          if (!cancelled)
            Log.e(TAG, "Speech decode failed", error);
        }
      }
      else
      {
        short[] pcm = buffer.toArray();
        Log.i(TAG, "voice_decode_start samples=" + count);
        try
        {
          if (!cancelled)
            text = speech.decode(pcm, count, language, 0L);
        }
        catch (Throwable error)
        {
          if (!cancelled)
            Log.e(TAG, "Speech decode failed", error);
        }
      }
      if (cancelled)
        return;
      if (text == null)
      {
        Log.w(TAG, "voice_decode_failed");
        terminate(this, "Speech recognition failed");
        return;
      }
      if (text.trim().isEmpty())
      {
        Log.i(TAG, "voice_decode_empty");
        terminate(this, "No speech recognized");
        return;
      }
      Log.i(TAG, "voice_decode_done chars=" + text.length());
      deliverText(this, text);
    }

    private void recordAudio(TinyAsrEngine.Stream stream) throws IOException
    {
      if (ContextCompat.checkSelfPermission(context,
          Manifest.permission.RECORD_AUDIO)
          != PackageManager.PERMISSION_GRANTED)
        throw new SecurityException("Microphone permission was revoked");

      int minimumBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE,
          AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
      if (minimumBuffer <= 0)
        throw new IOException("Invalid AudioRecord buffer size: "
            + minimumBuffer);

      // A two-second ring buffer absorbs the live tinyasr pushes (and a model load) without dropping audio.
      AudioRecord audioRecord = new AudioRecord(
          MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
          AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
          Math.max(minimumBuffer, SAMPLE_RATE * 2 * 2));
      try
      {
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED)
          throw new IOException("AudioRecord initialization failed");
        synchronized (lock)
        {
          if (cancelled || stopRequested)
            return;
          recorder = audioRecord;
          audioRecord.startRecording();
        }
        if (audioRecord.getRecordingState()
            != AudioRecord.RECORDSTATE_RECORDING)
          throw new IOException("AudioRecord did not enter recording state");
        if (!cancelled && !stopRequested)
          postState(this, State.LISTENING);
        Log.i(TAG, "voice_listening");

        short[] frame = new short[SAMPLES_PER_FRAME];
        short[] streamChunk = new short[STREAM_CHUNK_SAMPLES];
        int streamChunkLen = 0;
        int frameIndex = 0;
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        try
        {
          while (!stopRequested && !cancelled)
          {
            int read = audioRecord.read(frame, 0, SAMPLES_PER_FRAME);
            if (read <= 0)
            {
              if (stopRequested || cancelled)
                break;
              throw new IOException("AudioRecord read failed: " + read);
            }
            boolean full;
            synchronized (lock)
            {
              if (cancelled || stopRequested)
                break;
              full = !buffer.append(frame, 0, read) || buffer.isFull();
            }
            // Feed the live stream in 200 ms chunks so words show up while talking.
            if (stream != null)
            {
              if (streamChunkLen + read > STREAM_CHUNK_SAMPLES)
              {
                String live = stream.push(streamChunk, 0, streamChunkLen);
                if (live != null)
                  postComposing(this, live);
                streamChunkLen = 0;
              }
              System.arraycopy(frame, 0, streamChunk, streamChunkLen, read);
              streamChunkLen += read;
              if (streamChunkLen >= STREAM_CHUNK_SAMPLES)
              {
                String live = stream.push(streamChunk, 0, streamChunkLen);
                if (live != null)
                  postComposing(this, live);
                streamChunkLen = 0;
              }
            }
            // Same cadence as Hex's recorder: meter at most every 75 ms, so the waveform's dot wave moves
            // and scrolls at the original's speed.
            long now = SystemClock.elapsedRealtime();
            if (now - lastLevelAt >= 75)
            {
              lastLevelAt = now;
              double energy = 0;
              for (int i = 0; i < read; i++)
              {
                double sample = frame[i] / 32768.0;
                energy += sample * sample;
              }
              postLevel(this, (float) Math.sqrt(energy / read));
            }
            frameIndex++;
            if (frameIndex == 1 || frameIndex % 50 == 0)
              Log.i(TAG, "audio_frames=" + frameIndex);
            if (full)
            {
              Log.i(TAG, "voice_cap_reached frames=" + frameIndex);
              break;
            }
          }
        }
        finally
        {
          Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT);
        }
        if (stream != null && !cancelled && streamChunkLen > 0)
        {
          String live = stream.push(streamChunk, 0, streamChunkLen);
          if (live != null)
            postComposing(this, live);
        }
      }
      finally
      {
        releaseRecorder(audioRecord);
      }
    }

    private void releaseRecorder(AudioRecord audioRecord)
    {
      synchronized (lock)
      {
        if (recorder == audioRecord)
          recorder = null;
      }
      synchronized (recorderLock)
      {
        stopQuietly(audioRecord);
        try
        {
          audioRecord.release();
        }
        catch (Throwable error)
        {
          Log.w(TAG, "Failed to release recorder", error);
        }
      }
    }
  }
}
