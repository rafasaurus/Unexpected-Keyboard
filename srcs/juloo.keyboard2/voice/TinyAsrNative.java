package juloo.keyboard2.voice;

/** JNI bridge to the tinyasr static library built from cpp/tinyasr. */
final class TinyAsrNative
{
  static
  {
    System.loadLibrary("tinyasrjni");
  }

  private TinyAsrNative() {}

  /** Returns a native models handle, or 0 on failure. */
  static native long load(String asr_path, String vad_path);

  static native void free(long handle);

  /** Returns a UTF-8 JSON array of word events ({"text": ...}), or null on failure. */
  static native byte[] decode(long handle, short[] pcm, int count, String language);
}
