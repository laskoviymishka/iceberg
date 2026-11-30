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
package org.apache.iceberg;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.types.Types;

/** Lookups for the stats-only fields that hold collation and code-point bounds. */
public class CollationStatsFields {
  /** Name prefix of the synthetic stats-only fields in a stats schema. */
  public static final String STATS_ONLY_FIELD_PREFIX = "_stats_field_";

  private CollationStatsFields() {}

  /**
   * Returns the stats-only fields carried by a stats schema (see {@code
   * StatsUtil.withStatsFields}).
   *
   * <p>REF-IMPL: evaluators receive a schema, not table metadata, so each synthetic field carries
   * its stats-field JSON as its doc.
   */
  public static List<StatsField> fromStatsSchema(Schema statsSchema) {
    List<StatsField> fields = new java.util.ArrayList<>();
    for (Types.NestedField field : statsSchema.columns()) {
      if (field.name().startsWith(STATS_ONLY_FIELD_PREFIX) && field.doc() != null) {
        fields.add(StatsFieldParser.fromJson(field.doc()));
      }
    }

    return fields;
  }

  /** Returns the {@code collation-value} field for a source, collation and version, or null. */
  public static StatsField.CollationValue collationValue(
      List<StatsField> fields, int sourceId, CollationName collation, String version) {
    for (StatsField field : fields) {
      if (field instanceof StatsField.CollationValue
          && ((StatsField.CollationValue) field).matches(sourceId, collation, version)) {
        return (StatsField.CollationValue) field;
      }
    }

    return null;
  }

  /** Returns every {@code collation-value} field for a source and collation, at any version. */
  public static List<StatsField.CollationValue> collationValues(
      List<StatsField> fields, int sourceId, CollationName collation) {
    return fields.stream()
        .filter(StatsField.CollationValue.class::isInstance)
        .map(StatsField.CollationValue.class::cast)
        .filter(f -> f.sourceId() == sourceId && Objects.equals(f.collation(), collation))
        .collect(Collectors.toList());
  }

  /** Returns the {@code min_code_point} or {@code max_code_point} field for a source, or null. */
  public static StatsField.CodePoint codePoint(
      List<StatsField> fields, int sourceId, StatsField.CodePoint.Kind kind) {
    for (StatsField field : fields) {
      if (field instanceof StatsField.CodePoint) {
        StatsField.CodePoint codePoint = (StatsField.CodePoint) field;
        if (codePoint.sourceId() == sourceId && codePoint.kind() == kind) {
          return codePoint;
        }
      }
    }

    return null;
  }
}
