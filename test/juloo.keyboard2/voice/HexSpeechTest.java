package juloo.keyboard2.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class HexSpeechTest
{
  @Test
  public void nullBytesReturnNull()
  {
    assertNull(HexSpeech.bytesToText(null));
  }

  @Test
  public void asciiTextIsDecoded()
  {
    assertEquals("hello world", HexSpeech.bytesToText("hello world".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  public void multibyteUtf8IsDecoded()
  {
    assertEquals("端到端", HexSpeech.bytesToText("端到端".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  public void surroundingWhitespaceIsTrimmed()
  {
    assertEquals("hello", HexSpeech.bytesToText(" \t hello \n".getBytes(StandardCharsets.UTF_8)));
    assertEquals("端到端", HexSpeech.bytesToText("  端到端\n".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  public void emptyBytesReturnEmptyString()
  {
    assertEquals("", HexSpeech.bytesToText(new byte[0]));
  }

  @Test
  public void languageDefaultsToAuto()
  {
    assertEquals("auto", HexSpeech.normalizeLanguage(null));
    assertEquals("auto", HexSpeech.normalizeLanguage(""));
    assertEquals("en", HexSpeech.normalizeLanguage("en"));
    assertEquals("ru", HexSpeech.normalizeLanguage("ru"));
    assertEquals("hy", HexSpeech.normalizeLanguage("hy"));
    assertEquals("auto", HexSpeech.normalizeLanguage("   "));
    assertEquals("en", HexSpeech.normalizeLanguage(" EN "));
  }
}
