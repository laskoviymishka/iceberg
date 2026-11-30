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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.iceberg.relocated.com.google.common.collect.Lists;
import org.junit.jupiter.api.Test;

public class TestIcuCollationProvider {
  private static int cmp(String collation, String left, String right) {
    return Integer.signum(
        Collations.comparator(CollationName.parse(collation)).compare(left, right));
  }

  @Test
  public void testRegistryLoadsIcu() {
    assertThat(Collations.isSupported(CollationName.parse("icu.en_US-ci"))).isTrue();
    assertThat(Collations.isSupported(CollationName.parse("utf8-rtrim"))).isTrue();
    assertThat(Collations.isSupported(CollationName.parse("icu.zz"))).isFalse();
    assertThatThrownBy(() -> Collations.comparator(CollationName.parse("icu.zz")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Unsupported collation: icu.zz");
  }

  @Test
  public void testStrengthTable() {
    // none: tertiary, so case and accents are significant
    assertThat(cmp("icu.en", "a", "A")).isNotZero();
    assertThat(cmp("icu.en", "a", "á")).isNotZero();
    // ci: secondary, case-insensitive, accent-sensitive
    assertThat(cmp("icu.en-ci", "a", "A")).isZero();
    assertThat(cmp("icu.en-ci", "a", "á")).isNotZero();
    // ai: primary with case level, accent-insensitive, case-sensitive
    assertThat(cmp("icu.en-ai", "a", "á")).isZero();
    assertThat(cmp("icu.en-ai", "a", "A")).isNotZero();
    // ci-ai: primary
    assertThat(cmp("icu.en-ci-ai", "a", "Á")).isZero();
  }

  @Test
  public void testCaseInsensitiveIsNotByteOrder() {
    // the motivating example: byte order puts 'B' before 'a'
    assertThat(cmp("utf8", "a", "B")).isPositive();
    assertThat(cmp("icu.en-ci", "a", "B")).isNegative();
  }

  @Test
  public void testLocaleOrder() {
    // German sorts ä with a; Swedish sorts it after z
    assertThat(cmp("icu.de", "ä", "z")).isNegative();
    assertThat(cmp("icu.sv", "ä", "z")).isPositive();
  }

  @Test
  public void testAccentInsensitiveNeedsLocale() {
    // the spec's example: l and ł are equal under icu.en-ai but not under icu.pl-ai
    assertThat(cmp("icu.und-ai", "l", "ł")).isZero();
    assertThat(cmp("icu.en-ai", "l", "ł")).isZero();
    assertThat(cmp("icu.pl-ai", "l", "ł")).isNotZero();
  }

  @Test
  public void testSharpS() {
    // ß and ss differ at the secondary level, so only accent-insensitive collations equate them
    assertThat(cmp("icu.de-ci", "Straße", "STRASSE")).isNotZero();
    assertThat(cmp("icu.de-ci-ai", "Straße", "STRASSE")).isZero();
  }

  @Test
  public void testRootAndScripts() {
    // und is the root collation; English has no tailoring, so it orders the same
    assertThat(Collations.isSupported(CollationName.parse("icu.und-ci"))).isTrue();
    assertThat(Collations.version(CollationName.parse("icu.und")))
        .isEqualTo(Collations.version(CollationName.parse("icu.en")));
    assertThat(cmp("icu.und", "a", "B")).isNegative();
    // Serbian puts Cyrillic first by default and Latin first in sr_Latn
    assertThat(cmp("icu.sr", "а", "a")).isNegative();
    assertThat(cmp("icu.sr_Latn", "а", "a")).isPositive();
  }

  @Test
  public void testTrim() {
    assertThat(cmp("icu.en", "a ", "a")).isNotZero();
    assertThat(cmp("icu.en-rtrim", "a  ", "a")).isZero();
    assertThat(cmp("icu.en-rtrim", " a", "a")).isNotZero();
    assertThat(cmp("icu.en-ltrim", " a", "a")).isZero();
    assertThat(cmp("icu.en-ci-trim", " A ", "a")).isZero();
    // only U+0020 is trimmed
    assertThat(cmp("icu.en-trim", "a\t", "a")).isNotZero();
    assertThat(cmp("utf8-rtrim", "a  ", "a")).isZero();
    assertThat(cmp("utf8", "a ", "a")).isPositive();
  }

  @Test
  public void testVersions() {
    String version = Collations.version(CollationName.parse("icu.en_US-ci"));
    assertThat(version).matches("\\d+\\.\\d+\\.\\d+\\.\\d+");
    // modifiers are collator settings, not different data: same version for the locale's tailoring
    assertThat(Collations.version(CollationName.parse("icu.en_US"))).isEqualTo(version);
    assertThat(Collations.version(CollationName.parse("utf8-rtrim"))).isNull();
  }

  @Test
  public void testConcurrentUse() throws Exception {
    Comparator<CharSequence> comparator =
        Collations.comparator(CollationName.parse("icu.de_DE-ci"));
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Future<Boolean>> results = Lists.newArrayList();
      for (int i = 0; i < 64; i += 1) {
        results.add(
            pool.submit(
                () -> {
                  for (int j = 0; j < 1000; j += 1) {
                    if (comparator.compare("Strasse", "STRASSE") != 0
                        || comparator.compare("Äpfel", "Zebra") >= 0) {
                      return false;
                    }
                  }

                  return true;
                }));
      }

      for (Future<Boolean> result : results) {
        assertThat(result.get()).isTrue();
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
