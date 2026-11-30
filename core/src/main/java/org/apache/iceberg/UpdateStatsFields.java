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

import static org.apache.iceberg.TableProperties.COMMIT_MAX_RETRY_WAIT_MS;
import static org.apache.iceberg.TableProperties.COMMIT_MAX_RETRY_WAIT_MS_DEFAULT;
import static org.apache.iceberg.TableProperties.COMMIT_MIN_RETRY_WAIT_MS;
import static org.apache.iceberg.TableProperties.COMMIT_MIN_RETRY_WAIT_MS_DEFAULT;
import static org.apache.iceberg.TableProperties.COMMIT_NUM_RETRIES;
import static org.apache.iceberg.TableProperties.COMMIT_NUM_RETRIES_DEFAULT;
import static org.apache.iceberg.TableProperties.COMMIT_TOTAL_RETRY_TIME_MS;
import static org.apache.iceberg.TableProperties.COMMIT_TOTAL_RETRY_TIME_MS_DEFAULT;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.exceptions.CommitFailedException;
import org.apache.iceberg.relocated.com.google.common.base.Preconditions;
import org.apache.iceberg.relocated.com.google.common.collect.Lists;
import org.apache.iceberg.relocated.com.google.common.collect.Sets;
import org.apache.iceberg.types.Type;
import org.apache.iceberg.types.Types;
import org.apache.iceberg.util.Tasks;

/**
 * Adds and removes stats-only fields.
 *
 * <p>Writers call {@link #ensureCollationBounds(int, String)} before writing files, so the
 * stats-only field IDs exist when bounds are recorded. Every call is idempotent: on commit retry,
 * fields another writer added for the same key are reused, not duplicated.
 */
public class UpdateStatsFields implements PendingUpdate<List<StatsField>> {
  private interface Change {
    void apply(Context context);
  }

  /** Pending state while changes are applied to one base version. */
  private static class Context {
    private final TableMetadata current;
    private final TableMetadata.Builder builder;
    private final List<StatsField> fields;
    private int nextId;
    private boolean changed = false;

    private Context(TableMetadata current) {
      this.current = current;
      this.builder = TableMetadata.buildFrom(current);
      this.fields = Lists.newArrayList(current.statsFields());
      this.nextId = current.lastColumnId() + 1;
    }

    private void add(StatsField field) {
      builder.addStatsField(field);
      fields.add(field);
      this.nextId = field.fieldId() + 1;
      this.changed = true;
    }

    private void remove(Set<Integer> fieldIds) {
      if (fields.removeIf(field -> fieldIds.contains(field.fieldId()))) {
        builder.removeStatsFields(fieldIds);
        this.changed = true;
      }
    }
  }

  private final TableOperations ops;
  private final List<Change> changes = Lists.newArrayList();
  private TableMetadata base;

  UpdateStatsFields(TableOperations ops) {
    this.ops = ops;
    this.base = ops.current();
  }

  /** Returns an update for a table that exposes its {@link TableOperations}. */
  public static UpdateStatsFields of(Table table) {
    Preconditions.checkArgument(
        table instanceof HasTableOperations,
        "Cannot update stats fields: %s does not expose table operations",
        table);
    return new UpdateStatsFields(((HasTableOperations) table).operations());
  }

  /**
   * Ensures a {@code collation-value} field exists for the source field's current collation at
   * {@code version}, and that the field's {@code min_code_point} / {@code max_code_point} fields
   * exist.
   *
   * @param sourceId a string field with a collation
   * @param version the writer's collation version, or null for collations without versions
   */
  public UpdateStatsFields ensureCollationBounds(int sourceId, String version) {
    changes.add(
        context -> {
          Types.NestedField source = context.current.schema().findField(sourceId);
          Preconditions.checkArgument(
              source != null && source.collation() != null,
              "Cannot add collation bounds for field %s: not a collated string field",
              sourceId);
          CollationName collation = source.collation();
          if (!collation.needsCollationBounds()) {
            return;
          }

          List<StatsField> fields = context.fields;
          if (CollationStatsFields.collationValue(fields, sourceId, collation, version) == null) {
            context.add(StatsField.collationValue(context.nextId, sourceId, collation, version));
          }

          if (CollationStatsFields.codePoint(fields, sourceId, StatsField.CodePoint.Kind.MIN)
              == null) {
            context.add(StatsField.minCodePoint(context.nextId, sourceId));
          }

          if (CollationStatsFields.codePoint(fields, sourceId, StatsField.CodePoint.Kind.MAX)
              == null) {
            context.add(StatsField.maxCodePoint(context.nextId, sourceId));
          }
        });
    return this;
  }

  /**
   * Removes {@code collation-value} fields that no longer match their source field's collation, and
   * code-point fields whose source is no longer a string field. The spec allows removing them at
   * any time; files that still carry their stats lose that pruning.
   */
  public UpdateStatsFields removeStale() {
    changes.add(
        context -> {
          Schema schema = context.current.schema();
          Set<Integer> stale = Sets.newHashSet();
          for (StatsField field : context.fields) {
            if (field instanceof StatsField.CollationValue) {
              StatsField.CollationValue cv = (StatsField.CollationValue) field;
              Types.NestedField source = schema.findField(cv.sourceId());
              if (source == null || !cv.collation().equals(source.collation())) {
                stale.add(field.fieldId());
              }
            } else if (field instanceof StatsField.CodePoint) {
              Types.NestedField source =
                  schema.findField(((StatsField.CodePoint) field).sourceId());
              if (source == null || source.type().typeId() != Type.TypeID.STRING) {
                stale.add(field.fieldId());
              }
            }
          }

          context.remove(stale);
        });
    return this;
  }

  /** Removes the given stats-only fields. */
  public UpdateStatsFields remove(Set<Integer> fieldIds) {
    changes.add(context -> context.remove(fieldIds));
    return this;
  }

  private TableMetadata internalApply(TableMetadata current) {
    if (changes.isEmpty()) {
      return current;
    }

    Context context = new Context(current);
    for (Change change : changes) {
      change.apply(context);
    }

    return context.changed ? context.builder.build() : current;
  }

  @Override
  public List<StatsField> apply() {
    this.base = ops.refresh();
    return internalApply(base).statsFields();
  }

  @Override
  public void commit() {
    Tasks.foreach(ops)
        .retry(base.propertyTryAsInt(COMMIT_NUM_RETRIES, COMMIT_NUM_RETRIES_DEFAULT))
        .exponentialBackoff(
            base.propertyTryAsInt(COMMIT_MIN_RETRY_WAIT_MS, COMMIT_MIN_RETRY_WAIT_MS_DEFAULT),
            base.propertyTryAsInt(COMMIT_MAX_RETRY_WAIT_MS, COMMIT_MAX_RETRY_WAIT_MS_DEFAULT),
            base.propertyTryAsInt(COMMIT_TOTAL_RETRY_TIME_MS, COMMIT_TOTAL_RETRY_TIME_MS_DEFAULT),
            2.0 /* exponential */)
        .onlyRetryOn(CommitFailedException.class)
        .run(
            taskOps -> {
              TableMetadata current = taskOps.refresh();
              TableMetadata updated = internalApply(current);
              if (updated != current) {
                taskOps.commit(current, updated);
              }
            });
  }

  /** Describes the pending change, for logging. */
  @Override
  public String toString() {
    return internalApply(ops.current()).statsFields().stream()
        .map(StatsField::toString)
        .collect(Collectors.joining(", ", "UpdateStatsFields[", "]"));
  }
}
