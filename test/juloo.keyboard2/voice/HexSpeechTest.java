package juloo.keyboard2.voice;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class HexSpeechTest
{
  @Test
  public void languageDefaultsToAuto()
  {
    assertEquals("auto", HexSpeech.normalizeLanguage(null));
    assertEquals("auto", HexSpeech.normalizeLanguage(""));
    assertEquals("auto", HexSpeech.normalizeLanguage("   "));
    assertEquals("en", HexSpeech.normalizeLanguage("en"));
    assertEquals("ru", HexSpeech.normalizeLanguage("ru"));
    assertEquals("hy", HexSpeech.normalizeLanguage("hy"));
    assertEquals("en", HexSpeech.normalizeLanguage(" EN "));
    assertEquals("en,hy", HexSpeech.normalizeLanguage("EN, HY"));
  }
}
