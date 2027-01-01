package juloo.keyboard2.voice;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

/** The words, times and confidences are what the real models gave for recorded sentences. */
public class RussianWordsTest
{
  private static final Set<String> COMMON = new HashSet<String>(Arrays.asList(
        "потому", "что", "купил", "хлеб", "это", "и", "канада", "эволюция", "очень", "а", "потом"));

  private static final Set<String> KNOWN = new HashSet<String>(Arrays.asList("ունեմ", "հետո"));

  private static LanguageTracker.Word word(String text, double start, double end, double sure)
  {
    return new LanguageTracker.Word(text, (float)start, (float)end, (float)sure, false);
  }

  private static String merge(List<LanguageTracker.Word> hy, LanguageTracker.Word... ru)
  {
    return LanguageTracker.text_of(RussianWords.merge(hy, Arrays.asList(ru), COMMON, KNOWN));
  }

  @Test
  public void a_made_up_word_becomes_the_russian_it_was()
  {
    assertEquals("Վաղը հանդիպենք, потому что, այսօր զբաղված եմ։", merge(Arrays.asList(
            word("Վաղը", 0.3, 0.5, -0.1), word("հանդիպենք,", 0.5, 1.1, -0.3),
            word("պտամուշտո,", 1.3, 1.9, -1.0), word("այսօր", 2.1, 2.3, -0.02),
            word("զբաղված", 2.5, 2.9, -0.1), word("եմ։", 2.9, 3.0, -0.1)),
          word("Андиб,", 0.5, 1.0, -0.7), word("потому", 1.3, 1.7, -0.0),
          word("что", 1.8, 1.9, -0.0), word("сбовазем.", 2.6, 2.9, -1.3)));
  }

  @Test
  public void russian_sounding_armenian_after_it_stays()
  {
    assertEquals("խանութ, купил хлеб, հետո եկա տուն։", merge(Arrays.asList(
            word("խանութ,", 0.9, 1.2, -0.2), word("Քուբիլ", 1.4, 1.7, -1.0),
            word("խլիփ,", 1.8, 2.1, -0.8), word("հետո", 2.4, 2.6, -0.02),
            word("եկա", 2.7, 2.8, -0.1), word("տուն։", 2.9, 3.0, -0.2)),
          word("Купил", 1.4, 1.7, -0.0), word("хлеб.", 1.9, 2.1, -0.7),
          word("Это", 2.5, 2.6, -0.1), word("и", 2.8, 2.8, -0.1)));
  }

  @Test
  public void sure_armenian_and_english_words_are_never_touched()
  {
    List<LanguageTracker.Word> hy = Arrays.asList(word("կանադական", 9.8, 10.3, -0.1),
        word("meeting", 10.5, 10.9, -0.9), word("ոչինչ", 11.2, 11.5, -0.01));
    assertEquals(LanguageTracker.text_of(hy), merge(hy, word("канада", 9.8, 10.2, -0.0),
          word("эволюция", 10.5, 10.9, -0.0), word("очень", 11.2, 11.4, -0.1)));
  }

  @Test
  public void an_unsure_russian_word_replaces_nothing()
  {
    List<LanguageTracker.Word> hy = Arrays.asList(word("էվոլյուցիայի", 10.1, 10.6, -1.8));
    assertEquals("էվոլյուցիայի", merge(hy, word("эволюция.", 10.1, 10.6, -0.5)));
  }

  @Test
  public void a_usual_armenian_word_stays_even_when_heard_badly()
  {
    List<LanguageTracker.Word> hy = Arrays.asList(word("ունեմ", 1.2, 1.4, -3.2));
    assertEquals("ունեմ", merge(hy, word("потом", 1.2, 1.4, -0.0)));
  }

  @Test
  public void only_doubtful_armenian_is_heard_again()
  {
    assertFalse(RussianWords.worth_a_look(Arrays.asList(word("Բարեւ", 0, 1, -0.1),
            word("implement", 1, 2, -1.5), word("է", 2, 3, -2))));
    assertTrue(RussianWords.worth_a_look(Arrays.asList(word("պտամուշտո", 0, 1, -1.0))));
  }
}
