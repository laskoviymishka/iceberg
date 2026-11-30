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

import org.junit.jupiter.api.Test;

public class TestCodePoints {
  @Test
  public void testMinMax() {
    assertThat(CodePoints.min("Apple")).isEqualTo((int) 'A');
    assertThat(CodePoints.max("Apple")).isEqualTo((int) 'p');
    assertThat(CodePoints.min("Äpfel")).isEqualTo((int) 'e');
    assertThat(CodePoints.max("Äpfel")).isEqualTo(0xC4);
  }

  @Test
  public void testNullAndEmpty() {
    assertThat(CodePoints.min(null)).isNull();
    assertThat(CodePoints.max(null)).isNull();
    assertThat(CodePoints.min("")).isNull();
    assertThat(CodePoints.max("")).isNull();
  }

  @Test
  public void testSupplementaryCharactersAreScalarValues() {
    // U+1F600 is stored as the UTF-16 surrogates U+D83D U+DE00 in Java strings
    String emoji = "a😀";
    assertThat(CodePoints.max(emoji)).isEqualTo(0x1F600);
    // a BMP character above the surrogate range must still sort below U+10000
    assertThat(CodePoints.max("�" + emoji)).isEqualTo(0x1F600);
    assertThat(CodePoints.min("😀�")).isEqualTo(0xFFFD);
  }

  @Test
  public void testDefaultReusePolicy() {
    CollationName name = CollationName.parse("icu.en-ci");
    CollationBoundsReusePolicy policy = CollationBoundsReusePolicy.asciiOnly();
    assertThat(policy.canUse(name, "v1", "v1", null, null)).isTrue();
    assertThat(policy.canUse(name, "v1", "v2", 65, 122)).isTrue();
    assertThat(policy.canUse(name, "v1", "v2", 65, 0x7F)).isTrue();
    assertThat(policy.canUse(name, "v1", "v2", 65, 0xC4)).isFalse();
    assertThat(policy.canUse(name, "v1", "v2", null, null)).isFalse();
    assertThat(CollationBoundsReusePolicy.sameVersionOnly().canUse(name, "v1", "v2", 65, 122))
        .isFalse();
  }
}
