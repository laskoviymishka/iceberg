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

import java.io.Serializable;
import java.util.Locale;
import java.util.Objects;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.relocated.com.google.common.base.Preconditions;
import org.apache.iceberg.types.Type;
import org.apache.iceberg.types.Types;

/**
 * A stats-only field: a field ID in table metadata that tracks stats for a derived value that is
 * not stored in data files.
 *
 * <p>REF-IMPL: only {@code collation-value} and the {@code min_code_point} / {@code max_code_point}
 * forms of {@code expr-value} are modeled. Every other entry, including {@code partition-value}, is
 * kept verbatim as an {@link Unknown} field so it survives metadata rewrites.
 */
public abstract class StatsField implements Serializable {
  public static final String PARTITION_VALUE = "partition-value";
  public static final String EXPR_VALUE = "expr-value";
  public static final String COLLATION_VALUE = "collation-value";

  private final int fieldId;
  private final Type dataType;

  private StatsField(int fieldId, Type dataType) {
    this.fieldId = fieldId;
    this.dataType = dataType;
  }

  public int fieldId() {
    return fieldId;
  }

  /** The stats-only field type, for example {@code collation-value}. */
  public abstract String type();

  /** The type of this field's bounds, or null if it is defined by the type-specific fields. */
  public Type dataType() {
    return dataType;
  }

  public static CollationValue collationValue(
      int fieldId, int sourceId, CollationName collation, String version) {
    return new CollationValue(fieldId, sourceId, collation, version);
  }

  public static CodePoint minCodePoint(int fieldId, int sourceId) {
    return new CodePoint(fieldId, sourceId, CodePoint.Kind.MIN);
  }

  public static CodePoint maxCodePoint(int fieldId, int sourceId) {
    return new CodePoint(fieldId, sourceId, CodePoint.Kind.MAX);
  }

  /** Bounds of a string field's original values, ordered by a collation at one version. */
  public static final class CollationValue extends StatsField {
    private final int sourceId;
    private final CollationName collation;
    private final String version;

    private CollationValue(int fieldId, int sourceId, CollationName collation, String version) {
      super(fieldId, Types.StringType.get());
      Preconditions.checkArgument(collation != null, "Invalid collation: null");
      Preconditions.checkArgument(
          collation.isVersioned() == (version != null),
          "Invalid version for %s: %s (%s)",
          collation,
          version,
          collation.isVersioned() ? "required" : "must be omitted");
      this.sourceId = sourceId;
      this.collation = collation;
      this.version = version;
    }

    @Override
    public String type() {
      return COLLATION_VALUE;
    }

    public int sourceId() {
      return sourceId;
    }

    public CollationName collation() {
      return collation;
    }

    /** The collation version, or null for collations without versions ({@code utf8}). */
    public String version() {
      return version;
    }

    public boolean matches(int otherSourceId, CollationName otherCollation, String otherVersion) {
      return sourceId == otherSourceId
          && collation.equals(otherCollation)
          && Objects.equals(version, otherVersion);
    }

    @Override
    public String toString() {
      return String.format(
          Locale.ROOT,
          "%d: collation-value(%d, %s%s)",
          fieldId(),
          sourceId,
          collation,
          version != null ? ", " + version : "");
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      } else if (!(other instanceof CollationValue)) {
        return false;
      }

      CollationValue that = (CollationValue) other;
      return fieldId() == that.fieldId() && matches(that.sourceId, that.collation, that.version);
    }

    @Override
    public int hashCode() {
      return Objects.hash(fieldId(), sourceId, collation, version);
    }
  }

  /**
   * An {@code expr-value} field for {@code min_code_point(ref(source))} or {@code
   * max_code_point(ref(source))}: the smallest or largest Unicode scalar value in a string field.
   */
  public static final class CodePoint extends StatsField {
    public enum Kind {
      MIN("min_code_point"),
      MAX("max_code_point");

      private final String function;

      Kind(String function) {
        this.function = function;
      }

      public String function() {
        return function;
      }
    }

    private final int sourceId;
    private final Kind kind;

    private CodePoint(int fieldId, int sourceId, Kind kind) {
      super(fieldId, Types.IntegerType.get());
      this.sourceId = sourceId;
      this.kind = kind;
    }

    @Override
    public String type() {
      return EXPR_VALUE;
    }

    public int sourceId() {
      return sourceId;
    }

    public Kind kind() {
      return kind;
    }

    @Override
    public String toString() {
      return String.format(
          Locale.ROOT, "%d: expr-value(%s(ref(%d)))", fieldId(), kind.function(), sourceId);
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      } else if (!(other instanceof CodePoint)) {
        return false;
      }

      CodePoint that = (CodePoint) other;
      return fieldId() == that.fieldId() && sourceId == that.sourceId && kind == that.kind;
    }

    @Override
    public int hashCode() {
      return Objects.hash(fieldId(), sourceId, kind);
    }
  }

  /** A stats-only field this implementation does not interpret; kept as its original JSON. */
  public static final class Unknown extends StatsField {
    private final String type;
    private final String json;

    Unknown(int fieldId, String type, Type dataType, String json) {
      super(fieldId, dataType);
      this.type = type;
      this.json = json;
    }

    @Override
    public String type() {
      return type;
    }

    /** The original JSON object. */
    public String json() {
      return json;
    }

    @Override
    public String toString() {
      return String.format(Locale.ROOT, "%d: %s (unsupported)", fieldId(), type);
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      } else if (!(other instanceof Unknown)) {
        return false;
      }

      return json.equals(((Unknown) other).json);
    }

    @Override
    public int hashCode() {
      return json.hashCode();
    }
  }
}
