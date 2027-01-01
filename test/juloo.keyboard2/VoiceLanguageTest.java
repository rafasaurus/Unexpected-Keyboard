package juloo.keyboard2;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import org.junit.Test;

public class VoiceLanguageTest
{
  private static KeyboardData layout(String lang)
  {
    return new KeyboardData(Collections.<KeyboardData.Row>emptyList(), 10f,
        null, "latin", lang, "latin", "Test", true, true, true, true);
  }

  @Test
  public void autoWhenOptionOff()
  {
    assertEquals("auto", VoiceLanguage.resolve(false, 0,
        Arrays.asList(layout("ru")), layout("en")));
  }

  @Test
  public void currentLayoutLanguageIsUsed()
  {
    assertEquals("ru", VoiceLanguage.resolve(true, 1,
        Arrays.asList(layout("en"), layout("ru")), layout("en")));
  }

  @Test
  public void systemLayoutFallsBackToLocaleLayout()
  {
    assertEquals("hy", VoiceLanguage.resolve(true, 0,
        Arrays.<KeyboardData>asList((KeyboardData)null), layout("hy")));
  }

  @Test
  public void missingLangFallsBackToAuto()
  {
    assertEquals("auto", VoiceLanguage.resolve(true, 0,
        Arrays.asList(layout(null)), layout(null)));
    assertEquals("auto", VoiceLanguage.resolve(true, 0,
        Collections.<KeyboardData>emptyList(), null));
  }

  @Test
  public void outOfRangeIndexFallsBackToFirst()
  {
    assertEquals("en", VoiceLanguage.resolve(true, 5,
        Arrays.asList(layout("en"), layout("ru")), layout("ru")));
    assertEquals("en", VoiceLanguage.resolve(true, -1,
        Arrays.asList(layout("en"), layout("ru")), layout("ru")));
  }

  private static final String[] SUPPORTED = { "en", "ru", "uk", "hy", "ka" };

  @Test
  public void priorityAppliesToSelectedAndAutoBehavior()
  {
    java.util.Set<String> selected = new HashSet<String>(Arrays.asList("en", "hy", "ru"));
    assertEquals("hy,en,ru", VoiceLanguage.prioritySpec(false, null, selected,
        SUPPORTED, "hy,en,ru", false));
    assertEquals("!hy,en,ru", VoiceLanguage.prioritySpec(false, null, selected,
        SUPPORTED, "hy,en,ru", true));
    assertEquals("!ru,hy,en", VoiceLanguage.prioritySpec(true, "ru", selected,
        SUPPORTED, "hy,en,ru", true));
    assertEquals("hy,en,ru", VoiceLanguage.prioritySpec(false, null, selected,
        SUPPORTED, "hy,hy,de,en", false));
  }

  @Test
  public void specForChosenLanguagesAndLayoutOnlyWhenChosen()
  {
    assertEquals("!hy,en,ru", VoiceLanguage.spec_for(true, "hy",
        new HashSet<String>(Arrays.asList("en", "ru", "hy")), SUPPORTED));
    assertEquals("en,ru", VoiceLanguage.spec_for(true, "hy",
        new HashSet<String>(Arrays.asList("en", "ru")), SUPPORTED));
    assertEquals("en,ru,hy", VoiceLanguage.spec_for(false, "hy",
        new HashSet<String>(Arrays.asList("en", "ru", "hy")), SUPPORTED));
    assertEquals("!hy,en,ru,uk,ka", VoiceLanguage.spec_for(true, "hy",
        Collections.<String>emptySet(), SUPPORTED));
    assertEquals("en,ru,uk,hy,ka", VoiceLanguage.spec_for(false, null, null, SUPPORTED));
    assertEquals("en,ru,uk,hy,ka", VoiceLanguage.spec_for(false, null,
        new HashSet<String>(Arrays.asList("de")), SUPPORTED));
    assertEquals("ru", VoiceLanguage.spec_for(false, null,
        new HashSet<String>(Arrays.asList("ru")), SUPPORTED));
  }
}
