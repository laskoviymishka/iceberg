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
package org.apache.iceberg.spark.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.iceberg.CollationStatsFields;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.FileScanTask;
import org.apache.iceberg.HasTableOperations;
import org.apache.iceberg.StatsField;
import org.apache.iceberg.Table;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.collation.Collations;
import org.apache.iceberg.hadoop.HadoopTables;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.relocated.com.google.common.collect.Lists;
import org.apache.iceberg.spark.SparkCatalog;
import org.apache.iceberg.types.Conversions;
import org.apache.iceberg.types.Types;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.execution.SparkPlan;
import org.apache.spark.sql.execution.datasources.v2.BatchScanExec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import scala.collection.JavaConverters;

/** Spark SQL end to end on collated columns of v4 tables. */
public class TestCollations {
  private static final String TABLE = "ice.db.products";
  private static final CollationName CI = CollationName.parse("icu.en-ci");

  @TempDir private static Path warehouse;
  private static SparkSession spark;

  @BeforeAll
  public static void startSpark() {
    spark =
        SparkSession.builder()
            .master("local[1]")
            .config("spark.ui.enabled", "false")
            .config("spark.sql.shuffle.partitions", "1")
            .config("spark.sql.adaptive.enabled", "false")
            .config("spark.sql.catalog.ice", SparkCatalog.class.getName())
            .config("spark.sql.catalog.ice.type", "hadoop")
            .config("spark.sql.catalog.ice.warehouse", warehouse.toUri().toString())
            .getOrCreate();
    spark.sql("CREATE NAMESPACE IF NOT EXISTS ice.db");
  }

  @AfterAll
  public static void stopSpark() {
    spark.stop();
  }

  @AfterEach
  public void dropTable() {
    spark.sql("DROP TABLE IF EXISTS " + TABLE);
  }

  private static void createTable() {
    spark.sql(
        "CREATE TABLE "
            + TABLE
            + " (id BIGINT, name STRING COLLATE en_CI) USING iceberg"
            + " TBLPROPERTIES ('format-version'='4')");
  }

  private static Table table() {
    return new HadoopTables(spark.sessionState().newHadoopConf())
        .load(new File(warehouse.toFile(), "db/products").toURI().toString());
  }

  private static List<Object> ids(String query) {
    return spark.sql(query).collectAsList().stream()
        .map(row -> row.get(0))
        .sorted()
        .collect(Collectors.toList());
  }

  private static BatchScanExec scan(Dataset<Row> df) {
    SparkPlan plan = df.queryExecution().executedPlan();
    return JavaConverters.seqAsJavaList(plan.collectLeaves()).stream()
        .filter(BatchScanExec.class::isInstance)
        .map(BatchScanExec.class::cast)
        .findFirst()
        .orElseThrow();
  }

  @Test
  public void testCreateStoresIcebergCollation() {
    createTable();
    Table table = table();
    assertThat(table.schema().findField("name").collation()).isEqualTo(CI);
    assertThat(spark.table(TABLE).schema().apply("name").dataType().toString()).contains("en_CI");
  }

  @Test
  public void testCollatedTablesRequireV4() {
    assertThatThrownBy(
            () ->
                spark.sql(
                    "CREATE TABLE "
                        + TABLE
                        + " (name STRING COLLATE en_CI) USING iceberg"
                        + " TBLPROPERTIES ('format-version'='3')"))
        .hasMessageContaining("not supported until v4");
  }

  @Test
  public void testUnsupportedSparkCollations() {
    assertThatThrownBy(
            () ->
                spark.sql(
                    "CREATE TABLE "
                        + TABLE
                        + " (name STRING COLLATE UTF8_LCASE) USING iceberg"
                        + " TBLPROPERTIES ('format-version'='4')"))
        .hasMessageContaining("Spark-specific collations have no Iceberg equivalent");
  }

  @Test
  public void testRootCollation() {
    spark.sql(
        "CREATE TABLE "
            + TABLE
            + " (id BIGINT, name STRING COLLATE UNICODE_CI) USING iceberg"
            + " TBLPROPERTIES ('format-version'='4')");
    assertThat(table().schema().findField("name").collation()).hasToString("icu.und-ci");
    spark.sql("INSERT INTO " + TABLE + " VALUES (1, 'Apple'), (2, 'Zebra')");
    assertThat(ids("SELECT id FROM " + TABLE + " WHERE name = 'zebra'")).containsExactly(2L);
  }

