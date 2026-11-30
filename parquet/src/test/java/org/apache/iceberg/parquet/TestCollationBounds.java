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
package org.apache.iceberg.parquet;

import static org.apache.iceberg.expressions.Expressions.collate;
import static org.apache.iceberg.types.Types.NestedField.required;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.iceberg.CatalogProperties;
import org.apache.iceberg.CollationMetrics;
import org.apache.iceberg.CollationStatsFields;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.FileScanTask;
import org.apache.iceberg.HasTableOperations;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.StatsField;
import org.apache.iceberg.Table;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.TableProperties;
import org.apache.iceberg.UpdateStatsFields;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.collation.CollationProvider;
import org.apache.iceberg.collation.Collations;
import org.apache.iceberg.data.GenericRecord;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.data.parquet.GenericParquetWriter;
import org.apache.iceberg.exceptions.ValidationException;
import org.apache.iceberg.expressions.Evaluator;
import org.apache.iceberg.expressions.Expression;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.inmemory.InMemoryCatalog;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.io.DataWriter;
import org.apache.iceberg.relocated.com.google.common.collect.Lists;
import org.apache.iceberg.types.Conversions;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Collation bounds from writing Parquet files to pruning them, on a v4 table. */
public class TestCollationBounds {
  private static final String CI = "icu.en_US-ci";
  private static final Namespace NS = Namespace.of("db");
  private static final Schema SCHEMA =
      new Schema(
          required(1, "id", Types.LongType.get()),
          Types.NestedField.optional("name")
              .withId(2)
              .ofType(Types.StringType.get())
              .withCollation(CI)
              .build());

  private Table table;
  private int fileCount = 0;

  @BeforeEach
  public void before() {
    InMemoryCatalog catalog = new InMemoryCatalog();
    catalog.initialize("mem", Map.of(CatalogProperties.WAREHOUSE_LOCATION, "mem://warehouse"));
    catalog.createNamespace(NS);
    this.table =
        catalog
            .buildTable(TableIdentifier.of(NS, "t"), SCHEMA)
            .withProperty(TableProperties.FORMAT_VERSION, "4")
            .create();
  }

  @AfterEach
  public void after() {
    Collations.setProvider(null);
  }

  /** What an engine does before writing: make sure its version has stats-only fields. */
  private void prepareWrite() {
    UpdateStatsFields.of(table)
        .ensureCollationBounds(2, Collations.version(CollationName.parse(CI)))
        .commit();
  }

  private DataFile write(String... names) throws IOException {
    String path = "mem://warehouse/db/t/data/f" + (++fileCount) + ".parquet";
    DataWriter<Record> writer =
        Parquet.writeData(table.io().newOutputFile(path))
            .schema(table.schema())
            .createWriterFunc(GenericParquetWriter::create)
            .withSpec(PartitionSpec.unpartitioned())
            .setAll(CollationMetrics.writerProperties(table))
            .overwrite()
            .build();
    try (writer) {
      long id = 0;
      for (String name : names) {
        GenericRecord record = GenericRecord.create(table.schema());
        record.setField("id", id++);
        record.setField("name", name);
        writer.write(record);
      }
    }

    DataFile file = writer.toDataFile();
    table.newAppend().appendFile(file).commit();
    return file;
  }

  private Set<String> plan(Expression filter) throws IOException {
    try (CloseableIterable<FileScanTask> tasks = table.newScan().filter(filter).planFiles()) {
      return Lists.newArrayList(tasks).stream()
          .map(task -> fileName(task.file()))
          .collect(Collectors.toSet());
    }
  }

  private static String fileName(DataFile file) {
    String location = file.location();
    return location.substring(location.lastIndexOf('/') + 1, location.lastIndexOf('.'));
  }

  private TableMetadata metadata() {
    return ((HasTableOperations) table).operations().refresh();
  }

  private static String str(ByteBuffer buffer) {
    return Conversions.fromByteBuffer(Types.StringType.get(), buffer).toString();
  }

  private static int integer(ByteBuffer buffer) {
    return Conversions.fromByteBuffer(Types.IntegerType.get(), buffer);
  }

  @Test
  public void testWriterProducesCollationAndCodePointBounds() throws IOException {
    prepareWrite();
    DataFile file = write("Apple", "banana", "Zebra");

    List<StatsField> fields = metadata().statsFields();
    String version = Collations.version(CollationName.parse(CI));
    int cv =
        CollationStatsFields.collationValue(fields, 2, CollationName.parse(CI), version).fieldId();
    int min = CollationStatsFields.codePoint(fields, 2, StatsField.CodePoint.Kind.MIN).fieldId();
    int max = CollationStatsFields.codePoint(fields, 2, StatsField.CodePoint.Kind.MAX).fieldId();

    // the field's own bounds stay in UTF-8 byte order: 'A' < 'Z' < 'b'
    assertThat(str(file.lowerBounds().get(2))).isEqualTo("Apple");
    assertThat(str(file.upperBounds().get(2))).isEqualTo("banana");
    // collation bounds are original values in case-insensitive order: apple < banana < zebra
    assertThat(str(file.lowerBounds().get(cv))).isEqualTo("Apple");
    assertThat(str(file.upperBounds().get(cv))).isEqualTo("Zebra");
    // the file's code-point range: 'A' (65) to 'r' (114), so the file is ASCII only
    assertThat(integer(file.lowerBounds().get(min))).isEqualTo(65);
    assertThat(integer(file.upperBounds().get(max))).isEqualTo(114);
  }

