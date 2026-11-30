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

import org.apache.iceberg.collation.CollationName.Provider;
import org.apache.iceberg.collation.CollationName.Trim;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class TestCollationName {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "icu.en",
        "icu.en_US",
        "icu.de_DE",
        "icu.fil",
        "icu.en_US-ci",
        "icu.en_US-ai",
        "icu.en_US-ci-ai",
        "icu.en_US-ci-ai-rtrim",
        "icu.pl-ai-ltrim",
        "icu.en-trim",
        "icu.und",
        "icu.und-ci-ai",
        "icu.sr_Latn",
        "icu.sr_Latn_RS-ci",
        "utf8",
        "utf8-rtrim",
        "utf8-ltrim",
        "utf8-trim"
      })
  public void testValidNamesRoundTrip(String name) {
    assertThat(CollationName.parse(name).toString()).isEqualTo(name);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "icu.EN", // locale case is fixed
        "icu.en_us",
        "icu.en-cs", // defaults have no modifier
        "icu.en-as",
        "icu.en-ai-ci", // modifier order is fixed
        "icu.en-CI",
        "icu.en-rtrim-ci",
        "icu", // icu needs a locale
        "icu.",
        "icu.english",
        "icu.en_USA", // ISO3 regions are not part of the grammar
        "icu.sr_latn", // script case is fixed
        "icu.sr_LATN",
        "icu.sr_RS_Latn", // script before region
        "icu.und_US", // the root collation takes no script or region
        "icu.und_Latn",
        "icu.und_",
        "utf8-ci", // utf8 only takes a trim modifier
        "UTF8",
        "utf8.en",
        "spark.UTF8_LCASE", // unknown provider
        "UNICODE_CI",
        ""
      })
  public void testInvalidNames(String name) {
    assertThatThrownBy(() -> CollationName.parse(name))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Invalid collation name");
  }

  @Test
  public void testComponents() {
    CollationName name = CollationName.parse("icu.en_US-ci-rtrim");
    assertThat(name.provider()).isEqualTo(Provider.ICU);
    assertThat(name.language()).isEqualTo("en");
    assertThat(name.region()).isEqualTo("US");
    assertThat(name.locale()).isEqualTo("en_US");
    assertThat(name.caseInsensitive()).isTrue();
    assertThat(name.accentInsensitive()).isFalse();
    assertThat(name.trim()).isEqualTo(Trim.RTRIM);
    assertThat(name.isVersioned()).isTrue();
    assertThat(name.needsCollationBounds()).isTrue();
  }

  @Test
  public void testScriptAndRoot() {
    CollationName serbian = CollationName.parse("icu.sr_Latn_RS-ci");
    assertThat(serbian.script()).isEqualTo("Latn");
    assertThat(serbian.region()).isEqualTo("RS");
    assertThat(serbian.locale()).isEqualTo("sr_Latn_RS");
    assertThat(CollationName.parse("icu.und").isRoot()).isTrue();
    assertThat(CollationName.parse("icu.en").isRoot()).isFalse();
  }

  @Test
  public void testUtf8() {
    assertThat(CollationName.parse("utf8").isByteOrder()).isTrue();
    assertThat(CollationName.parse("utf8").needsCollationBounds()).isFalse();
    assertThat(CollationName.parse("utf8").isVersioned()).isFalse();
    // trimming changes the order, so trimmed utf8 needs collation bounds but has no version
    assertThat(CollationName.parse("utf8-rtrim").isByteOrder()).isFalse();
    assertThat(CollationName.parse("utf8-rtrim").needsCollationBounds()).isTrue();
    assertThat(CollationName.parse("utf8-rtrim").isVersioned()).isFalse();
  }

  @Test
  public void testFactories() {
    assertThat(CollationName.icu("de", "DE", true, true, Trim.NONE))
        .isEqualTo(CollationName.parse("icu.de_DE-ci-ai"));
    assertThat(CollationName.icu("en", null, false, false, Trim.TRIM))
        .isEqualTo(CollationName.parse("icu.en-trim"));
    assertThat(CollationName.utf8(Trim.LTRIM)).isEqualTo(CollationName.parse("utf8-ltrim"));
    assertThatThrownBy(() -> CollationName.icu("EN", null, false, false, Trim.NONE))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Invalid collation name: icu.EN");
  }

  @Test
  public void testTrimOnlySpaces() {
    assertThat(Trim.RTRIM.apply("  a b  ")).isEqualTo("  a b");
    assertThat(Trim.LTRIM.apply("  a b  ")).isEqualTo("a b  ");
    assertThat(Trim.TRIM.apply("  a b  ")).isEqualTo("a b");
    assertThat(Trim.TRIM.apply("\ta\t")).isEqualTo("\ta\t");
    assertThat(Trim.TRIM.apply("   ")).isEmpty();
    assertThat(Trim.NONE.apply(" a ")).isEqualTo(" a ");
  }
}
