package zemberek.core.enums;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * This is a convenience class for enums that also are represented with strings. This classes can be
 * useful for loading enum values from textual data.
 */
public class StringEnumMap<T extends StringEnum> {

  private final Map<String, T> map;
  private final Class<T> clazz;
  private boolean ignoreCase;

  private StringEnumMap(Class<T> clazz) {
    this(clazz, true);
  }

  private StringEnumMap(Class<T> clazz, boolean ignoreCase) {
    this.clazz = clazz;
    final Map<String, T> mapBuilder = new LinkedHashMap<>();
    for (T senum : clazz.getEnumConstants()) {
      mapBuilder.put(senum.getStringForm(), senum);
      if (ignoreCase) {
        String lowerCase = senum.getStringForm().toLowerCase(Locale.ENGLISH);
        if (!lowerCase.equals(senum.getStringForm())) {
          mapBuilder.put(lowerCase, senum);
        }
      }
    }
    this.map = Collections.unmodifiableMap(mapBuilder);
    this.ignoreCase = ignoreCase;
  }

  public static <T extends StringEnum> StringEnumMap<T> get(Class<T> clazz) {
    return new StringEnumMap<>(clazz);
  }

  public T getEnum(String s) {
    if (s == null || s.isEmpty()) {
      throw new IllegalArgumentException("Input String must have content.");
    }
    T res = map.get(s);
    if (res == null) {
      throw new IllegalArgumentException(
          "Cannot find a representation of :" + s + " for enum class:" + clazz.getName());
    }
    return res;
  }

  public Set<String> getKeysSet() {
    return map.keySet();
  }

  public Collection<T> getEnums(Collection<String> strings) {
    if (strings == null || strings.isEmpty()) {
      return Collections.emptyList();
    } else {
      return strings.stream().map(this::getEnum).collect(Collectors.toList());
    }
  }

  public boolean enumExists(String s) {
    return ignoreCase ? map.containsKey(s) || map.containsKey(s.toLowerCase(Locale.ENGLISH))
        : map.containsKey(s);
  }
}
