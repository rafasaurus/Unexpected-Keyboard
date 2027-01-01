package juloo.keyboard2.voice;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class VoiceLanguageChoiceTest
{
  @Test
  public void initialShowsPrimaryCandidateForPrimarySpec()
  {
    String[] candidates = VoiceLanguageChoice.candidates("!hy,en,ru");
    assertArrayEquals(new String[] { "hy", "en", "ru" }, candidates);
    assertEquals("auto", VoiceLanguageChoice.initial("!hy,en,ru", candidates));
  }

  @Test
  public void finalTrackerReprocessRespectsManualLanguageOverride()
  {
    assertEquals(true, VoiceLanguageChoice.needsTracker(new String[]{"en", "hy"}, false));
    assertEquals(true, VoiceLanguageChoice.needsTracker(new String[]{"hy"}, false));
    assertEquals(false, VoiceLanguageChoice.needsTracker(new String[]{"en"}, false));
    assertEquals(false, VoiceLanguageChoice.needsTracker(new String[]{"en", "hy"}, true));
  }

  @Test
  public void initialShowsAutoForAmbiguousSpecAndCodeForSingle()
  {
    String[] multi = VoiceLanguageChoice.candidates("en,hy");
    assertEquals("auto", VoiceLanguageChoice.initial("en,hy", multi));
    String[] single = VoiceLanguageChoice.candidates("hy");
    assertEquals("hy", VoiceLanguageChoice.initial("hy", single));
    assertEquals("hy", VoiceLanguageChoice.initial("!hy", VoiceLanguageChoice.candidates("!hy")));
    String[] all = VoiceLanguageChoice.candidates("auto");
    assertEquals("auto", VoiceLanguageChoice.initial("auto", all));
  }

  @Test
  public void nextCyclesAndWrapsCandidates()
  {
    String[] candidates = { "hy", "en", "ru" };
    assertEquals("en", VoiceLanguageChoice.next(candidates, "hy"));
    assertEquals("ru", VoiceLanguageChoice.next(candidates, "en"));
    assertEquals("auto", VoiceLanguageChoice.next(candidates, "ru"));
    assertEquals("hy", VoiceLanguageChoice.next(candidates, "auto"));
    assertEquals("hy", VoiceLanguageChoice.next(candidates, null));
    assertEquals("hy", VoiceLanguageChoice.next(candidates, "de"));
  }

  @Test
  public void nextDoesNothingWithFewerThanTwoCandidates()
  {
    assertNull(VoiceLanguageChoice.next(new String[] { "hy" }, "hy"));
    assertNull(VoiceLanguageChoice.next(new String[0], "hy"));
    assertNull(VoiceLanguageChoice.next(null, "hy"));
  }

  @Test
  public void labelsAreUppercaseWithPendingEllipsis()
  {
    assertEquals("HY", VoiceLanguageChoice.label("hy", false));
    assertEquals("HY\u2026", VoiceLanguageChoice.label("hy", true));
    assertEquals("UK", VoiceLanguageChoice.label("uk", false));
    assertEquals("AUTO", VoiceLanguageChoice.label(null, false));
    assertEquals("AUTO", VoiceLanguageChoice.label("auto", false));
    assertEquals("AUTO\u2026", VoiceLanguageChoice.label("auto", true));
  }

  @Test
  public void resolveIsCaseInsensitiveAndRejectsUnlisted()
  {
    String[] candidates = { "hy", "en" };
    assertEquals("en", VoiceLanguageChoice.resolve(candidates, " EN "));
    assertNull(VoiceLanguageChoice.resolve(candidates, "de"));
    assertNull(VoiceLanguageChoice.resolve(candidates, null));
  }
}
