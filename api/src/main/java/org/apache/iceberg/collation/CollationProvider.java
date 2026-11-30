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

import java.util.Comparator;

/**
 * Compares strings under a collation.
 *
 * <p>Engines should use the same collation data they evaluate predicates with, so that bounds an
 * engine writes match the order it compares values in.
 */
public interface CollationProvider {
  /** Whether this provider can compare values under the collation. */
  boolean supports(CollationName collation);

  /** A thread-safe comparator of original values under the collation. */
  Comparator<CharSequence> comparator(CollationName collation);

  /**
   * The version of the collation data used by {@link #comparator(CollationName)}, or null for
   * collations without versions. Versions are compared as opaque strings.
   */
  String version(CollationName collation);
}
