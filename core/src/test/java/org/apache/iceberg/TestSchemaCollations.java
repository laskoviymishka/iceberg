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

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.exceptions.ValidationException;
import org.apache.iceberg.inmemory.InMemoryCatalog;
import org.apache.iceberg.types.Types;
import org.apache.iceberg.util.JsonUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class TestSchemaCollations {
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
          optional(3, "tags", Types.ListType.ofOptional(4, Types.StringType.get())),
          optional(
              5,
              "attrs",
              Types.MapType.ofOptional(6, 7, Types.StringType.get(), Types.StringType.get())),
          optional(8, "code", Types.StringType.get()));

  private InMemoryCatalog catalog;

  @BeforeEach
  public void before() {
    this.catalog = new InMemoryCatalog();
    catalog.initialize("mem", Map.of(CatalogProperties.WAREHOUSE_LOCATION, "mem://warehouse"));
    catalog.createNamespace(NS);
  }

  private Table create(Schema schema, PartitionSpec spec, int formatVersion) {
    return catalog
        .buildTable(TableIdentifier.of(NS, "t" + formatVersion), schema)
        .withPartitionSpec(spec)
        .withProperty(TableProperties.FORMAT_VERSION, String.valueOf(formatVersion))
        .create();
  }

  @Test
  public void testJsonRoundTrip() {
    Schema schema =
        new Schema(
            SCHEMA.findField("id"),
            SCHEMA.findField("name"),
            optional(
                3,
                "tags",
                Types.ListType.ofOptional(4, Types.StringType.get())
                    .withElementCollation(CollationName.parse("utf8-rtrim"))),
            optional(
                5,
                "attrs",
                Types.MapType.ofOptional(6, 7, Types.StringType.get(), Types.StringType.get())
                    .withValueCollation(CollationName.parse("icu.de-ci-ai"))));

    String json = SchemaParser.toJson(schema);
    JsonNode node = JsonUtil.parse(json, n -> n);
    assertThat(node.get("fields").get(1).get("collation").asText()).isEqualTo("icu.en_US-ci");
    assertThat(node.get("fields").get(1).get("type").asText()).isEqualTo("string");
    assertThat(node.get("fields").get(2).get("type").get("element-collation").asText())
        .isEqualTo("utf8-rtrim");
    assertThat(node.get("fields").get(3).get("type").get("value-collation").asText())
        .isEqualTo("icu.de-ci-ai");
    assertThat(node.get("fields").get(0).has("collation")).isFalse();

    Schema parsed = SchemaParser.fromJson(json);
    assertThat(parsed.asStruct()).isEqualTo(schema.asStruct());
    assertThat(parsed.sameSchema(schema)).isTrue();
    assertThat(parsed.sameSchema(new Schema(SCHEMA.findField("id")))).isFalse();
  }

  @Test
  public void testJsonRejectsInvalidCollations() {
    String keyCollation =
        "{\"type\":\"struct\",\"fields\":[{\"id\":1,\"name\":\"m\",\"required\":false,\"type\":"
            + "{\"type\":\"map\",\"key-id\":2,\"key\":\"string\",\"value-id\":3,\"value\":\"string\","
            + "\"value-required\":false,\"key-collation\":\"icu.en\"}}]}";
    assertThatThrownBy(() -> SchemaParser.fromJson(keyCollation))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("map keys cannot have a collation");

    String badName =
        "{\"type\":\"struct\",\"fields\":[{\"id\":1,\"name\":\"s\",\"required\":false,"
            + "\"type\":\"string\",\"collation\":\"icu.EN\"}]}";
    assertThatThrownBy(() -> SchemaParser.fromJson(badName))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Invalid collation name: icu.EN");

    String nonString =
        "{\"type\":\"struct\",\"fields\":[{\"id\":1,\"name\":\"i\",\"required\":false,"
            + "\"type\":\"int\",\"collation\":\"icu.en\"}]}";
    assertThatThrownBy(() -> SchemaParser.fromJson(nonString))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("non-string field");
  }

  @Test
  public void testCollationsRequireV4() {
    assertThatThrownBy(() -> create(SCHEMA, PartitionSpec.unpartitioned(), 3))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not supported until v4");

    Table v3 =
        create(
            new Schema(SCHEMA.findField("id"), SCHEMA.findField("code")),
            PartitionSpec.unpartitioned(),
            3);
    assertThatThrownBy(() -> v3.updateSchema().updateColumnCollation("code", "icu.en").commit())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not supported until v4");
  }

  @Test
  public void testUpdateCollationIsMetadataOnly() {
    Table table = create(SCHEMA, PartitionSpec.unpartitioned(), 4);
    assertThat(table.schema().findField("name").collation()).isEqualTo(CI);

    // change, add on a nested element and map value, remove
    table.updateSchema().updateColumnCollation("name", "icu.en_US").commit();
    table
        .updateSchema()
        .updateColumnCollation("tags.element", "icu.de-ci")
        .updateColumnCollation("attrs.value", "utf8-rtrim")
        .updateColumnCollation("code", "icu.fr")
        .commit();

    Schema schema = table.schema();
    assertThat(schema.findField("name").collation()).hasToString("icu.en_US");
    assertThat(schema.findField("name").fieldId()).isEqualTo(2);
    assertThat(schema.findField("tags").type().asListType().elementCollation())
        .hasToString("icu.de-ci");
    assertThat(schema.findField("attrs").type().asMapType().valueCollation())
        .hasToString("utf8-rtrim");
    assertThat(schema.findField("code").collation()).hasToString("icu.fr");

    table.updateSchema().updateColumnCollation("code", null).commit();
    assertThat(table.schema().findField("code").collation()).isNull();
    assertThat(table.schema().findField("code").type()).isEqualTo(Types.StringType.get());

    // the collation survives the metadata round trip through the catalog
    Table reloaded = catalog.loadTable(TableIdentifier.of(NS, "t4"));
    assertThat(reloaded.schema().asStruct()).isEqualTo(table.schema().asStruct());
  }

  @Test
  public void testOtherSchemaChangesKeepCollations() {
    Table table = create(SCHEMA, PartitionSpec.unpartitioned(), 4);
    table
        .updateSchema()
        .updateColumnCollation("tags.element", "icu.de-ci")
        .updateColumnCollation("attrs.value", "icu.de-ci")
        .commit();

    // the drop risk from the spec: unrelated changes must not lose the attribute
    table
        .updateSchema()
        .addColumn("extra", Types.StringType.get())
        .renameColumn("name", "full_name")
        .makeColumnOptional("id")
        .updateColumnDoc("name", "the name")
        .moveFirst("code")
        .commit();

    Schema schema = table.schema();
    assertThat(schema.findField("full_name").collation()).isEqualTo(CI);
    assertThat(schema.findField("tags.element").collation()).hasToString("icu.de-ci");
    assertThat(schema.findField("attrs.value").collation()).hasToString("icu.de-ci");
    assertThat(schema.findField("extra").collation()).isNull();
  }

  @Test
  public void testUpdateCollationValidation() {
    Table table = create(SCHEMA, PartitionSpec.unpartitioned(), 4);
    assertThatThrownBy(() -> table.updateSchema().updateColumnCollation("id", "icu.en"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("non-string column");
    assertThatThrownBy(() -> table.updateSchema().updateColumnCollation("attrs.key", "icu.en"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("map keys cannot have a collation");
    assertThatThrownBy(() -> table.updateSchema().updateColumnCollation("code", "icu.en-cs"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Invalid collation name");
  }

  @Test
  public void testCannotCollatePartitionOrSortSource() {
    Table table = create(SCHEMA, PartitionSpec.builderFor(SCHEMA).bucket("code", 4).build(), 4);
    assertThatThrownBy(() -> table.updateSchema().updateColumnCollation("code", "icu.en"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("source of the current partition spec");

    // collated fields cannot become partition or sort sources later
    assertThatThrownBy(() -> table.updateSpec().addField("name").commit())
        .isInstanceOf(ValidationException.class)
        .hasMessageContaining("collated source field name");
    assertThatThrownBy(() -> table.replaceSortOrder().asc("name").commit())
        .isInstanceOf(ValidationException.class)
        .hasMessageContaining("collated source field name");

    // removing the partition field frees the column for a collation
    table
        .updateSpec()
        .removeField(org.apache.iceberg.expressions.Expressions.bucket("code", 4))
        .commit();
    table.updateSchema().updateColumnCollation("code", "icu.en").commit();
    assertThat(table.schema().findField("code").collation()).hasToString("icu.en");
  }

  @Test
  public void testCannotCollateSortSource() {
    Table table =
        catalog
            .buildTable(TableIdentifier.of(NS, "sorted"), SCHEMA)
            .withSortOrder(SortOrder.builderFor(SCHEMA).asc("code").build())
            .withProperty(TableProperties.FORMAT_VERSION, "4")
            .create();
    assertThatThrownBy(() -> table.updateSchema().updateColumnCollation("code", "icu.en"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("source of the default sort order");
  }

  @Test
  public void testCannotCollateIdentifierField() {
    Schema schema =
        new Schema(
            java.util.List.of(
                required(1, "k", Types.StringType.get()), required(2, "v", Types.StringType.get())),
            java.util.Set.of(1));
    Table table = create(schema, PartitionSpec.unpartitioned(), 4);
    assertThatThrownBy(() -> table.updateSchema().updateColumnCollation("k", "icu.en").commit())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("collated fields");
    assertThatThrownBy(
            () ->
                table
                    .updateSchema()
                    .updateColumnCollation("v", "icu.en")
                    .setIdentifierFields("v")
                    .commit())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("collated fields");
  }
}
