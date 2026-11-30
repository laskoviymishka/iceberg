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
package org.apache.iceberg.spark.source;

import org.apache.iceberg.CollationStatsFields;
import org.apache.iceberg.HasTableOperations;
import org.apache.iceberg.StatsField;
import org.apache.iceberg.Table;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.UpdateStatsFields;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.collation.Collations;
import org.apache.iceberg.types.TypeUtil;
import org.apache.iceberg.types.Types;

/** Prepares a table for writing collation bounds from this Spark process. */
class SparkCollationStats {
  private SparkCollationStats() {}

  /**
   * Makes sure every collated field has stats-only fields for the collation version Spark compares
   * with, so that files written now can record their collation bounds. Commits only when a field is
   * missing, which happens once per table and ICU version.
   */
  static void prepareWrite(Table table) {
    if (!(table instanceof HasTableOperations)) {
      return;
    }

    TableMetadata metadata = ((HasTableOperations) table).operations().current();
    if (metadata == null || metadata.formatVersion() < 4) {
      return;
    }

    UpdateStatsFields update = null;
    for (Types.NestedField field : TypeUtil.indexById(metadata.schema().asStruct()).values()) {
      CollationName collation = field.collation();
      if (collation == null
          || !collation.needsCollationBounds()
          || !Collations.isSupported(collation)) {
        continue;
      }

      String version = Collations.version(collation);
      if (!hasFields(metadata, field.fieldId(), collation, version)) {
        update = update != null ? update : UpdateStatsFields.of(table);
        update.ensureCollationBounds(field.fieldId(), version);
      }
    }

    if (update != null) {
      update.commit();
    }
  }

  private static boolean hasFields(
      TableMetadata metadata, int sourceId, CollationName collation, String version) {
    return CollationStatsFields.collationValue(metadata.statsFields(), sourceId, collation, version)
            != null
        && CollationStatsFields.codePoint(
                metadata.statsFields(), sourceId, StatsField.CodePoint.Kind.MIN)
            != null
        && CollationStatsFields.codePoint(
                metadata.statsFields(), sourceId, StatsField.CodePoint.Kind.MAX)
            != null;
  }
}