  @Test
  public void testCollatedPredicatesNeverPruneWithByteBounds() throws IOException {
    prepareWrite();
    write("Apple", "banana", "Zebra"); // f1, byte bounds Apple..banana
    write("cherry", "date"); // f2

    // 'zebra' sorts after 'banana' in byte order, so byte bounds would skip f1: wrong results
    assertThat(plan(Expressions.equal("name", "zebra"))).as("byte-order predicate").isEmpty();
    assertThat(plan(Expressions.equal(collate("name", CI), "zebra"))).containsExactly("f1");
    assertThat(plan(Expressions.equal(collate("name", CI), "ZEBRA"))).containsExactly("f1");
    // f1's case-insensitive range apple..zebra covers cherry
    assertThat(plan(Expressions.equal(collate("name", CI), "Cherry")))
        .containsExactlyInAnyOrder("f1", "f2");
    assertThat(plan(Expressions.lessThan(collate("name", CI), "APPLE"))).isEmpty();
    assertThat(plan(Expressions.in(collate("name", CI), "DATE", "zebra")))
        .containsExactlyInAnyOrder("f1", "f2");
    assertThat(plan(Expressions.greaterThan(collate("name", CI), "zz"))).isEmpty();
    assertThat(plan(Expressions.lessThan(collate("name", CI), "BANANA"))).containsExactly("f1");
  }

  @Test
  public void testOtherCollationsDoNotPrune() throws IOException {
    prepareWrite();
    write("Apple", "banana", "Zebra");
    // bounds exist only for the field's own collation
    assertThat(plan(Expressions.greaterThan(collate("name", "icu.en_US"), "zz")))
        .containsExactly("f1");
  }

  @Test
  public void testFilesWithoutCollationBoundsAreScanned() throws IOException {
    write("Apple", "banana", "Zebra"); // no stats-only fields yet
    assertThat(plan(Expressions.greaterThan(collate("name", CI), "zz"))).containsExactly("f1");
  }

  @Test
  public void testCrossVersionReuse() throws IOException {
    prepareWrite();
    write("Apple", "banana", "Zebra"); // f1, v1, ASCII only
    write("Ärger", "Öl"); // f2, v1, not ASCII

    // upgrade: the engine now reports another collation version
    upgradeTo("fake-v2");
    prepareWrite();
    write("Äpfel", "Zug"); // f3, v2
    assertThat(metadata().statsFields())
        .filteredOn(StatsField.CollationValue.class::isInstance)
        .hasSize(2);

    // f1 is ASCII only, so its v1 bounds prune at v2; f2 has no usable bounds and is scanned
    assertThat(plan(Expressions.greaterThan(collate("name", CI), "zz"))).containsExactly("f2");
    assertThat(plan(Expressions.equal(collate("name", CI), "zug")))
        .containsExactlyInAnyOrder("f2", "f3");
  }

  @Test
  public void testRowEvaluationUsesTheCollation() {
    Expression expr = Expressions.equal(collate("name", CI), "ZEBRA");
    GenericRecord record = GenericRecord.create(SCHEMA);
    record.setField("id", 1L);
    record.setField("name", "zebra");

    assertThat(new Evaluator(SCHEMA.asStruct(), expr).eval(record)).isTrue();
    assertThat(new Evaluator(SCHEMA.asStruct(), Expressions.equal("name", "ZEBRA")).eval(record))
        .isFalse();
    assertThat(
            new Evaluator(SCHEMA.asStruct(), Expressions.in(collate("name", CI), "ZEBRA", "x"))
                .eval(record))
        .isTrue();
    assertThat(
            new Evaluator(SCHEMA.asStruct(), Expressions.notIn(collate("name", CI), "ZEBRA", "x"))
                .eval(record))
        .isFalse();
  }

  @Test
  public void testPrefixPredicatesAreRejected() {
    assertThatThrownBy(
            () ->
                new Evaluator(SCHEMA.asStruct(), Expressions.startsWith(collate("name", CI), "ze")))
        .isInstanceOf(ValidationException.class)
        .hasMessageContaining("collated term");
  }

  /** Simulates an ICU upgrade: same comparisons, new version string. */
  private static void upgradeTo(String version) {
    CollationProvider current = Collations.provider();
    Collations.setProvider(
        new CollationProvider() {
          @Override
          public boolean supports(CollationName collation) {
            return current.supports(collation);
          }

          @Override
          public Comparator<CharSequence> comparator(CollationName collation) {
            return current.comparator(collation);
          }

          @Override
          public String version(CollationName collation) {
            return collation.isVersioned() ? version : null;
          }
        });
  }
}
