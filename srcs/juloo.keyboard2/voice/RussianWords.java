package juloo.keyboard2.voice;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Puts Russian words back into Armenian speech. The Armenian model can write English words but not
    Russian ones: "потому что" becomes a made-up Armenian word it is unsure of. The same sound is
    then heard in Russian, and only certain, common Russian words replace only doubtful ones. */
final class RussianWords
{
  /** The Armenian model is usually surer than this of the words it knows (log-probability). */
  private static final float DOUBT = -0.25f;
  private static final int SHORTEST_DOUBTFUL = 4;
  /** Demands on the Russian words: each one, their mean, and the best of them. */
  private static final float EACH_SURE = -0.9f;
  private static final float MEAN_SURE = -0.5f;
  private static final float BEST_SURE = -0.15f;
  private static final int FEWEST_LETTERS = 5;
  private static final float SHORTEST_WORD_S = 0.04f;
  private static final float NEAR_S = 0.15f;

  private RussianWords() {}

  /** Whether any word may be a Russian one, so that hearing it again is worth the time. */
  static boolean worth_a_look(List<LanguageTracker.Word> armenian)
  {
    for (LanguageTracker.Word word : armenian)
      if (is_doubtful(word) && bare(word.text).length() >= SHORTEST_DOUBTFUL)
        return true;
    return false;
  }

  /** [armenian] with its Russian parts taken from [russian], the same sound heard in Russian.
      [common] holds the usual Russian words in lower case, with е for ё; [known] the usual
      Armenian ones, which are always right. */
  static List<LanguageTracker.Word> merge(List<LanguageTracker.Word> armenian,
      List<LanguageTracker.Word> russian, Set<String> common, Set<String> known)
  {
    List<LanguageTracker.Word> out = new ArrayList<LanguageTracker.Word>(armenian);
    int from = 0;
    while (from < russian.size())
    {
      int to = from;
      while (to < russian.size() && is_certain(russian.get(to), common)
          && !is_over_sure_word(russian.get(to), armenian, known))
        to++;
      int first = from;
      int last = to;
      while (first < last && !is_near_doubt(russian.get(first), armenian))
        first++;
      while (first < last && !is_near_doubt(russian.get(last - 1), armenian))
        last--;
      if (last > first)
        replace(out, russian.subList(first, last), known);
      from = to + 1;
    }
    return out;
  }

  private static void replace(List<LanguageTracker.Word> out, List<LanguageTracker.Word> island,
      Set<String> known)
  {
    int first = -1;
    int last = -1;
    float doubt = 0f;
    for (int i = 0; i < out.size(); i++)
      for (LanguageTracker.Word word : island)
        if (overlap(out.get(i), word))
        {
          if (!is_doubtful(out.get(i)) || known.contains(bare(out.get(i).text)))
            return;
          first = first < 0 ? i : first;
          last = i;
          doubt += out.get(i).sure;
          break;
        }
    if (first < 0)
      return;
    int letters = 0;
    float sum = 0f;
    float best = -Float.MAX_VALUE;
    for (LanguageTracker.Word word : island)
    {
      letters += bare(word.text).length();
      sum += word.sure;
      best = Math.max(best, word.sure);
    }
    float mean = sum / island.size();
    if (letters < FEWEST_LETTERS || best < BEST_SURE || mean < MEAN_SURE
        || mean <= doubt / (last - first + 1))
      return;
    List<LanguageTracker.Word> words = new ArrayList<LanguageTracker.Word>(island);
    LanguageTracker.Word start = words.get(0);
    boolean capital = Character.isUpperCase(out.get(first).text.charAt(0)) && first == 0;
    words.set(0, start.with_text(capital ? start.text
          : start.text.substring(0, 1).toLowerCase(Locale.ROOT) + start.text.substring(1)));
    // The pauses were heard with the whole sentence in Armenian, so its punctuation stays.
    LanguageTracker.Word end = words.get(words.size() - 1);
    String replaced = out.get(last).text;
    words.set(words.size() - 1, end.with_text(without_ending(end.text)
          + replaced.substring(without_ending(replaced).length())));
    List<LanguageTracker.Word> old = out.subList(first, last + 1);
    old.clear();
    old.addAll(words);
  }

  private static boolean is_certain(LanguageTracker.Word word, Set<String> common)
  {
    return word.sure >= EACH_SURE && common.contains(bare(word.text));
  }

  /** Whether a doubtful word was heard at about the same moment; the two models differ a little. */
  private static boolean is_near_doubt(LanguageTracker.Word word,
      List<LanguageTracker.Word> armenian)
  {
    for (LanguageTracker.Word other : armenian)
      if (is_doubtful(other) && word.start <= other.end + NEAR_S && other.start <= word.end + NEAR_S)
        return true;
    return false;
  }

  private static boolean is_over_sure_word(LanguageTracker.Word word,
      List<LanguageTracker.Word> armenian, Set<String> known)
  {
    for (LanguageTracker.Word other : armenian)
      if (overlap(word, other) && (!is_doubtful(other) || known.contains(bare(other.text))))
        return true;
    return false;
  }

  /** Armenian script only: English words in Latin letters are right as they are. */
  private static boolean is_doubtful(LanguageTracker.Word word)
  {
    if (word.sure > DOUBT)
      return false;
    for (int i = 0; i < word.text.length(); i++)
      if (word.text.charAt(i) >= '\u0531' && word.text.charAt(i) <= '\u0587')
        return true;
    return false;
  }

  /** Whether the two share at least half of the shorter one. */
  private static boolean overlap(LanguageTracker.Word a, LanguageTracker.Word b)
  {
    float a_end = Math.max(a.end, a.start + SHORTEST_WORD_S);
    float b_end = Math.max(b.end, b.start + SHORTEST_WORD_S);
    float shared = Math.min(a_end, b_end) - Math.max(a.start, b.start);
    return shared >= 0.5f * Math.min(a_end - a.start, b_end - b.start);
  }

  private static String without_ending(String text)
  {
    int end = text.length();
    while (end > 0 && !Character.isLetterOrDigit(text.charAt(end - 1)))
      end--;
    return text.substring(0, end);
  }

  private static String bare(String text)
  {
    StringBuilder out = new StringBuilder();
    for (char c : text.toLowerCase(Locale.ROOT).replace('ё', 'е').replace("եւ", "և").toCharArray())
      if (Character.isLetterOrDigit(c))
        out.append(c);
    return out.toString();
  }
}
