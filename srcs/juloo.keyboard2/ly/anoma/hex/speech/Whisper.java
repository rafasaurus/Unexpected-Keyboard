package ly.anoma.hex.speech;

import android.content.res.AssetManager;

public final class Whisper
{
  static
  {
    System.loadLibrary("hexspeech");
  }

  private Whisper() {}

  public static native long load(AssetManager assets, String file);
  public static native void free(long handle);
  public static native byte[] decode(long handle, boolean small, short[] pcm, int count, int threads, String language, boolean translate, String prompt, long job);
  public static native void abort(long job);
  public static native long[] timings();
  public static native long[] language();
  public static native boolean threadPool(long handle, int threads, long fastCores);
  public static native String library();
  public static native long usableCores(long fast, int threads);
  public static native long poolCores(long handle);
}
