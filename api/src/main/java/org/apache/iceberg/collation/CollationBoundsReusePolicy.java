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
import java.util.Objects;

/**
 * Decides whether a reader may prune a file with {@code collation-value} bounds written at another
 * collation version. The spec allows it when both versions order the file's code-point range the
 * same way; which ranges are safe is the engine's decision.
 */
public interface CollationBoundsReusePolicy extends Serializable {
  /** The highest code point of the range the default policy treats as stable: ASCII. */
  int ASCII_MAX = 0x7F;

  /**
   * Whether bounds written at {@code boundsVersion} can prune a file at {@code readerVersion}.
   *
   * @param collation the field's collation
   * @param boundsVersion the version the bounds were written under
   * @param readerVersion the reader's version
   * @param minCodePoint the file's lowest code point, or null if unknown
   * @param maxCodePoint the file's highest code point, or null if unknown
   */
  boolean canUse(
      CollationName collation,
      String boundsVersion,
      String readerVersion,
      Integer minCodePoint,
      Integer maxCodePoint);

  /** Same version, or an ASCII-only file. */
  static CollationBoundsReusePolicy asciiOnly() {
    return (collation, boundsVersion, readerVersion, minCodePoint, maxCodePoint) ->
        Objects.equals(boundsVersion, readerVersion)
            || (minCodePoint != null && maxCodePoint != null && maxCodePoint <= ASCII_MAX);
  }

  /** Bounds are used only at the reader's own version. */
  static CollationBoundsReusePolicy sameVersionOnly() {
    return (collation, boundsVersion, readerVersion, minCodePoint, maxCodePoint) ->
        Objects.equals(boundsVersion, readerVersion);
  }
}
