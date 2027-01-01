package juloo.keyboard2.voice;

/** JNI bridge to the tinyasr/tinylid static library built from cpp/tinyasr. */
final class TinyAsrNative
{
  static
  {
    TinyAsrLoader.load();
  }

  private TinyAsrNative() {}

  /** Returns a native models handle, or 0 on failure. */
  static native long load(String asr_path, String vad_path);

  static native void free(long handle);

  /** Returns a UTF-8 JSON array of words ({"text", "start", "end", "sure"}), or null on
      failure/cancellation. [phrases], one per line or null, are preferred where the sound allows. */
  static native byte[] decode(long handle, short[] pcm, int count, String language,
      String phrases, long job);

  /** Requests cooperative cancellation of the decode running for [job] (0 is a no-op). */
  static native void abort(long job);

  /** Loads tinylid (with the Silero VAD); returns a native handle or 0 on failure. */
  static native long lidLoad(String lid_path, String vad_path);

  static native void lidFree(long handle);

  /** Returns "lang|p" for the detected language among [candidates], or null. */
  static native String lidDetect(long handle, short[] pcm, int count, String candidates);

  /** How likely each of [candidates] ("en,ru") is spoken in [count] samples from [offset]; null when there
      is no speech or on failure. */
  static native float[] lidProbabilities(long handle, short[] pcm, int offset, int count,
      String candidates);

  /** How well the text decoded since the last call fits its sound: mean log-probability per 40 ms,
      closer to 0 is better, -1 when nothing was decoded. */
  static native float takeFit();

  /** Starts a live streaming session for one language; returns a native handle or 0 on failure. */
  static native long sessionNew(long models_handle, String language);

  /** Pushes audio; returns a JSON array of events, or null on failure. */
  static native byte[] sessionPush(long session, short[] pcm, int offset, int count);

  /** Finishes the session; returns the final JSON array of events, or null on failure. */
  static native byte[] sessionFinish(long session);

  static native void sessionFree(long session);
}
