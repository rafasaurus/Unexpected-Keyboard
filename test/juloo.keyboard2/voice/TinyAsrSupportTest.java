package juloo.keyboard2.voice;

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
  public void tinyasrIsUsedOnlyWhenItHasTheLanguage()
  {
    assertTrue(HexSpeech.use_tinyasr("tinyasr", "en"));
    assertTrue(HexSpeech.use_tinyasr("tinyasr", "ru"));
    assertTrue(HexSpeech.use_tinyasr("tinyasr", "hy"));
    assertTrue(HexSpeech.use_tinyasr("tinyasr", " HY "));
    assertFalse(HexSpeech.use_tinyasr("tinyasr", "auto"));
    assertFalse(HexSpeech.use_tinyasr("tinyasr", "de"));
    assertFalse(HexSpeech.use_tinyasr("tinyasr", null));
    assertFalse(HexSpeech.use_tinyasr("whisper_tiny", "en"));
    assertFalse(HexSpeech.use_tinyasr(null, "en"));
  }
}