  @Test
  public void testInsertWritesCollationBounds() throws Exception {
    createTable();
    spark.sql("INSERT INTO " + TABLE + " VALUES (1, 'Apple'), (2, 'banana'), (3, 'Zebra')");

    Table table = table();
    TableMetadata metadata = ((HasTableOperations) table).operations().current();
    StatsField.CollationValue cv =
        CollationStatsFields.collationValue(metadata.statsFields(), 2, CI, Collations.version(CI));
    assertThat(cv).as("the write created a collation-value field for Spark's ICU").isNotNull();

    DataFile file;
    try (CloseableIterable<FileScanTask> tasks = table.newScan().includeColumnStats().planFiles()) {
      file = Lists.newArrayList(tasks).get(0).file();
    }

    CharSequence byteUpper =
        Conversions.fromByteBuffer(Types.StringType.get(), file.upperBounds().get(2));
    CharSequence collatedUpper =
        Conversions.fromByteBuffer(Types.StringType.get(), file.upperBounds().get(cv.fieldId()));
    assertThat(byteUpper.toString()).isEqualTo("banana");
    assertThat(collatedUpper.toString()).isEqualTo("Zebra");
  }

  @Test
  public void testCollatedQueriesReturnCollatedResults() {
    createTable();
    spark.sql("INSERT INTO " + TABLE + " VALUES (1, 'Apple'), (2, 'banana'), (3, 'Zebra')");
    spark.sql("INSERT INTO " + TABLE + " VALUES (4, 'cherry'), (5, 'date')");

    // 'zebra' sorts after the byte-order upper bound 'banana': byte pruning would lose row 3
    assertThat(ids("SELECT id FROM " + TABLE + " WHERE name = 'zebra'")).containsExactly(3L);
    assertThat(ids("SELECT id FROM " + TABLE + " WHERE name = 'ZEBRA'")).containsExactly(3L);
    assertThat(ids("SELECT id FROM " + TABLE + " WHERE name IN ('DATE', 'apple')"))
        .containsExactly(1L, 5L);
    assertThat(ids("SELECT id FROM " + TABLE + " WHERE name > 'Cherry'")).containsExactly(3L, 5L);
    // prefix predicates are not pushed; Spark evaluates them under the collation (Spark does not
    // support LIKE on ICU collations)
    assertThat(ids("SELECT id FROM " + TABLE + " WHERE startswith(name, 'ZE')"))
        .containsExactly(3L);
  }

  @Test
  public void testCollatedPredicatesArePushedAsCollateTerms() {
    createTable();
    spark.sql("INSERT INTO " + TABLE + " VALUES (1, 'Apple'), (2, 'banana'), (3, 'Zebra')");
    spark.sql("INSERT INTO " + TABLE + " VALUES (4, 'cherry'), (5, 'date')");

    Dataset<Row> df = spark.sql("SELECT id FROM " + TABLE + " WHERE name = 'ZEBRA'");
    assertThat(df.collectAsList()).hasSize(1);
    BatchScanExec scan = scan(df);
    assertThat(scan.scan().description()).contains("collate(");
    // the second file's collation bounds (cherry..date) exclude 'zebra'
    assertThat(scan.metrics().get("resultDataFiles").get().value()).isEqualTo(1L);
  }

  @Test
  public void testAlterCollationIsMetadataOnly() {
    createTable();
    spark.sql("INSERT INTO " + TABLE + " VALUES (1, 'Apple')");
    spark.sql("ALTER TABLE " + TABLE + " ALTER COLUMN name TYPE STRING COLLATE de_AUT");
    assertThat(table().schema().findField("name").collation()).hasToString("icu.de_AT");
    spark.sql("ALTER TABLE " + TABLE + " ALTER COLUMN name TYPE STRING COLLATE UTF8_BINARY");
    assertThat(table().schema().findField("name").collation()).isNull();
    assertThat(ids("SELECT id FROM " + TABLE)).containsExactly(1L);
  }

  @Test
  public void testCannotPartitionByCollatedColumn() {
    assertThatThrownBy(
            () ->
                spark.sql(
                    "CREATE TABLE "
                        + TABLE
                        + " (id BIGINT, name STRING COLLATE en_CI) USING iceberg"
                        + " PARTITIONED BY (name) TBLPROPERTIES ('format-version'='4')"))
        .hasMessageContaining("collated source field name");
  }
}
