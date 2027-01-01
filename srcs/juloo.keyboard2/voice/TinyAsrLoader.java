package juloo.keyboard2.voice;

import android.util.Log;
import java.io.BufferedReader;
import java.io.FileReader;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Picks and loads one of the packaged tinyasr JNI libraries for the running CPU.
    The APK contains a generic ARMv8-A baseline (libtinyasrjni.so) and an ARMv8.2-A tuned build
    (libtinyasrjni_v82.so, cortex-a78 + dotprod/fp16/LSE). Both export the same JNI symbols, so
    only one may be loaded per process. */
final class TinyAsrLoader
{
  private static final String TAG = "TinyAsr";
  static final String BASELINE_LIB = "tinyasrjni";
  static final String TUNED_LIB = "tinyasrjni_v82";
  private static final String CPUINFO_PATH = "/proc/cpuinfo";

  // Features required by the ARMv8.2-A build: dotprod (asimddp), FP16 (fphp and asimdhp),
  // LSE atomics (atomics, emitted for the C bridge's _Atomic operations and Rust atomics) and
  // RCpc (lrcpc: the cortex-a78 code contains unconditional LDAPR loads).
  private static final String[] ARMV82_FEATURES = {
    "asimddp", "fphp", "asimdhp", "atomics", "lrcpc"
  };

  private TinyAsrLoader() {}

  /** Returns true when [cpuinfo] advertises every feature the tuned library may use. */
  static boolean supports_armv82(String cpuinfo)
  {
    if (cpuinfo == null || cpuinfo.isEmpty())
      return false;
    boolean saw_features = false;
    for (String line : cpuinfo.split("\n"))
    {
      int colon = line.indexOf(':');
      if (colon < 0)
        continue;
      String key = line.substring(0, colon).trim();
      if (!key.equalsIgnoreCase("Features"))
        continue;
      saw_features = true;
      Set<String> features = new HashSet<>();
      for (String token : line.substring(colon + 1).trim().split("\\s+"))
        features.add(token.toLowerCase(Locale.ROOT));
      for (String required : ARMV82_FEATURES)
        if (!features.contains(required))
          return false;
    }
    return saw_features;
  }

  static String library_for(String cpuinfo)
  {
    return supports_armv82(cpuinfo) ? TUNED_LIB : BASELINE_LIB;
  }

  static void load()
  {
    String lib = library_for(read_cpuinfo());
    System.loadLibrary(lib);
    Log.i(TAG, "Loaded native library " + lib);
  }

  private static String read_cpuinfo()
  {
    StringBuilder text = new StringBuilder();
    try (BufferedReader reader = new BufferedReader(new FileReader(CPUINFO_PATH)))
    {
      char[] buffer = new char[4096];
      int n;
      while ((n = reader.read(buffer)) >= 0)
        text.append(buffer, 0, n);
    }
    catch (Exception e)
    {
      return null;
    }
    return text.toString();
  }
}
