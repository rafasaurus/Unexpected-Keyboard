package juloo.keyboard2.voice;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TinyAsrSupportTest
{
  @Test
  public void emptySegmentCanRetryTheDetectorsOtherSelectedLanguage()
  {
    String[] candidates = { "en", "hy", "ru" };
    assertEquals("hy", TinyAsrEngine.empty_retry_language("en", candidates, "hy|0.42", ""));
    assertNull(TinyAsrEngine.empty_retry_language("en", candidates, "hy|0.42", "hello"));
    assertNull(TinyAsrEngine.empty_retry_language("en", candidates, "en|0.42", ""));
    assertNull(TinyAsrEngine.empty_retry_language("en", candidates, "de|0.99", ""));
    assertNull(TinyAsrEngine.empty_retry_language("en", candidates, null, ""));
  }
  @Test
  public void bundledModelsCoverArmenianAndEnglishRussian()
  {
    assertEquals("en-ru-uk.tzf", TinyAsrEngine.model_asset("en"));
    assertEquals("en-ru-uk.tzf", TinyAsrEngine.model_asset("ru"));
    assertEquals("en-ru-uk.tzf", TinyAsrEngine.model_asset("uk"));
    assertEquals("ka-hy.tzf", TinyAsrEngine.model_asset("hy"));
    assertEquals("ka-hy.tzf", TinyAsrEngine.model_asset("ka"));
    assertNull(TinyAsrEngine.model_asset("de"));
    assertNull(TinyAsrEngine.model_asset("auto"));
    assertNull(TinyAsrEngine.model_asset(null));
  }

  @Test
  public void armenianModelIsSelectable()
  {
    assertEquals("ohanasr-v1-mini.tzf", TinyAsrEngine.model_asset("hy", "ohanasr"));
    assertEquals("ka-hy.tzf", TinyAsrEngine.model_asset("hy", "tinyasr"));
    assertEquals("ohanasr-v1-mini.tzf", TinyAsrEngine.model_asset("en", "ohanasr"));
    assertEquals("ohanasr-v1-mini.tzf", TinyAsrEngine.model_asset("ru", "ohanasr"));
    assertEquals("en-ru-uk.tzf", TinyAsrEngine.model_asset("en", "tinyasr"));
    assertEquals("en-ru-uk.tzf", TinyAsrEngine.model_asset("uk", "ohanasr"));
    assertEquals("ka-hy.tzf", TinyAsrEngine.model_asset("ka", "ohanasr"));
  }

  @Test
  public void primarySpecKeepsLayoutLanguageFirst()
  {
    assertArrayEquals(new String[] { "hy", "en", "ru" },
        TinyAsrEngine.candidates_of("!hy,en,ru"));
    assertTrue(TinyAsrEngine.primary_mode("!hy,en"));
    assertFalse(TinyAsrEngine.primary_mode("hy,en"));
    assertFalse(TinyAsrEngine.primary_mode("auto"));
  }

  @Test
  public void lidResultCarriesLanguageAndProbability()
  {
    assertEquals("hy", TinyAsrEngine.lid_language("hy|0.9260"));
    assertEquals(0.926f, TinyAsrEngine.lid_probability("hy|0.9260"), 0.001f);
    assertEquals("en", TinyAsrEngine.lid_language("en"));
    assertEquals(1f, TinyAsrEngine.lid_probability("en"), 0.001f);
    assertNull(TinyAsrEngine.lid_language(null));
  }

  @Test
  public void candidatesOfSingleCode()
  {
    assertArrayEquals(new String[] { "hy" },
        TinyAsrEngine.candidates_of("hy"));
    assertArrayEquals(new String[] { "ru" },
        TinyAsrEngine.candidates_of(" RU "));
  }

  @Test
  public void candidatesOfListKeepsOrderAndFiltersUnsupported()
  {
    assertArrayEquals(new String[] { "en", "hy" },
        TinyAsrEngine.candidates_of("EN, hy, de"));
    assertArrayEquals(new String[] { "ru", "en" },
        TinyAsrEngine.candidates_of("ru,en"));
  }

  @Test
  public void missingSpecFallsBackToAllSupported()
  {
    assertArrayEquals(TinyAsrEngine.LANGUAGES,
        TinyAsrEngine.candidates_of(null));
    assertArrayEquals(TinyAsrEngine.LANGUAGES,
        TinyAsrEngine.candidates_of("auto"));
    assertArrayEquals(TinyAsrEngine.LANGUAGES,
        TinyAsrEngine.candidates_of("de"));
  }

  private static short[] constant(int samples, int value)
  {
    short[] out = new short[samples];
    java.util.Arrays.fill(out, (short) value);
    return out;
  }

  private static short[] concat(short[]... parts)
  {
    int total = 0;
    for (short[] part : parts)
      total += part.length;
    short[] out = new short[total];
    int at = 0;
    for (short[] part : parts)
    {
      System.arraycopy(part, 0, out, at, part.length);
      at += part.length;
    }
    return out;
  }

  @Test
  public void speechSegmentsSplitOnPauseSilence()
  {
    short[] pcm = concat(
        constant(16000, 1000),
        constant(8000, 0),
        constant(16000, 1000));
    int[][] segments = TinyAsrEngine.speech_segments(pcm, pcm.length);
    assertEquals(2, segments.length);
    assertArrayEquals(new int[] { 0, 16000 }, segments[0]);
    assertArrayEquals(new int[] { 24000, 40000 }, segments[1]);
  }

  @Test
  public void speechSegmentsKeepShortGapsAndIgnoreSilence()
  {
    short[] pcm = concat(
        constant(3200, 1000),
        constant(6400, 0),
        constant(3200, 1000));
    int[][] segments = TinyAsrEngine.speech_segments(pcm, pcm.length);
    assertEquals(1, segments.length);
    assertArrayEquals(new int[] { 0, 12800 }, segments[0]);
    assertEquals(0,
        TinyAsrEngine.speech_segments(constant(16000, 0), 16000).length);
    assertEquals(0, TinyAsrEngine.speech_segments(new short[0], 0).length);
  }

  @Test
  public void primarySegmentKeepsLanguageUnlessConfidentSwitch()
  {
    String[] candidates = { "hy", "en", "ru" };
    assertEquals("hy",
        TinyAsrEngine.segment_language("hy", candidates, "hy|0.9"));
    assertEquals("hy",
        TinyAsrEngine.segment_language("hy", candidates, "hy|0.5"));
    assertEquals("hy",
        TinyAsrEngine.segment_language("hy", candidates, "en|0.79"));
    assertEquals("en",
        TinyAsrEngine.segment_language("hy", candidates, "en|0.8"));
    assertEquals("hy",
        TinyAsrEngine.segment_language("en", candidates, "HY|0.9"));
    assertEquals("hy",
        TinyAsrEngine.segment_language("hy", candidates, "de|0.99"));
    assertEquals("hy",
        TinyAsrEngine.segment_language("hy", candidates, null));
  }

  @Test
  public void confidentDetectionNeedsThresholdBothWays()
  {
    String[] candidates = { "hy", "en" };
    assertNull(TinyAsrEngine.confident_detection(candidates, "hy|0.79"));
    assertEquals("hy",
        TinyAsrEngine.confident_detection(candidates, "hy|0.8"));
    assertEquals("en",
        TinyAsrEngine.confident_detection(candidates, "EN|0.95"));
    assertNull(TinyAsrEngine.confident_detection(candidates, "de|0.99"));
    assertNull(TinyAsrEngine.confident_detection(candidates, null));
  }

  @Test
  public void joinFlagHandlingSkipsSpaceBeforeJoinedWord()
  {
    StringBuilder out = new StringBuilder();
    TinyAsrEngine.append_word_text(out, "Hel", false);
    TinyAsrEngine.append_word_text(out, "lo", true);
    TinyAsrEngine.append_word_text(out, "world", false);
    assertEquals("Hello world", out.toString());
    out.setLength(0);
    TinyAsrEngine.append_word_text(out, "", false);
    TinyAsrEngine.append_word_text(out, null, false);
    TinyAsrEngine.append_word_text(out, "a", true);
    TinyAsrEngine.append_word_text(out, "b", false);
    assertEquals("a b", out.toString());
  }

  @Test
  public void adaptiveVoiceThresholdStaysAboveNoiseFloor()
  {
    assertEquals(0.012f, TinyAsrEngine.voice_threshold(0f), 0.0001f);
    assertTrue(TinyAsrEngine.is_voiced(0.02f, 0f));
    assertFalse(TinyAsrEngine.is_voiced(0.01f, 0f));
    assertFalse(TinyAsrEngine.is_voiced(0.02f, 0.01f));
    assertTrue(TinyAsrEngine.is_voiced(0.03f, 0.01f));
    assertTrue(TinyAsrEngine.update_noise_floor(0.01f, 0.002f) < 0.01f);
    float raised = TinyAsrEngine.update_noise_floor(0.01f, 0.05f);
    assertTrue(raised > 0.01f && raised < 0.012f);
  }

  @Test
  public void armv82SelectionRequiresTunedFeatures()
  {
    String pixel = "processor\t: 0\n"
        + "BogoMIPS\t: 49.15\n"
        + "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp "
        + "asimdhp cpuid asimdrdm lrcpc dcpop asimddp ssbs\n"
        + "CPU implementer\t: 0x41\n";
    assertTrue(TinyAsrLoader.supports_armv82(pixel));
    assertEquals("tinyasrjni_v82", TinyAsrLoader.library_for(pixel));

    String armv8 = "processor\t: 0\n"
        + "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32\n";
    assertFalse(TinyAsrLoader.supports_armv82(armv8));
    assertEquals("tinyasrjni", TinyAsrLoader.library_for(armv8));

    assertFalse(TinyAsrLoader.supports_armv82(null));
    assertFalse(TinyAsrLoader.supports_armv82(""));
    assertFalse(TinyAsrLoader.supports_armv82("processor\t: 0\nCPU implementer\t: 0x41\n"));
  }

  @Test
  public void armv82SelectionNeedsEveryFeatureAndCore()
  {
    String[] required = { "asimddp", "fphp", "asimdhp", "atomics", "lrcpc" };
    for (String missing : required)
    {
      StringBuilder features = new StringBuilder("fp asimd");
      for (String feature : required)
        if (!feature.equals(missing))
          features.append(' ').append(feature);
      String cpuinfo = "Features\t: " + features + "\n";
      assertFalse("missing " + missing, TinyAsrLoader.supports_armv82(cpuinfo));
      assertEquals("tinyasrjni", TinyAsrLoader.library_for(cpuinfo));
    }
    String full = "fp asimd asimddp fphp asimdhp atomics lrcpc";
    String mixed = "processor\t: 0\nFeatures\t: " + full + "\n"
        + "processor\t: 1\nFeatures\t: fp asimd asimddp fphp atomics lrcpc\n";
    assertFalse(TinyAsrLoader.supports_armv82(mixed));
    String both = "processor\t: 0\nFeatures\t: " + full + "\n"
        + "processor\t: 1\nFeatures\t: " + full + "\n";
    assertTrue(TinyAsrLoader.supports_armv82(both));
  }

  @Test
  public void detectionWaitsForVoicedAudioAndNewAudio()
  {
    assertFalse(TinyAsrEngine.detect_due(31999, 0));
    assertTrue(TinyAsrEngine.detect_due(32000, 0));
    assertFalse(TinyAsrEngine.detect_due(32000, 32000));
    assertFalse(TinyAsrEngine.detect_due(38399, 32000));
    assertTrue(TinyAsrEngine.detect_due(38400, 32000));
    assertFalse(TinyAsrEngine.hold_cap_reached(0, 8000));
    assertTrue(TinyAsrEngine.hold_cap_reached(96000, 1000));
    assertFalse(TinyAsrEngine.hold_cap_reached(1000, 99199));
    assertTrue(TinyAsrEngine.hold_cap_reached(1000, 99200));
  }
}
