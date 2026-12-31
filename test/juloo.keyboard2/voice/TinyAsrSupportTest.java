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
}
