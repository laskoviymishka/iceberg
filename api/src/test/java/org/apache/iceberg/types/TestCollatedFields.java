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
package org.apache.iceberg.types;

import static org.apache.iceberg.types.Types.NestedField.optional;
import static org.apache.iceberg.types.Types.NestedField.required;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.SortOrder;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.exceptions.ValidationException;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableSet;
import org.junit.jupiter.api.Test;

public class TestCollatedFields {
  private static final CollationName CI = CollationName.parse("icu.en_US-ci");
  private static final CollationName DE = CollationName.parse("icu.de_DE");

  private static Schema schema() {
    return new Schema(
        required(1, "id", Types.LongType.get()),
        Types.NestedField.optional("city")
            .withId(2)
            .ofType(Types.StringType.get())
            .withCollation(DE)
            .build(),
        optional(
            3,
            "tags",
            Types.ListType.ofOptional(4, Types.StringType.get()).withElementCollation(CI)),
        optional(
            5,
            "attrs",
            Types.MapType.ofOptional(6, 7, Types.StringType.get(), Types.StringType.get())
                .withValueCollation(CI)),
        optional(
            8,
            "address",
            Types.StructType.of(
                Types.NestedField.optional("street")
                    .withId(9)
                    .ofType(Types.StringType.get())
                    .withCollation(CI)
                    .build())),
        required(10, "code", Types.StringType.get()));
  }

  private static void assertCollationsPreserved(Schema actual) {
    assertThat(actual.findField("city").collation()).isEqualTo(DE);
    assertThat(actual.findField("tags").type().asListType().elementCollation()).isEqualTo(CI);
    assertThat(actual.findField("tags.element").collation()).isEqualTo(CI);
    assertThat(actual.findField("attrs").type().asMapType().valueCollation()).isEqualTo(CI);
    assertThat(actual.findField("attrs.key").collation()).isNull();
    assertThat(actual.findField("address.street").collation()).isEqualTo(CI);
    assertThat(actual.findField("code").collation()).isNull();
  }

  @Test
  public void testCollationIsPartOfFieldIdentity() {
    Types.NestedField plain = optional(1, "s", Types.StringType.get());
    Types.NestedField collated = plain.withCollation(CI);
    assertThat(collated).isNotEqualTo(plain);
    assertThat(collated.type()).isSameAs(plain.type());
    assertThat(collated.withCollation(null)).isEqualTo(plain);
    assertThat(collated.asRequired().collation()).isEqualTo(CI);
    assertThat(Types.NestedField.from(collated).withName("t").build().collation()).isEqualTo(CI);
    assertThat(collated.toString()).contains("collate icu.en_US-ci");
  }

  @Test
  public void testCollationOnlyOnStrings() {
    assertThatThrownBy(
            () ->
                Types.NestedField.optional("x")
                    .withId(1)
                    .ofType(Types.IntegerType.get())
                    .withCollation(CI)
                    .build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("non-string field");
    assertThatThrownBy(
            () -> Types.ListType.ofOptional(1, Types.LongType.get()).withElementCollation(CI))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("non-string field");
  }

  @Test
  public void testMapKeysCannotBeCollated() {
    // map keys are built internally; the only way to reach a collated key is a rebuilt type
    Types.MapType map =
        Types.MapType.ofOptional(1, 2, Types.StringType.get(), Types.StringType.get());
    assertThat(map.withValueCollation(CI).valueCollation()).isEqualTo(CI);
    assertThat(map.field(1).collation()).isNull();
  }

  @Test
  public void testVisitorsKeepCollations() {
    Schema schema = schema();
    assertCollationsPreserved(schema);

    AtomicInteger next = new AtomicInteger(100);
    assertCollationsPreserved(TypeUtil.assignFreshIds(schema, next::incrementAndGet));
    assertCollationsPreserved(TypeUtil.assignIncreasingFreshIds(schema));
    assertCollationsPreserved(
        TypeUtil.reassignIds(TypeUtil.assignFreshIds(schema, next::incrementAndGet), schema));
    assertCollationsPreserved(TypeUtil.reassignDoc(schema, schema));
    assertCollationsPreserved(new Schema(TypeUtil.selectNot(schema, Set.of()).columns()));

    Schema projected = TypeUtil.select(schema, ImmutableSet.of(4, 7, 9));
    assertThat(projected.findField("tags.element").collation()).isEqualTo(CI);
    assertThat(projected.findField("attrs.value").collation()).isEqualTo(CI);
    assertThat(projected.findField("address.street").collation()).isEqualTo(CI);
  }

  @Test
  public void testFormatVersionGate() {
    Schema schema = schema();
    for (int version = 1; version <= 3; version += 1) {
      int formatVersion = version;
      assertThatThrownBy(() -> Schema.checkCompatibility(schema, formatVersion))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("collations (icu.de_DE) are not supported until v4")
          .hasMessageContaining("tags.element");
    }

    Schema.checkCompatibility(schema, 4);
  }

  @Test
  public void testIdentifierFieldBan() {
    assertThatThrownBy(
            () ->
                new Schema(
                    List.of(
                        Types.NestedField.required("k")
                            .withId(1)
                            .ofType(Types.StringType.get())
                            .withCollation(CI)
                            .build()),
                    ImmutableSet.of(1)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("collated fields");
  }

  @Test
  public void testPartitionAndSortBans() {
    Schema schema = schema();
    assertThatThrownBy(() -> PartitionSpec.builderFor(schema).identity("city").build())
        .isInstanceOf(ValidationException.class)
        .hasMessageContaining("Cannot partition by collated source field city");
    assertThatThrownBy(() -> PartitionSpec.builderFor(schema).bucket("address.street", 8).build())
        .isInstanceOf(ValidationException.class)
        .hasMessageContaining("Cannot partition by collated source field street");
    assertThatThrownBy(() -> SortOrder.builderFor(schema).asc("city").build())
        .isInstanceOf(ValidationException.class)
        .hasMessageContaining("Cannot sort by collated source field city");

    // uncollated strings are unaffected
    PartitionSpec.builderFor(schema).identity("code").build();
    SortOrder.builderFor(schema).asc("code").build();
  }
}
