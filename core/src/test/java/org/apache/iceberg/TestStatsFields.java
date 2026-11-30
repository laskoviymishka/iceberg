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

import static org.apache.iceberg.types.Types.NestedField.optional;
import static org.apache.iceberg.types.Types.NestedField.required;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.inmemory.InMemoryCatalog;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.relocated.com.google.common.collect.Iterables;
import org.apache.iceberg.relocated.com.google.common.collect.Lists;
import org.apache.iceberg.types.Conversions;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class TestStatsFields {
  private static final CollationName CI = CollationName.parse("icu.en_US-ci");
  private static final Namespace NS = Namespace.of("db");
  private static final Schema SCHEMA =
      new Schema(
          required(1, "id", Types.LongType.get()),
          Types.NestedField.optional("name")
              .withId(2)
              .ofType(Types.StringType.get())
              .withCollation(CI)
              .build(),
          optional(3, "code", Types.StringType.get()));

  private InMemoryCatalog catalog;
  private Table table;

  @BeforeEach
  public void before() {
    this.catalog = new InMemoryCatalog();
    catalog.initialize("mem", Map.of(CatalogProperties.WAREHOUSE_LOCATION, "mem://warehouse"));
    catalog.createNamespace(NS);
    this.table =
        catalog
            .buildTable(TableIdentifier.of(NS, "t"), SCHEMA)
            .withProperty(TableProperties.FORMAT_VERSION, "4")
            .create();
  }

  private TableMetadata metadata() {
    return ((HasTableOperations) table).operations().refresh();
  }

  @Test
  public void testParserRoundTrip() {
    List<StatsField> fields =
        List.of(
            StatsField.collationValue(101, 5, CollationName.parse("icu.de_DE"), "153.120.0.0"),
            StatsField.collationValue(104, 5, CollationName.parse("utf8-rtrim"), null),
            StatsField.minCodePoint(102, 5),
            StatsField.maxCodePoint(103, 5));
    for (StatsField field : fields) {
      String json = StatsFieldParser.toJson(field);
      assertThat(StatsFieldParser.fromJson(json)).isEqualTo(field);
    }

    assertThat(StatsFieldParser.toJson(fields.get(0)))
        .isEqualTo(
            "{\"field-id\":101,\"type\":\"collation-value\",\"source-id\":5,"
                + "\"collation\":\"icu.de_DE\",\"version\":\"153.120.0.0\",\"data-type\":\"string\"}");
    assertThat(StatsFieldParser.toJson(fields.get(2)))
        .isEqualTo(
            "{\"field-id\":102,\"type\":\"expr-value\",\"expr\":{\"type\":\"apply\",\"function\":"
                + "{\"catalog\":\"iceberg_functions\",\"identifier\":[\"min_code_point\"]},"
                + "\"arguments\":[{\"type\":\"reference\",\"id\":5}]},\"data-type\":\"int\"}");

    // short function references are accepted
    String shortForm =
        "{\"field-id\":7,\"type\":\"expr-value\",\"expr\":{\"type\":\"apply\",\"function\":"
            + "\"max_code_point\",\"arguments\":[{\"type\":\"reference\",\"id\":2}]},"
            + "\"data-type\":\"int\"}";
    assertThat(StatsFieldParser.fromJson(shortForm)).isEqualTo(StatsField.maxCodePoint(7, 2));
  }

  @Test
  public void testUnsupportedFieldsArePreserved() {
    String partitionValue =
        "{\"field-id\":102,\"type\":\"partition-value\",\"partition-field-id\":1001}";
    String otherExpr =
        "{\"field-id\":103,\"type\":\"expr-value\",\"expr\":{\"type\":\"apply\",\"function\":"
            + "\"to_lower_case\",\"arguments\":[{\"type\":\"reference\",\"id\":2}]},"
            + "\"data-type\":\"string\"}";
    String future = "{\"field-id\":104,\"type\":\"some-future-type\",\"x\":[1,2]}";
    for (String json : List.of(partitionValue, otherExpr, future)) {
      StatsField field = StatsFieldParser.fromJson(json);
      assertThat(field).isInstanceOf(StatsField.Unknown.class);
      assertThat(StatsFieldParser.toJson(field)).isEqualTo(json);
    }

    assertThat(StatsFieldParser.fromJson(otherExpr).dataType()).isEqualTo(Types.StringType.get());
  }

  @Test
  public void testCollationValueVersionRules() {
    assertThatThrownBy(() -> StatsField.collationValue(1, 2, CI, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("required");
    assertThatThrownBy(
            () -> StatsField.collationValue(1, 2, CollationName.parse("utf8-trim"), "1.0"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be omitted");
  }

  @Test
  public void testEnsureCollationBounds() {
    int lastColumnId = metadata().lastColumnId();
    UpdateStatsFields.of(table).ensureCollationBounds(2, "v1").commit();

    TableMetadata meta = metadata();
    assertThat(meta.statsFields())
        .containsExactly(
            StatsField.collationValue(lastColumnId + 1, 2, CI, "v1"),
            StatsField.minCodePoint(lastColumnId + 2, 2),
            StatsField.maxCodePoint(lastColumnId + 3, 2));
    assertThat(meta.lastColumnId()).isEqualTo(lastColumnId + 3);

    // idempotent, also when the table changed in between
    TableMetadata before = metadata();
    UpdateStatsFields.of(table).ensureCollationBounds(2, "v1").commit();
    assertThat(metadata().metadataFileLocation()).isEqualTo(before.metadataFileLocation());

    // a new version adds one collation-value field and reuses the code-point pair
    UpdateStatsFields.of(table).ensureCollationBounds(2, "v2").commit();
    assertThat(metadata().statsFields()).hasSize(4);
    assertThat(CollationStatsFields.collationValue(metadata().statsFields(), 2, CI, "v2").fieldId())
        .isEqualTo(lastColumnId + 4);

    // stats-only IDs are never reused by new columns
    table.updateSchema().addColumn("extra", Types.StringType.get()).commit();
    assertThat(table.schema().findField("extra").fieldId()).isEqualTo(lastColumnId + 5);

    // and survive a metadata round trip
    TableMetadata parsed = TableMetadataParser.fromJson(TableMetadataParser.toJson(metadata()));
    assertThat(parsed.statsFields()).isEqualTo(metadata().statsFields());
  }

  @Test
  public void testEnsureRequiresCollatedField() {
    assertThatThrownBy(() -> UpdateStatsFields.of(table).ensureCollationBounds(3, "v1").commit())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not a collated string field");

    table.updateSchema().updateColumnCollation("code", "utf8").commit();
    UpdateStatsFields.of(table).ensureCollationBounds(3, null).commit();
    assertThat(metadata().statsFields()).as("byte-order collations need no bounds").isEmpty();
  }

  @Test
  public void testRemoveStaleAfterCollationChange() {
    UpdateStatsFields.of(table).ensureCollationBounds(2, "v1").commit();
    table.updateSchema().updateColumnCollation("name", "icu.en_US").commit();

    UpdateStatsFields.of(table).removeStale().commit();
    assertThat(metadata().statsFields())
        .as("collation-value fields for the old collation are removed, code points stay")
        .allMatch(StatsField.CodePoint.class::isInstance)
        .hasSize(2);

    UpdateStatsFields.of(table).ensureCollationBounds(2, "v1").commit();
    assertThat(
            CollationStatsFields.collationValue(
                metadata().statsFields(), 2, CollationName.parse("icu.en_US"), "v1"))
        .isNotNull();
    assertThat(metadata().statsFields()).hasSize(3);
  }

  @Test
  public void testStatsOnlyBoundsSurviveV4Manifests() throws Exception {
    UpdateStatsFields.of(table).ensureCollationBounds(2, "v1").commit();
    List<StatsField> fields = metadata().statsFields();
    int cv = CollationStatsFields.collationValue(fields, 2, CI, "v1").fieldId();
    int min = CollationStatsFields.codePoint(fields, 2, StatsField.CodePoint.Kind.MIN).fieldId();
    int max = CollationStatsFields.codePoint(fields, 2, StatsField.CodePoint.Kind.MAX).fieldId();

    Metrics metrics =
        new Metrics(
            3L,
            null,
            Map.of(2, 3L),
            Map.of(2, 0L),
            null,
            Map.of(
                2,
                utf8("Apple"),
                cv,
                utf8("Apple"),
                min,
                Conversions.toByteBuffer(Types.IntegerType.get(), 65)),
            Map.of(
                2,
                utf8("banana"),
                cv,
                utf8("Zebra"),
                max,
                Conversions.toByteBuffer(Types.IntegerType.get(), 122)));
    DataFile file =
        DataFiles.builder(PartitionSpec.unpartitioned())
            .withPath("mem://warehouse/db/t/data/f1.parquet")
            .withFormat(FileFormat.PARQUET)
            .withFileSizeInBytes(100)
            .withMetrics(metrics)
            .build();
    table.newAppend().appendFile(file).commit();

    List<FileScanTask> tasks;
    try (CloseableIterable<FileScanTask> planned =
        table.newScan().includeColumnStats().planFiles()) {
      tasks = Lists.newArrayList(planned);
    }

    assertThat(tasks).hasSize(1);
    DataFile planned = Iterables.getOnlyElement(tasks).file();
    assertThat(string(planned.lowerBounds().get(2))).isEqualTo("Apple");
    assertThat(string(planned.upperBounds().get(2))).isEqualTo("banana");
    assertThat(string(planned.lowerBounds().get(cv))).isEqualTo("Apple");
    assertThat(string(planned.upperBounds().get(cv))).isEqualTo("Zebra");
    assertThat(
            (Integer)
                Conversions.fromByteBuffer(Types.IntegerType.get(), planned.lowerBounds().get(min)))
        .isEqualTo(65);
    assertThat(
            (Integer)
                Conversions.fromByteBuffer(Types.IntegerType.get(), planned.upperBounds().get(max)))
        .isEqualTo(122);
    assertThat(planned.lowerBounds().keySet()).doesNotContain(max);
    assertThat(Set.copyOf(planned.upperBounds().keySet())).doesNotContain(min);
  }

  private static ByteBuffer utf8(String value) {
    return Conversions.toByteBuffer(Types.StringType.get(), value);
  }

  private static String string(ByteBuffer buffer) {
    return buffer == null
        ? null
        : Conversions.fromByteBuffer(Types.StringType.get(), buffer).toString();
  }
}
