/*
 * Copyright (c) 2026 Weasis Team and other contributors.
 *
 * This program and the accompanying materials are made available under the terms of the Eclipse
 * Public License 2.0 which is available at https://www.eclipse.org/legal/epl-2.0, or the Apache
 * License, Version 2.0 which is available at https://www.apache.org/licenses/LICENSE-2.0.
 *
 * SPDX-License-Identifier: EPL-2.0 OR Apache-2.0
 */
// Single-file copy of tests/src/test/java/org/weasis/tests/i18n/TranslationChecks.java and
// MessageSource.java of the Weasis repository (branch master), kept in step by hand. The unnamed package
// lets "java src/check/TranslationChecks.java <dir>..." run it on any JDK of the build (11 or later).
// Specific to weasis-i18n: the ISO-8859-1 fallback of MessageSource.read, the --drop mode and
// the apostrophes it doubles.

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The rules a translated {@code messages_<lang>.properties} must satisfy against its English
 * source, and the rules the source itself must satisfy. Pure JDK, so that the same class runs in
 * the Weasis build (on the sources) and in the weasis-i18n build (on the downloaded translations):
 * {@code java TranslationChecks.java <dir>...} checks every {@code messages*.properties} found
 * under the directories and exits with 1 on a finding.
 *
 * <p>{@code java TranslationChecks.java --drop <dir>...} removes instead, from every translation
 * found under the directories, the keys that break a rule checkable without the English source
 * (pattern, {@code printf}), so that Weasis falls back to English for them rather than
 * showing a broken string; it lists what it removed and exits with 0. The weasis-i18n modules run it
 * before packaging, because the translations of the {@code weasis} Transifex project still follow
 * the 4.x sources ({@code %s} where 5.0 has {@code {0}}). Before that it doubles the lone apostrophes
 * of the values with arguments: Transifex accepts {@code l'image {0}} without a word, and French or
 * Italian translators cannot know that {@code MessageFormat} wants {@code l''image {0}}.
 *
 * <ul>
 *   <li>a value with a {@code {} is a valid {@link MessageFormat} pattern, and a lone apostrophe
 *       in it fails (it swallows the next quoted section: {@code l'image} must be {@code
 *       l''image});
 *   <li>no {@code printf} placeholder ({@code %s}, {@code %d}) is left;
 *   <li>a translation uses the same arguments as its source, no more, no less, each with the same
 *       format ({@code {0,number,0.0}} is not {@code {0}});
 *   <li>a translation longer than the {@code # max:N} limit of its key fails (the arguments are
 *       not counted, as on Transifex);
 *   <li>a key present in a translation but not in the source is reported (a missing key is fine,
 *       the bundle falls back to English).
 * </ul>
 */
public final class TranslationChecks {

  private static final Pattern PRINTF =
      Pattern.compile("%(?:\\d+\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?[sdfn]");
  private static final Pattern LONE_APOSTROPHE = Pattern.compile("(?<!')'(?!')");
  private static final Pattern TRANSLATION = Pattern.compile("messages_([A-Za-z0-9_.]+)\\.properties");

  private TranslationChecks() {}

  /** A finding: the file, the key, the rule broken. */
  public record Finding(Path file, String key, String message) {
    @Override
    public String toString() {
      return file.getFileName() + " " + key + ": " + message;
    }
  }

  /** The findings on a source file alone. */
  public static List<Finding> checkSource(MessageSource source) {
    List<Finding> findings = new ArrayList<>();
    for (MessageSource.Entry e : source.entries().values()) {
      checkPattern(source.path(), e.key(), e.value(), findings);
      e.max()
          .ifPresent(
              max -> {
                if (e.length() > max) {
                  findings.add(
                      new Finding(
                          source.path(),
                          e.key(),
                          "the English text is longer than its own limit max:" + max));
                }
              });
    }
    return findings;
  }

  /** The findings on a translation against its source. */
  public static List<Finding> checkTranslation(MessageSource source, MessageSource translation) {
    List<Finding> findings = new ArrayList<>();
    for (MessageSource.Entry t : translation.entries().values()) {
      MessageSource.Entry s = source.get(t.key());
      if (s == null) {
        findings.add(
            new Finding(translation.path(), t.key(), "key absent from the English source"));
        continue;
      }
      checkPattern(translation.path(), t.key(), t.value(), findings);
      Set<String> expected = new HashSet<>(s.arguments());
      Set<String> found = new HashSet<>(t.arguments());
      if (!expected.equals(found)) {
        findings.add(
            new Finding(
                translation.path(),
                t.key(),
                "arguments " + found + " differ from the source " + expected));
      } else if (!s.formats().equals(t.formats())) {
        findings.add(
            new Finding(
                translation.path(),
                t.key(),
                "formats " + t.formats() + " differ from the source " + s.formats()));
      }
      s.max()
          .ifPresent(
              max -> {
                if (t.length() > max) {
                  findings.add(
                      new Finding(
                          translation.path(),
                          t.key(),
                          t.length() + " characters, the slot allows max:" + max));
                }
              });
    }
    return findings;
  }

  private static void checkPattern(Path file, String key, String value, List<Finding> findings) {
    Matcher printf = PRINTF.matcher(value);
    if (printf.find()) {
      findings.add(
          new Finding(
              file, key, "printf placeholder " + printf.group() + ": use {0} and Messages.format"));
    }
    if (value.indexOf('{') < 0) {
      return;
    }
    if (LONE_APOSTROPHE.matcher(value).find()) {
      findings.add(
          new Finding(file, key, "lone apostrophe in a MessageFormat pattern: write '' for '"));
    }
    try {
      new MessageFormat(value, Locale.ROOT);
    } catch (IllegalArgumentException e) {
      findings.add(new Finding(file, key, "invalid MessageFormat pattern: " + e.getMessage()));
    }
  }

  /**
   * Checks every {@code messages.properties} under the directories with its sibling translations.
   */
  public static List<Finding> checkDirectories(List<Path> dirs) throws IOException {
    List<Finding> findings = new ArrayList<>();
    for (Path dir : dirs) {
      if (!Files.isDirectory(dir)) {
        continue;
      }
      Set<Path> folders = new HashSet<>();
      try (Stream<Path> files = Files.walk(dir)) {
        files
            .filter(p -> p.getFileName().toString().startsWith("messages"))
            .filter(p -> p.getFileName().toString().endsWith(".properties"))
            .forEach(p -> folders.add(p.getParent()));
      }
      for (Path folder : folders.stream().sorted().toList()) {
        Path source = folder.resolve("messages.properties");
        MessageSource english = Files.exists(source) ? MessageSource.read(source) : null;
        if (english != null) {
          findings.addAll(checkSource(english));
        }
        try (Stream<Path> siblings = Files.list(folder)) {
          for (Path t :
              siblings
                  .filter(p -> TRANSLATION.matcher(p.getFileName().toString()).matches())
                  .sorted()
                  .toList()) {
            MessageSource translation = MessageSource.read(t);
            // Without the English source (the weasis-i18n build only holds the translations), the
            // patterns are still checked; the arguments and the limits need the source.
            findings.addAll(
                english == null
                    ? checkSource(translation)
                    : checkTranslation(english, translation));
          }
        }
      }
    }
    return findings;
  }

  /**
   * Doubles the lone apostrophes of the values that carry arguments, in every translation under the
   * directories, rewriting the file in its own encoding.
   *
   * @return the keys repaired, as findings
   */
  public static List<Finding> doubleApostrophes(List<Path> dirs) throws IOException {
    List<Finding> repaired = new ArrayList<>();
    for (Path t : translations(dirs)) {
      Set<String> keys = new HashSet<>();
      for (MessageSource.Entry e : MessageSource.read(t).entries().values()) {
        if (e.hasArguments() && LONE_APOSTROPHE.matcher(e.value()).find()) {
          keys.add(e.key());
          repaired.add(new Finding(t, e.key(), "apostrophe doubled"));
        }
      }
      if (!keys.isEmpty()) {
        Charset charset = MessageSource.charsetOf(t);
        List<String> lines =
            MessageSource.rewrite(
                Files.readAllLines(t, charset),
                keys,
                line -> LONE_APOSTROPHE.matcher(line).replaceAll("''"));
        Files.write(t, lines, charset);
      }
    }
    return repaired;
  }

  /** The translations found under the directories. */
  private static List<Path> translations(List<Path> dirs) throws IOException {
    List<Path> found = new ArrayList<>();
    for (Path dir : dirs) {
      if (Files.isDirectory(dir)) {
        try (Stream<Path> files = Files.walk(dir)) {
          files
              .filter(p -> TRANSLATION.matcher(p.getFileName().toString()).matches())
              .sorted()
              .forEach(found::add);
        }
      }
    }
    return found;
  }

  /**
   * Removes from every translation under the directories the keys with a finding of {@link
   * #checkSource}, rewriting the file in its own encoding.
   *
   * @return the findings whose keys were removed
   */
  public static List<Finding> dropInvalid(List<Path> dirs) throws IOException {
    List<Finding> dropped = new ArrayList<>();
    for (Path t : translations(dirs)) {
      List<Finding> findings = checkSource(MessageSource.read(t));
      if (findings.isEmpty()) {
        continue;
      }
      Set<String> keys = new HashSet<>();
      findings.forEach(f -> keys.add(f.key()));
      Charset charset = MessageSource.charsetOf(t);
      Files.write(
          t, MessageSource.rewrite(Files.readAllLines(t, charset), keys, line -> null), charset);
      dropped.addAll(findings);
    }
    return dropped;
  }

  public static void main(String[] args) throws IOException {
    if (args.length > 0 && "--drop".equals(args[0])) {
      List<Path> dirs = Stream.of(args).skip(1).map(Path::of).toList();
      List<Finding> repaired = doubleApostrophes(dirs);
      repaired.forEach(
          f -> System.out.println("repaired " + f.file() + " " + f.key() + ": " + f.message()));
      List<Finding> dropped = dropInvalid(dirs);
      dropped.forEach(
          f -> System.out.println("dropped " + f.file() + " " + f.key() + ": " + f.message()));
      System.out.println(
          repaired.size()
              + " translation(s) repaired, "
              + dropped.size()
              + " dropped (English shown instead)");
      return;
    }
    List<Path> dirs =
        args.length == 0 ? List.of(Path.of(".")) : Stream.of(args).map(Path::of).toList();
    List<Finding> findings = checkDirectories(dirs);
    findings.forEach(f -> System.out.println(f.file() + " " + f.key() + ": " + f.message()));
    System.out.println(findings.size() + " finding(s)");
    if (!findings.isEmpty()) {
      System.exit(1);
    }
  }

  /**
   * A {@code messages*.properties} file read line by line, keeping what {@link java.util.Properties}
   * drops: the order of the keys, the comment lines above each key (the developer note shown by
   * Transifex) and the {@code # max:N} marker of a slot with a character limit.
   */
  public static final class MessageSource {

    /** One key of the file with its value, note and limit. */
    public record Entry(String key, String value, List<String> note, OptionalInt max, int line) {
      /** True when the value carries a {@code {n}} argument of {@code MessageFormat}. */
      public boolean hasArguments() {
        return ARGUMENT.matcher(value).find();
      }

      /** The argument indexes of the value, as text ({@code 0}, {@code 1}...), in order of use. */
      public List<String> arguments() {
        List<String> list = new ArrayList<>();
        Matcher m = ARGUMENT.matcher(value);
        while (m.find()) {
          list.add(m.group(1));
        }
        return list;
      }

      /** The arguments with their format, without spaces ({@code {0}}, {@code {1,number,0.0}}). */
      public Set<String> formats() {
        Set<String> set = new TreeSet<>();
        Matcher m = ARGUMENT.matcher(value);
        while (m.find()) {
          set.add(m.group().replaceAll("\\s", ""));
        }
        return set;
      }

      /** The characters of the value that count against a limit: the arguments do not. */
      public int length() {
        return ARGUMENT.matcher(value).replaceAll("").length();
      }
    }

    private static final Pattern ARGUMENT = Pattern.compile("\\{(\\d+)(?:,[^{}]*)?}");
    private static final Pattern MAX = Pattern.compile("^#\\s*max:(\\d+)\\b");
    private static final Pattern KEY = Pattern.compile("^([^=:\\s#!]+)\\s*[=:]\\s*(.*)$");

    private final Path path;
    private final Map<String, Entry> entries;

    private MessageSource(Path path, Map<String, Entry> entries) {
      this.path = path;
      this.entries = entries;
    }

    /**
     * Reads the file as {@link java.util.PropertyResourceBundle} does: UTF-8, or ISO-8859-1 when the
     * file is not valid UTF-8 (Transifex delivers Java properties in ISO-8859-1 with {@code \\uXXXX}
     * escapes).
     */
    public static MessageSource read(Path path) throws IOException {
      return parse(path, Files.readAllLines(path, charsetOf(path)));
    }

    /** UTF-8 when the file decodes as UTF-8, ISO-8859-1 otherwise. */
    static Charset charsetOf(Path path) throws IOException {
      try {
        Files.readAllLines(path, StandardCharsets.UTF_8);
        return StandardCharsets.UTF_8;
      } catch (CharacterCodingException e) {
        return StandardCharsets.ISO_8859_1;
      }
    }

    /**
     * The lines of a properties file with those of the keys, continuation lines included, changed;
     * a line changed to null is removed.
     */
    static List<String> rewrite(
        List<String> lines, Set<String> keys, UnaryOperator<String> change) {
      List<String> out = new ArrayList<>(lines.size());
      for (int i = 0; i < lines.size(); i++) {
        String line = lines.get(i);
        String trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
          out.add(line);
          continue;
        }
        int end = i;
        while (lines.get(end).endsWith("\\") && end + 1 < lines.size()) {
          end++;
        }
        Matcher m = KEY.matcher(trimmed);
        boolean concerned = m.matches() && keys.contains(m.group(1));
        for (int j = i; j <= end; j++) {
          String changed = concerned ? change.apply(lines.get(j)) : lines.get(j);
          if (changed != null) {
            out.add(changed);
          }
        }
        i = end;
      }
      return out;
    }

    /**
     * Parses the lines of a properties file; continuation lines ({@code \} at the end) are joined.
     */
    public static MessageSource parse(Path path, List<String> lines) {
      Map<String, Entry> entries = new LinkedHashMap<>();
      List<String> note = new ArrayList<>();
      OptionalInt max = OptionalInt.empty();
      for (int i = 0; i < lines.size(); i++) {
        String line = lines.get(i);
        String trimmed = line.strip();
        if (trimmed.isEmpty()) {
          note.clear();
          max = OptionalInt.empty();
          continue;
        }
        if (trimmed.startsWith("#") || trimmed.startsWith("!")) {
          Matcher mm = MAX.matcher(trimmed);
          if (mm.find()) {
            max = OptionalInt.of(Integer.parseInt(mm.group(1)));
          }
          note.add(trimmed.substring(1).strip());
          continue;
        }
        int start = i;
        StringBuilder joined = new StringBuilder(line);
        while (joined.toString().endsWith("\\") && i + 1 < lines.size()) {
          joined.setLength(joined.length() - 1);
          joined.append(lines.get(++i).stripLeading());
        }
        Matcher m = KEY.matcher(joined);
        if (m.matches()) {
          entries.put(
              m.group(1),
              new Entry(m.group(1), unescape(m.group(2)), List.copyOf(note), max, start + 1));
        }
        note.clear();
        max = OptionalInt.empty();
      }
      return new MessageSource(path, entries);
    }

    /** The {@code \\uXXXX} and {@code \\n} escapes of a properties value resolved. */
    static String unescape(String raw) {
      StringBuilder out = new StringBuilder(raw.length());
      for (int i = 0; i < raw.length(); i++) {
        char c = raw.charAt(i);
        if (c != '\\' || i + 1 >= raw.length()) {
          out.append(c);
          continue;
        }
        char n = raw.charAt(++i);
        switch (n) {
          case 'u' -> {
            if (i + 4 < raw.length()) {
              out.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
              i += 4;
            }
          }
          case 'n' -> out.append('\n');
          case 't' -> out.append('\t');
          case 'r' -> out.append('\r');
          default -> out.append(n);
        }
      }
      return out.toString();
    }

    public Path path() {
      return path;
    }

    public Map<String, Entry> entries() {
      return entries;
    }

    public Entry get(String key) {
      return entries.get(key);
    }
  }
}
