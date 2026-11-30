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
import org.apache.iceberg.expressions.Expression;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.inmemory.InMemoryCatalog;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.io.DataWriter;
import org.apache.iceberg.relocated.com.google.common.collect.Lists;
import org.apache.iceberg.types.Conversions;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/**
 * One table from {@code CREATE} to removing its collation: the flow in the collations knowledge
 * base (chapter 1.9), with real Parquet files, v4 manifests and scan planning.
 */
public class TestCollationLifecycle {
  private static final CollationName CI = CollationName.parse("icu.en_US-ci");
  private static final CollationName CS = CollationName.parse("icu.en_US");

  private Table table;
  private int fileCount = 0;

  @AfterEach
  public void after() {
    Collations.setProvider(null);
  }

  @Test
  @SuppressWarnings("MethodLength")
  public void testLifecycle() throws IOException {
    // 1. Create (engine on ICU "v1", the real ICU4J collator version)
    String v1 = Collations.version(CI);
    InMemoryCatalog catalog = new InMemoryCatalog();
    catalog.initialize("mem", Map.of(CatalogProperties.WAREHOUSE_LOCATION, "mem://warehouse"));
    catalog.createNamespace(Namespace.of("db"));
    Schema schema =
        new Schema(
            required(1, "id", Types.LongType.get()),
            Types.NestedField.optional("name")
                .withId(2)
                .ofType(Types.StringType.get())
                .withCollation(CI)
                .build());
    this.table =
        catalog
            .buildTable(TableIdentifier.of("db", "products"), schema)
            .withProperty(TableProperties.FORMAT_VERSION, "4")
            .create();
    prepareWrite();

    List<StatsField> fields = metadata().statsFields();
    StatsField.CollationValue cvV1 = CollationStatsFields.collationValue(fields, 2, CI, v1);
    int minCp = CollationStatsFields.codePoint(fields, 2, StatsField.CodePoint.Kind.MIN).fieldId();
    int maxCp = CollationStatsFields.codePoint(fields, 2, StatsField.CodePoint.Kind.MAX).fieldId();
    assertThat(cvV1).isNotNull();
    assertThat(fields).hasSize(3);

    // 2. Insert ('Apple'), ('banana'), ('Zebra') into f1
    DataFile f1 = write("Apple", "banana", "Zebra");
    assertThat(str(f1.lowerBounds().get(2))).isEqualTo("Apple"); // byte order
    assertThat(str(f1.upperBounds().get(2))).isEqualTo("banana");
    assertThat(str(f1.lowerBounds().get(cvV1.fieldId()))).isEqualTo("Apple"); // case-insensitive
    assertThat(str(f1.upperBounds().get(cvV1.fieldId()))).isEqualTo("Zebra");
    assertThat(integer(f1.lowerBounds().get(minCp))).isEqualTo('A');
    assertThat(integer(f1.upperBounds().get(maxCp))).isEqualTo('r'); // ASCII only

    // 3. Query WHERE name = 'ZEBRA' on v1: the collated predicate keeps f1; a byte predicate on
    // 'zebra' would skip it
    assertThat(plan(Expressions.equal(collate("name", CI.toString()), "ZEBRA")))
        .containsExactly("f1");
    assertThat(plan(Expressions.equal("name", "zebra"))).isEmpty();

    // 4. Another engine adds a column: the collation must survive the schema rewrite
    table.updateSchema().addColumn("price", Types.DoubleType.get()).commit();
    assertThat(table.schema().findField("name").collation()).isEqualTo(CI);
    assertThat(table.schema().findField("price").fieldId())
        .as("new columns never reuse stats-only field IDs")
        .isGreaterThan(maxCp);

    // 5. ICU upgrade to v2, insert ('Äpfel') into f2: the writer adds a v2 field first
    upgradeTo("v2-fake");
    prepareWrite();
    StatsField.CollationValue cvV2 =
        CollationStatsFields.collationValue(metadata().statsFields(), 2, CI, "v2-fake");
    assertThat(cvV2).isNotNull();
    DataFile f2 = write("Äpfel");
    assertThat(f2.lowerBounds()).doesNotContainKey(cvV1.fieldId()); // v2 cannot write v1 bounds
    assertThat(str(f2.lowerBounds().get(cvV2.fieldId()))).isEqualTo("Äpfel");
    assertThat(integer(f2.lowerBounds().get(minCp))).isEqualTo('e');
    assertThat(integer(f2.upperBounds().get(maxCp))).isEqualTo('Ä'); // 196: not ASCII

    // 6. Query on v2: f2 uses its v2 bounds; f1 only has v1 bounds, but it is ASCII only, so v1
    // and v2 order its range the same way and its bounds still prune
    assertThat(plan(Expressions.equal(collate("name", CI.toString()), "apple")))
        .containsExactly("f1");
    assertThat(plan(Expressions.equal(collate("name", CI.toString()), "ÄPFEL")))
        .containsExactly("f2");
    assertThat(plan(Expressions.greaterThan(collate("name", CI.toString()), "zz"))).isEmpty();

    // 7. Compaction on v2 (skipped: see testCompactionRewritesBounds)

    // 8. Cleanup: the v1 field is no longer written and is removed; f1 loses that pruning
    UpdateStatsFields.of(table).remove(Set.of(cvV1.fieldId())).commit();
    assertThat(CollationStatsFields.collationValue(metadata().statsFields(), 2, CI, v1)).isNull();
    assertThat(plan(Expressions.greaterThan(collate("name", CI.toString()), "zz")))
        .as("f1 is scanned without usable bounds")
        .containsExactly("f1");

    // 9. Change the collation to icu.en_US: the ci bounds no longer apply and can be removed
    table.updateSchema().updateColumnCollation("name", CS.toString()).commit();
    assertThat(plan(Expressions.greaterThan(collate("name", CS.toString()), "zz")))
        .containsExactlyInAnyOrder("f1", "f2");
    UpdateStatsFields.of(table).removeStale().commit();
    assertThat(metadata().statsFields())
        .as("only code-point fields remain; they do not depend on the collation")
        .allMatch(StatsField.CodePoint.class::isInstance)
        .hasSize(2);
    prepareWrite();
    DataFile f3 = write("zulu");
    int cvCs =
        CollationStatsFields.collationValue(metadata().statsFields(), 2, CS, "v2-fake").fieldId();
    assertThat(str(f3.upperBounds().get(cvCs))).isEqualTo("zulu");
    assertThat(plan(Expressions.greaterThan(collate("name", CS.toString()), "zz")))
        .containsExactlyInAnyOrder("f1", "f2");

    // 10. Remove the collation: byte-order bounds prune directly, as they always did for plain
    // predicates
    table.updateSchema().updateColumnCollation("name", null).commit();
    UpdateStatsFields.of(table).removeStale().commit();
    assertThat(metadata().statsFields()).allMatch(StatsField.CodePoint.class::isInstance);
    assertThat(plan(Expressions.equal("name", "zulu"))).containsExactly("f3");
    assertThat(plan(Expressions.equal("name", "Apple"))).containsExactly("f1");
  }

  @Test
  @Disabled("v4 commits are append-only in iceberg-java; rewriting files is not supported yet")
  public void testCompactionRewritesBounds() {
    // 7. Compaction on v2 rewrites f1 and f2 into f3 with v2 bounds only, after which the v1 field
    // is unused. Requires v4 support for removing data files (MergingSnapshotProducer).
  }

  private void prepareWrite() {
    CollationName collation = table.schema().findField("name").collation();
    UpdateStatsFields.of(table).ensureCollationBounds(2, Collations.version(collation)).commit();
  }

  private DataFile write(String... names) throws IOException {
    String path = "mem://warehouse/db/products/data/f" + (++fileCount) + ".parquet";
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
          .map(task -> task.file().location())
          .map(
              location ->
                  location.substring(location.lastIndexOf('/') + 1, location.lastIndexOf('.')))
          .collect(Collectors.toSet());
    }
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
