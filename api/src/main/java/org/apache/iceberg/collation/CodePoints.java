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

/**
 * The {@code min_code_point} and {@code max_code_point} functions: the smallest and largest Unicode
 * scalar value in a string. Supplementary characters count as one code point above U+FFFF, not as
 * two UTF-16 code units.
 */
public class CodePoints {
  private CodePoints() {}

  /** Returns the smallest code point in {@code value}, or null for a null or empty value. */
  public static Integer min(CharSequence value) {
    if (value == null || value.length() == 0) {
      return null;
    }

    int min = Integer.MAX_VALUE;
    for (int i = 0; i < value.length(); ) {
      int codePoint = Character.codePointAt(value, i);
      min = Math.min(min, codePoint);
      i += Character.charCount(codePoint);
    }

    return min;
  }

  /** Returns the largest code point in {@code value}, or null for a null or empty value. */
  public static Integer max(CharSequence value) {
    if (value == null || value.length() == 0) {
      return null;
    }

    int max = Integer.MIN_VALUE;
    for (int i = 0; i < value.length(); ) {
      int codePoint = Character.codePointAt(value, i);
      max = Math.max(max, codePoint);
      i += Character.charCount(codePoint);
    }

    return max;
  }
}
