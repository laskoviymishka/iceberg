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
package org.apache.iceberg.spark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.iceberg.Schema;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.expressions.Expression;
import org.apache.iceberg.types.Types;
import org.apache.spark.sql.connector.expressions.FieldReference;
import org.apache.spark.sql.connector.expressions.LiteralValue;
import org.apache.spark.sql.connector.expressions.filter.Predicate;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.StringType$;
import org.apache.spark.unsafe.types.UTF8String;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

public class TestSparkCollations {
  private static DataType spark(String name) {
    return StringType$.MODULE$.apply(name);
  }

  @ParameterizedTest
  @CsvSource({
    "UTF8_BINARY_RTRIM, utf8-rtrim",
    "en, icu.en",
    "en_CI, icu.en-ci",
    "en_CI_AI, icu.en-ci-ai",
    "en_AI, icu.en-ai",
    "de_AUT_CI, icu.de_AT-ci",
    "sv_RTRIM, icu.sv-rtrim",
    "en_CS_AS, icu.en",
    "UNICODE, icu.und",
    "UNICODE_CI_AI, icu.und-ci-ai",
    "sr_Cyrl_SRB, icu.sr_Cyrl_RS"
  })
  public void testSparkToIceberg(String sparkName, String icebergName) {
    assertThat(SparkCollations.toIceberg(spark(sparkName))).hasToString(icebergName);
  }

  @ParameterizedTest
  @CsvSource({
    "icu.en-ci, en_CI",
    "icu.en-ci-ai, en_CI_AI",
    "icu.de_AT-ci, de_AUT_CI",
    "icu.sv-rtrim, sv_RTRIM",
    "utf8-rtrim, UTF8_BINARY_RTRIM",
    // regions without their own collation data use the language's collation
    "icu.de_DE-ci, de_CI",
    // Spark has no left or both-sides trimming: read as UTF-8 strings
    "icu.en-trim, UTF8_BINARY",
    "utf8-ltrim, UTF8_BINARY",
    "icu.und-ci, UNICODE_CI",
    "icu.sr_Cyrl_RS, sr_Cyrl_SRB"
  })
  public void testIcebergToSpark(String icebergName, String sparkName) {
    assertThat(SparkCollations.toSpark(CollationName.parse(icebergName)))
        .isEqualTo(spark(sparkName));
  }

  @Test
  public void testUtf8BinaryIsNoCollation() {
    assertThat(SparkCollations.toIceberg(StringType$.MODULE$)).isNull();
    assertThat(SparkCollations.toSpark(null)).isEqualTo(StringType$.MODULE$);
    assertThat(SparkCollations.toSpark(CollationName.parse("utf8"))).isEqualTo(StringType$.MODULE$);
  }

  @Test
  public void testCollationsWithoutIcebergNames() {
    assertThatThrownBy(() -> SparkCollations.toIceberg(spark("UTF8_LCASE")))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("Spark-specific");
  }

  @Test
  public void testSchemaConversionRoundTrip() {
    Schema schema =
        new Schema(
            Types.NestedField.optional("name")
                .withId(1)
                .ofType(Types.StringType.get())
                .withCollation("icu.en-ci")
                .build(),
            Types.NestedField.optional(
                2,
                "tags",
                Types.ListType.ofOptional(3, Types.StringType.get())
                    .withElementCollation(CollationName.parse("icu.sv"))),
            Types.NestedField.optional(
                4,
                "attrs",
                Types.MapType.ofOptional(5, 6, Types.StringType.get(), Types.StringType.get())
                    .withValueCollation(CollationName.parse("utf8-rtrim"))));

    Schema roundTrip = SparkSchemaUtil.convert(schema, SparkSchemaUtil.convert(schema));
    assertThat(roundTrip.asStruct()).isEqualTo(schema.asStruct());
  }

  @Test
  public void testCollatedPredicatesConvertToCollateTerms() {
    LiteralValue<UTF8String> zebra =
        new LiteralValue<>(UTF8String.fromString("zebra"), spark("en_CI"));
    Predicate eq =
        new Predicate(
            "=",
            new org.apache.spark.sql.connector.expressions.Expression[] {
              FieldReference.apply("name"), zebra
            });
    Expression converted = SparkV2Filters.convert(eq);
    assertThat(converted.toString()).contains("collate(", "icu.en-ci", "zebra");

    Predicate startsWith =
        new Predicate(
            "STARTS_WITH",
            new org.apache.spark.sql.connector.expressions.Expression[] {
              FieldReference.apply("name"), zebra
            });
    assertThat(SparkV2Filters.convert(startsWith)).as("prefixes are evaluated by Spark").isNull();

    LiteralValue<UTF8String> lcase =
        new LiteralValue<>(UTF8String.fromString("zebra"), spark("UTF8_LCASE"));
    Predicate unmapped =
        new Predicate(
            "=",
            new org.apache.spark.sql.connector.expressions.Expression[] {
              FieldReference.apply("name"), lcase
            });
    assertThat(SparkV2Filters.convert(unmapped))
        .as("a collated predicate never becomes a byte-order predicate")
        .isNull();
  }
}
