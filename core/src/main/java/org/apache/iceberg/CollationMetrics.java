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

import java.nio.ByteBuffer;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.apache.iceberg.collation.CodePoints;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.collation.Collations;
import org.apache.iceberg.relocated.com.google.common.base.Splitter;
import org.apache.iceberg.relocated.com.google.common.collect.Maps;
import org.apache.iceberg.types.Conversions;
import org.apache.iceberg.types.Types;

/**
 * Collects collation and code-point bounds for collated string fields while files are written.
 *
 * <p>Writers wrap the value writer of each collated string field with a {@link Collector}, which
 * emits a {@link FieldMetricsForCollation}. Because the stats-only field IDs live in table
 * metadata, not in the file schema, the engine passes them to writers as properties (see {@link
 * #writerProperties(Table)}) and {@link #addTo} turns the collected bounds into bounds of those
 * IDs.
 */
public class CollationMetrics {
  /**
   * Writer property prefix: {@code <prefix><source-id> = <collation-value-id>,<min-id>,<max-id>}.
   */
  public static final String WRITE_PROPERTY_PREFIX = "write.collation-stats.";

  /**
   * Longest value, in characters, kept as a collation bound. Bounds are never truncated, because a
   * byte-order truncated bound is not a valid bound under a collation; longer values drop the
   * bound. REF-IMPL: not configurable.
   */
  public static final int MAX_BOUND_LENGTH = 1024;

  private CollationMetrics() {}

  /**
   * Returns writer properties that map each collated field to its stats-only field IDs for this
   * process's collation version. Fields without a {@code collation-value} field for that version
   * get only code-point bounds.
   */
  public static Map<String, String> writerProperties(Table table) {
    Map<String, String> props = Maps.newHashMap();
    if (!(table instanceof HasTableOperations)) {
      return props;
    }

    TableMetadata metadata = ((HasTableOperations) table).operations().current();
    for (Types.NestedField field :
        org.apache.iceberg.types.TypeUtil.indexById(metadata.schema().asStruct()).values()) {
      CollationName collation = field.collation();
      if (collation == null
          || !collation.needsCollationBounds()
          || !Collations.isSupported(collation)) {
        continue;
      }

      List<StatsField> fields = metadata.statsFields();
      StatsField.CollationValue cv =
          CollationStatsFields.collationValue(
              fields, field.fieldId(), collation, Collations.version(collation));
      StatsField.CodePoint min =
          CollationStatsFields.codePoint(fields, field.fieldId(), StatsField.CodePoint.Kind.MIN);
      StatsField.CodePoint max =
          CollationStatsFields.codePoint(fields, field.fieldId(), StatsField.CodePoint.Kind.MAX);
      if (cv != null || min != null || max != null) {
        props.put(WRITE_PROPERTY_PREFIX + field.fieldId(), id(cv) + "," + id(min) + "," + id(max));
      }
    }

    return props;
  }

  private static int id(StatsField field) {
    return field != null ? field.fieldId() : -1;
  }

  /** Collected bounds of one collated field in one file. */
  public static class FieldMetricsForCollation extends FieldMetrics<CharSequence> {
    private final Integer minCodePoint;
    private final Integer maxCodePoint;

    private FieldMetricsForCollation(
        int sourceId,
        long valueCount,
        CharSequence lower,
        CharSequence upper,
        Integer minCodePoint,
        Integer maxCodePoint) {
      super(sourceId, valueCount, -1L, lower, upper);
      this.minCodePoint = minCodePoint;
      this.maxCodePoint = maxCodePoint;
    }

    public Integer minCodePoint() {
      return minCodePoint;
    }

    public Integer maxCodePoint() {
      return maxCodePoint;
    }
  }

  /** Tracks bounds of one collated field under its collation, and its code-point range. */
  public static class Collector {
    private final int sourceId;
    private final Comparator<CharSequence> comparator;
    private long valueCount = 0;
    private String lower = null;
    private String upper = null;
    private boolean boundsDropped = false;
    private Integer minCodePoint = null;
    private Integer maxCodePoint = null;

    public Collector(int sourceId, CollationName collation) {
      this.sourceId = sourceId;
      this.comparator = Collations.comparator(collation);
    }

    @SuppressWarnings("checkstyle:CyclomaticComplexity")
    public void update(CharSequence value) {
      if (value == null) {
        return;
      }

      valueCount += 1;
      String str = value.toString();

      Integer min = CodePoints.min(str);
      Integer max = CodePoints.max(str);
      if (min != null && (minCodePoint == null || min < minCodePoint)) {
        this.minCodePoint = min;
      }

      if (max != null && (maxCodePoint == null || max > maxCodePoint)) {
        this.maxCodePoint = max;
      }

      if (boundsDropped) {
        return;
      } else if (str.length() > MAX_BOUND_LENGTH) {
        // a valid bound must sort before or after this value, and it cannot be shortened
        this.boundsDropped = true;
        this.lower = null;
        this.upper = null;
        return;
      }

      if (lower == null || comparator.compare(str, lower) < 0) {
        this.lower = str;
      }

      if (upper == null || comparator.compare(str, upper) > 0) {
        this.upper = str;
      }
    }

    public FieldMetricsForCollation metrics() {
      return new FieldMetricsForCollation(
          sourceId, valueCount, lower, upper, minCodePoint, maxCodePoint);
    }
  }

  /**
   * Adds collected collation bounds to file metrics, under the stats-only field IDs from {@code
   * idsForSource} (the writer property value for a source field, or null).
   */
  public static Metrics addTo(
      Metrics metrics,
      List<FieldMetricsForCollation> collected,
      Function<Integer, String> idsForSource) {
    if (collected.isEmpty()) {
      return metrics;
    }

    Map<Integer, ByteBuffer> lowerBounds = copy(metrics.lowerBounds());
    Map<Integer, ByteBuffer> upperBounds = copy(metrics.upperBounds());
    boolean changed = false;
    for (FieldMetricsForCollation field : collected) {
      String ids = idsForSource.apply(field.id());
      if (ids == null) {
        continue;
      }

      List<String> parts = Splitter.on(',').trimResults().splitToList(ids);
      int cv = Integer.parseInt(parts.get(0));
      int min = Integer.parseInt(parts.get(1));
      int max = Integer.parseInt(parts.get(2));

      if (cv >= 0 && field.lowerBound() != null && field.upperBound() != null) {
        lowerBounds.put(cv, Conversions.toByteBuffer(Types.StringType.get(), field.lowerBound()));
        upperBounds.put(cv, Conversions.toByteBuffer(Types.StringType.get(), field.upperBound()));
        changed = true;
      }

      // the file's code-point range: the lower bound of min_code_point, the upper of max_code_point
      if (min >= 0 && field.minCodePoint() != null) {
        lowerBounds.put(
            min, Conversions.toByteBuffer(Types.IntegerType.get(), field.minCodePoint()));
        changed = true;
      }

      if (max >= 0 && field.maxCodePoint() != null) {
        upperBounds.put(
            max, Conversions.toByteBuffer(Types.IntegerType.get(), field.maxCodePoint()));
        changed = true;
      }
    }

    if (!changed) {
      return metrics;
    }

    return new Metrics(
        metrics.recordCount(),
        metrics.columnSizes(),
        metrics.valueCounts(),
        metrics.nullValueCounts(),
        metrics.nanValueCounts(),
        lowerBounds,
        upperBounds,
        metrics.originalTypes());
  }

  private static <V> Map<Integer, V> copy(Map<Integer, V> map) {
    return map != null ? Maps.newHashMap(map) : Maps.newHashMap();
  }
}
