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
import java.util.concurrent.atomic.AtomicLong;
import juloo.keyboard2.voice.HexSpeech;
import juloo.keyboard2.voice.PcmBuffer;
import juloo.keyboard2.voice.PcmQueue;
import juloo.keyboard2.voice.TinyAsrEngine;
import juloo.keyboard2.voice.VoiceLanguageChoice;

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
  /** Bound on queued live-stream chunks (20 s of audio) between capture and inference. */
  private static final int QUEUE_CAPACITY_CHUNKS = 100;
  /** How long the inference worker sleeps between queue polls so it can apply overrides/cancels. */
  private static final long QUEUE_POLL_MS = 50L;
  /** Warn this many seconds before the 60 s recording cap. */
  private static final int LIMIT_WARNING_SECONDS = 5;
  private static final int LIMIT_WARNING_SAMPLES = SAMPLE_RATE * LIMIT_WARNING_SECONDS;
  /** Unique nonzero ids for cooperative cancellation of batch decodes. */
  private static final AtomicLong NEXT_BATCH_JOB = new AtomicLong(1);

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
    /** The recognition language (lowercase code or "auto") and whether a language decision is
        pending; on the main thread. */
    void onVoiceLanguage(String language, boolean pending);
    /** Seconds left before the recording cap is reached; on the main thread. */
    void onVoiceLimitWarning(int secondsRemaining);
    /** The final transcript when [getCurrentInputConnection] is null (e.g. the floating bubble);
        on the main thread. */
    default void onVoiceText(String text) {}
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
    SessionRun run;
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
      run = new SessionRun(language, streaming);
      activeRun = run;
    }
    Log.i(TAG, "voice_start_requested language=" + HexSpeech.normalizeLanguage(language)
        + " streaming=" + streaming);
    postState(run, State.CONNECTING);
    run.updateLanguage(VoiceLanguageChoice.initial(run.language, run.candidates), false);
    // Capture starts immediately while the inference worker prepares the model in parallel.
    Thread capture = new Thread(run::captureLoop, "hex-voice-capture");
    capture.setDaemon(true);
    capture.start();
    executor.execute(run::inferenceLoop);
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
    run.signalCapture();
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
    if (run.job != 0)
      speech.abort(run.job);
    run.queue.clear();
    run.queue.close();
    run.signalCapture();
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

  /** Candidate languages for the active recording (layout language plus selected languages, or
      the automatic set); empty when idle. */
  public String[] languageCandidates()
  {
    synchronized (lock)
    {
      if (activeRun == null)
        return new String[0];
      return activeRun.candidates.clone();
    }
  }

  /** Forces [language] (one of the active recording's candidates) for the rest of the recording.
      Returns false when idle or [language] is not a candidate. */
  public boolean overrideLanguage(String language)
  {
    SessionRun run;
    String target;
    synchronized (lock)
    {
      run = activeRun;
      if (run == null || run.cancelled || run.stopRequested)
        return false;
      target = VoiceLanguageChoice.resolve(run.candidates, language);
      if (target == null)
        return false;
      run.selectedLanguage = target;
      run.manualOverrideUsed = true;
    }
    run.updateLanguage(target, false);
    return true;
  }

  /** Cycles the active recording to the next language candidate; no-op with fewer than two. */
  public boolean cycleLanguage()
  {
    SessionRun run;
    String current;
    synchronized (lock)
    {
      run = activeRun;
      if (run == null || run.cancelled || run.stopRequested)
        return false;
      current = run.selectedLanguage;
    }
    String next = VoiceLanguageChoice.next(run.candidates, current);
    if (next == null)
      return false;
    if (VoiceLanguageChoice.AUTO.equals(next))
    {
      synchronized (lock)
      {
        if (activeRun != run || run.cancelled || run.stopRequested)
          return false;
        run.selectedLanguage = null;
      }
      run.updateLanguage(VoiceLanguageChoice.AUTO, false);
      return true;
    }
    return overrideLanguage(next);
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

  private void postLimitWarning(final SessionRun run, final int secondsRemaining)
  {
    mainHandler.post(() -> {
      synchronized (lock)
      {
        if (activeRun != run || run.cancelled)
          return;
      }
      host.onVoiceLimitWarning(secondsRemaining);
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
    run.queue.close();
    run.signalCapture();
    stopRecorder(run);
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
        else
          host.onVoiceText(text);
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
      synchronized (lock)
      {
        if (run.recorder != audioRecord)
          return;
      }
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

  private final class SessionRun
  {
    final String language;
    final boolean streaming;
    final String[] candidates;
    /** Batch decode job id for cooperative cancellation; 0 for streaming runs. */
    final long job;
    final PcmBuffer buffer = new PcmBuffer(MAX_SAMPLES);
    final PcmQueue queue = new PcmQueue(QUEUE_CAPACITY_CHUNKS);
    final Object recorderLock = new Object();
    final Object captureMonitor = new Object();

    volatile AudioRecord recorder;
    volatile boolean stopRequested;
    volatile boolean cancelled;
    volatile boolean captureStarted;
    volatile boolean captureDone;
    volatile boolean recognitionReady;
    volatile String captureFailure;
    /** Language requested by a chip tap; applied by the inference worker / batch decode. */
    volatile String selectedLanguage;
    volatile boolean manualOverrideUsed;
    /** When the waveform last got a level; Hex's recorder meters every 75 ms. */
    long lastLevelAt;
    /** Queue drops already logged by the capture thread. */
    long loggedDrops;
    /** Guarded by [lock]. */
    String publishedLanguage;
    boolean publishedPending;
    boolean listeningPosted;

    SessionRun(String language, boolean streaming)
    {
      this.language = HexSpeech.normalizeLanguage(language);
      this.streaming = streaming;
      this.candidates = VoiceLanguageChoice.candidates(this.language);
      this.job = NEXT_BATCH_JOB.getAndIncrement();
    }

    void signalCapture()
    {
      synchronized (captureMonitor)
      {
        captureMonitor.notifyAll();
      }
    }

    void updateLanguage(String language, boolean pending)
    {
      if (language == null || language.isEmpty())
        language = VoiceLanguageChoice.AUTO;
      final String lang = language;
      final boolean pend = pending;
      synchronized (lock)
      {
        if (cancelled || activeRun != this)
          return;
        if (lang.equals(publishedLanguage) && pend == publishedPending)
          return;
        publishedLanguage = lang;
        publishedPending = pend;
        mainHandler.post(() -> {
          synchronized (lock)
          {
            if (activeRun != this || cancelled)
              return;
          }
          host.onVoiceLanguage(lang, pend);
        });
      }
    }

    private void maybePostListening()
    {
      synchronized (lock)
      {
        if (cancelled || stopRequested || activeRun != this)
          return;
        if (listeningPosted || captureDone || !recognitionReady || !captureStarted)
          return;
        listeningPosted = true;
      }
      Log.i(TAG, "voice_listening");
      postState(this, State.LISTENING);
    }

    private void offerChunk(short[] chunk, int count)
    {
      if (!queue.offer(chunk, 0, count))
        return;
      long dropped = queue.droppedChunks();
      if (dropped > loggedDrops)
      {
        loggedDrops = dropped;
        Log.w(TAG, "voice_queue_overrun dropped_chunks=" + dropped
            + " dropped_samples=" + queue.droppedSamples());
      }
    }

    /** Capture thread: records immediately at audio priority into the buffer and live queue. */
    void captureLoop()
    {
      AudioRecord audioRecord = null;
      short[] streamChunk = streaming ? new short[STREAM_CHUNK_SAMPLES] : null;
      int streamChunkLen = 0;
      int capturedSamples = 0;
      boolean limitWarned = false;
      try
      {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        if (cancelled || stopRequested)
          return;
        if (ContextCompat.checkSelfPermission(context,
            Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED)
          throw new SecurityException("Microphone permission was revoked");

        int minimumBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimumBuffer <= 0)
          throw new IOException("Invalid AudioRecord buffer size: "
              + minimumBuffer);

        // A two-second ring buffer absorbs capture-thread scheduling jitter.
        audioRecord = new AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            Math.max(minimumBuffer, SAMPLE_RATE * 2 * 2));
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED)
          throw new IOException("AudioRecord initialization failed");
        synchronized (recorderLock)
        {
          synchronized (lock)
          {
            if (cancelled || stopRequested)
              return;
            recorder = audioRecord;
          }
          audioRecord.startRecording();
          if (audioRecord.getRecordingState()
              != AudioRecord.RECORDSTATE_RECORDING)
            throw new IOException("AudioRecord did not enter recording state");
        }
        captureStarted = true;
        Log.i(TAG, "voice_capture_started");
        maybePostListening();

        short[] frame = new short[SAMPLES_PER_FRAME];
        int frameIndex = 0;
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
          capturedSamples += read;
          // Feed the live stream in 200 ms chunks so words show up while talking.
          if (streamChunk != null)
          {
            if (streamChunkLen + read > STREAM_CHUNK_SAMPLES)
            {
              offerChunk(streamChunk, streamChunkLen);
              streamChunkLen = 0;
            }
            System.arraycopy(frame, 0, streamChunk, streamChunkLen, read);
            streamChunkLen += read;
            if (streamChunkLen >= STREAM_CHUNK_SAMPLES)
            {
              offerChunk(streamChunk, streamChunkLen);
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
          if (!limitWarned && capturedSamples >= MAX_SAMPLES - LIMIT_WARNING_SAMPLES)
          {
            limitWarned = true;
            postLimitWarning(this, LIMIT_WARNING_SECONDS);
          }
          if (full)
          {
            Log.i(TAG, "voice_cap_reached frames=" + frameIndex);
            break;
          }
        }
        if (streamChunk != null && !cancelled && streamChunkLen > 0)
          offerChunk(streamChunk, streamChunkLen);
      }
      catch (Throwable error)
      {
        if (!cancelled)
        {
          if (stopRequested)
            Log.w(TAG, "Recorder stopped with error", error);
          else
          {
            captureFailure = failureMessage(error);
            Log.e(TAG, "Recorder failed: " + captureFailure, error);
          }
        }
      }
      finally
      {
        if (audioRecord != null)
          releaseRecorder(audioRecord);
        queue.close();
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT);
        synchronized (captureMonitor)
        {
          captureDone = true;
          captureMonitor.notifyAll();
        }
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

    /** Inference worker: prepares the model, then consumes the queue (or the batch buffer). */
    void inferenceLoop()
    {
      Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT);
      try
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
        if (captureFailure != null)
        {
          Log.e(TAG, "Recorder failed: " + captureFailure);
          terminate(this, captureFailure);
          return;
        }
        if (streaming)
          runStreaming();
        else
          runBatch();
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

    private void runStreaming()
    {
      TinyAsrEngine.Stream stream = null;
      try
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
        recognitionReady = true;
        maybePostListening();
        publishStreamLanguage(stream);

        while (!cancelled)
        {
          if (captureFailure != null)
            break;
          applySelectedLanguage(stream);
          short[] chunk;
          try
          {
            chunk = queue.take(QUEUE_POLL_MS);
          }
          catch (InterruptedException error)
          {
            if (cancelled)
              break;
            continue;
          }
          if (chunk == null)
          {
            if (queue.isClosedAndEmpty())
              break;
            continue;
          }
          if (cancelled || captureFailure != null)
            break;
          applySelectedLanguage(stream);
          String live = stream.push(chunk, 0, chunk.length);
          if (live != null)
            postComposing(this, live);
          publishStreamLanguage(stream);
        }
        if (cancelled)
        {
          stream.cancel();
          return;
        }
        if (captureFailure != null)
        {
          stream.cancel();
          Log.e(TAG, "Recorder failed: " + captureFailure);
          terminate(this, captureFailure);
          return;
        }
        int count = capturedCount();
        if (count < 0)
        {
          stream.cancel();
          return;
        }
        if (count == 0)
        {
          stream.cancel();
          Log.i(TAG, "voice_empty_audio");
          terminate(this, null);
          return;
        }
        postState(this, State.FINISHING);
        String text = null;
        Log.i(TAG, "voice_stream_finish samples=" + count);
        try
        {
          if (!cancelled)
            text = stream.finish();
          if (!cancelled && VoiceLanguageChoice.needsTracker(candidates, manualOverrideUsed))
          {
            short[] audio;
            synchronized (lock)
            {
              audio = buffer.toArray();
            }
            String tracked = speech.decode(audio, audio.length, language, job);
            if (tracked != null && !tracked.trim().isEmpty())
              text = tracked;
          }
        }
        catch (Throwable error)
        {
          if (!cancelled)
            Log.e(TAG, "Speech decode failed", error);
        }
        if (cancelled)
        {
          stream.cancel();
          return;
        }
        if (text == null)
        {
          stream.cancel();
          Log.w(TAG, "voice_decode_failed");
          terminate(this, "Speech recognition failed");
          return;
        }
        if (text.trim().isEmpty())
        {
          stream.cancel();
          Log.i(TAG, "voice_decode_empty");
          terminate(this, "No speech recognized");
          return;
        }
        Log.i(TAG, "voice_decode_done chars=" + text.length());
        deliverText(this, text);
      }
      catch (Throwable error)
      {
        if (stream != null)
          stream.cancel();
        if (!cancelled)
        {
          Log.e(TAG, "Speech decode failed", error);
          terminate(this, failureMessage(error));
        }
      }
    }

    private int capturedCount()
    {
      synchronized (lock)
      {
        if (cancelled || activeRun != this)
          return -1;
        return buffer.size();
      }
    }

    private void publishStreamLanguage(TinyAsrEngine.Stream stream)
    {
      String current = stream.current_language();
      boolean pending = stream.detection_pending();
      String target = selectedLanguage;
      if (target == null && candidates.length > 1)
      {
        updateLanguage(VoiceLanguageChoice.AUTO, pending);
        return;
      }
      if (target != null && !target.equals(current))
      {
        // An override was requested: keep showing the target while the worker applies it.
        updateLanguage(target, false);
        return;
      }
      updateLanguage(current == null ? VoiceLanguageChoice.AUTO : current, pending);
    }

    private void applySelectedLanguage(TinyAsrEngine.Stream stream)
    {
      String target = selectedLanguage;
      if (target == null)
        return;
      String current = stream.current_language();
      if (target.equals(current))
        return;
      boolean ok;
      try
      {
        ok = stream.override_language(target);
      }
      catch (Throwable error)
      {
        Log.e(TAG, "Language switch failed", error);
        ok = false;
      }
      if (!ok)
      {
        Log.w(TAG, "Language switch failed: " + target);
        synchronized (lock)
        {
          if (target.equals(selectedLanguage))
            selectedLanguage = null;
        }
        publishStreamLanguage(stream);
        return;
      }
      Log.i(TAG, "voice_language_override=" + target);
      publishStreamLanguage(stream);
    }

    private void runBatch()
    {
      recognitionReady = true;
      maybePostListening();
      if (!waitCaptureDone())
        return;
      if (cancelled)
        return;
      if (captureFailure != null)
      {
        Log.e(TAG, "Recorder failed: " + captureFailure);
        terminate(this, captureFailure);
        return;
      }
      short[] pcm;
      int count;
      synchronized (lock)
      {
        if (cancelled || activeRun != this)
          return;
        pcm = buffer.toArray();
        count = pcm.length;
      }
      if (count == 0)
      {
        Log.i(TAG, "voice_empty_audio");
        terminate(this, null);
        return;
      }
      postState(this, State.FINISHING);
      String decodeLanguage = language;
      String selected = selectedLanguage;
      if (selected != null && VoiceLanguageChoice.resolve(candidates, selected) != null)
        decodeLanguage = selected;
      Log.i(TAG, "voice_decode_start samples=" + count);
      String text = null;
      try
      {
        if (!cancelled)
          text = speech.decode(pcm, count, decodeLanguage, job);
      }
      catch (Throwable error)
      {
        if (!cancelled)
          Log.e(TAG, "Speech decode failed", error);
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

    private boolean waitCaptureDone()
    {
      synchronized (captureMonitor)
      {
        while (!captureDone && !cancelled)
        {
          try
          {
            captureMonitor.wait(50L);
          }
          catch (InterruptedException error)
          {
            if (cancelled)
              return false;
          }
        }
      }
      return !cancelled;
    }
  }
}
