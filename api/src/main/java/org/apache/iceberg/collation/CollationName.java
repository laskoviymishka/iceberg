/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.iceberg.collation;

import java.io.Serializable;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.iceberg.relocated.com.google.common.base.Preconditions;

/**
 * A collation name from the table spec, for example {@code icu.en_US-ci} or {@code utf8-rtrim}.
 *
 * <p>Names are strict: modifier order, modifier case and locale case are fixed and defaults have no
 * modifier, so each collation has exactly one name and {@link #toString()} returns the input.
 */
public final class CollationName implements Serializable {

  public enum Provider {
    ICU("icu"),
    UTF8("utf8");

    private final String id;

    Provider(String id) {
      this.id = id;
    }

    public String id() {
      return id;
    }
  }

  /** Space trimming applied to values before comparison. Only U+0020 is trimmed. */
  public enum Trim {
    NONE(null),
    LTRIM("ltrim"),
    RTRIM("rtrim"),
    TRIM("trim");

    private final String modifier;

    Trim(String modifier) {
      this.modifier = modifier;
    }

    public String modifier() {
      return modifier;
    }

    public String apply(String value) {
      if (value == null || this == NONE) {
        return value;
      }

      int start = 0;
      int end = value.length();
      if (this != RTRIM) {
        while (start < end && value.charAt(start) == ' ') {
          start += 1;
        }
      }

      if (this != LTRIM) {
        while (end > start && value.charAt(end - 1) == ' ') {
          end -= 1;
        }
      }

      return value.substring(start, end);
    }
  }

  private static final String TRIM_MOD = "(?:-(ltrim|rtrim|trim))?";
  private static final Pattern ICU =
      Pattern.compile(
          "icu\\.([a-z]{2,3})(?:_([A-Z][a-z]{3}))?(?:_([A-Z]{2}))?(-ci)?(-ai)?" + TRIM_MOD);

  /** The language of the root collation; it takes no script or region. */
  public static final String ROOT_LANGUAGE = "und";

  private static final Pattern UTF8 = Pattern.compile("utf8" + TRIM_MOD);

  private final Provider provider;
  private final String language;
  private final String script;
  private final String region;
  private final boolean caseInsensitive;
  private final boolean accentInsensitive;
  private final Trim trim;
  private final String name;

  private CollationName(
      Provider provider,
      String language,
      String script,
      String region,
      boolean caseInsensitive,
      boolean accentInsensitive,
      Trim trim) {
    this.provider = provider;
    this.language = language;
    this.script = script;
    this.region = region;
    this.caseInsensitive = caseInsensitive;
    this.accentInsensitive = accentInsensitive;
    this.trim = trim;
    this.name = format();
  }

  /**
   * Parses a collation name.
   *
   * @throws IllegalArgumentException if the name is not a valid, canonical collation name
   */
  public static CollationName parse(String name) {
    Preconditions.checkArgument(name != null, "Invalid collation name: null");

    Matcher icu = ICU.matcher(name);
    if (icu.matches()
        && !(ROOT_LANGUAGE.equals(icu.group(1))
            && (icu.group(2) != null || icu.group(3) != null))) {
      return new CollationName(
          Provider.ICU,
          icu.group(1),
          icu.group(2),
          icu.group(3),
          icu.group(4) != null,
          icu.group(5) != null,
          trim(icu.group(6)));
    }

    Matcher utf8 = UTF8.matcher(name);
    if (utf8.matches()) {
      return new CollationName(Provider.UTF8, null, null, null, false, false, trim(utf8.group(1)));
    }

    throw new IllegalArgumentException(
        String.format(
            Locale.ROOT,
            "Invalid collation name: %s (expected"
                + " icu.<language>[_<Script>][_<REGION>][-ci][-ai][-ltrim|-rtrim|-trim] or"
                + " utf8[-ltrim|-rtrim|-trim])",
            name));
  }

  /** Returns the parsed name, or null if {@code name} is null. */
  public static CollationName parseNullable(String name) {
    return name != null ? parse(name) : null;
  }

  public static CollationName icu(
      String language,
      String region,
      boolean caseInsensitive,
      boolean accentInsensitive,
      Trim trim) {
    return icu(language, null, region, caseInsensitive, accentInsensitive, trim);
  }

  public static CollationName icu(
      String language,
      String script,
      String region,
      boolean caseInsensitive,
      boolean accentInsensitive,
      Trim trim) {
    return parse(
        new CollationName(
                Provider.ICU, language, script, region, caseInsensitive, accentInsensitive, trim)
            .toString());
  }

  public static CollationName utf8(Trim trim) {
    return new CollationName(Provider.UTF8, null, null, null, false, false, trim);
  }

  private static Trim trim(String modifier) {
    if (modifier == null) {
      return Trim.NONE;
    }

    switch (modifier) {
      case "ltrim":
        return Trim.LTRIM;
      case "rtrim":
        return Trim.RTRIM;
      default:
        return Trim.TRIM;
    }
  }

  private String format() {
    StringBuilder sb = new StringBuilder(provider.id());
    if (provider == Provider.ICU) {
      sb.append('.').append(language);
      if (script != null) {
        sb.append('_').append(script);
      }

      if (region != null) {
        sb.append('_').append(region);
      }

      if (caseInsensitive) {
        sb.append("-ci");
      }

      if (accentInsensitive) {
        sb.append("-ai");
      }
    }

    if (trim != Trim.NONE) {
      sb.append('-').append(trim.modifier());
    }

    return sb.toString();
  }

  public Provider provider() {
    return provider;
  }

  /** ISO 639 language code for {@code icu} collations, null for {@code utf8}. */
  public String language() {
    return language;
  }

  /** ISO 15924 script code, for example {@code Latn}, or null. */
  public String script() {
    return script;
  }

  /** ISO 3166-1 alpha-2 region code, or null. */
  public String region() {
    return region;
  }

  /** Whether this is the root collation, {@code icu.und}. */
  public boolean isRoot() {
    return ROOT_LANGUAGE.equals(language);
  }

  /** The ICU locale ID, for example {@code en_US} or {@code sr_Latn_RS}, or null for utf8. */
  public String locale() {
    if (language == null) {
      return null;
    }

    StringBuilder locale = new StringBuilder(language);
    if (script != null) {
      locale.append('_').append(script);
    }

    if (region != null) {
      locale.append('_').append(region);
    }

    return locale.toString();
  }

  public boolean caseInsensitive() {
    return caseInsensitive;
  }

  public boolean accentInsensitive() {
    return accentInsensitive;
  }

  public Trim trim() {
    return trim;
  }

  /** Whether values compare in UTF-8 byte order, the same as having no collation. */
  public boolean isByteOrder() {
    return provider == Provider.UTF8 && trim == Trim.NONE;
  }

  /** Whether collation order can change between versions of the provider's data. */
  public boolean isVersioned() {
    return provider == Provider.ICU;
  }

  /**
   * Whether readers need {@code collation-value} bounds to prune; byte-order bounds already prune
   * byte-order collations.
   */
  public boolean needsCollationBounds() {
    return !isByteOrder();
  }

  @Override
  public String toString() {
    return name;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    } else if (!(other instanceof CollationName)) {
      return false;
    }

    return name.equals(((CollationName) other).name);
  }

  @Override
  public int hashCode() {
    return name.hashCode();
  }
}
