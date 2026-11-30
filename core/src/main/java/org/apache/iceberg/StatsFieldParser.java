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

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.relocated.com.google.common.base.Preconditions;
import org.apache.iceberg.types.Type;
import org.apache.iceberg.util.JsonUtil;

/** JSON serialization for entries of the {@code stats-fields} table metadata list. */
public class StatsFieldParser {
  private static final String FIELD_ID = "field-id";
  private static final String TYPE = "type";
  private static final String DATA_TYPE = "data-type";
  private static final String SOURCE_ID = "source-id";
  private static final String COLLATION = "collation";
  private static final String VERSION = "version";
  private static final String EXPR = "expr";
  private static final String ARGUMENTS = "arguments";
  private static final String FUNCTION = "function";
  private static final String CATALOG = "catalog";
  private static final String IDENTIFIER = "identifier";
  private static final String ICEBERG_FUNCTIONS = "iceberg_functions";
  private static final String APPLY = "apply";
  private static final String REFERENCE = "reference";
  private static final String ID = "id";

  private StatsFieldParser() {}

  public static String toJson(StatsField field) {
    return JsonUtil.generate(gen -> toJson(field, gen), false);
  }

  public static void toJson(StatsField field, JsonGenerator gen) throws IOException {
    if (field instanceof StatsField.Unknown) {
      gen.writeRawValue(((StatsField.Unknown) field).json());
      return;
    }

    gen.writeStartObject();
    gen.writeNumberField(FIELD_ID, field.fieldId());
    gen.writeStringField(TYPE, field.type());

    if (field instanceof StatsField.CollationValue) {
      StatsField.CollationValue collationValue = (StatsField.CollationValue) field;
      gen.writeNumberField(SOURCE_ID, collationValue.sourceId());
      gen.writeStringField(COLLATION, collationValue.collation().toString());
      if (collationValue.version() != null) {
        gen.writeStringField(VERSION, collationValue.version());
      }
    } else if (field instanceof StatsField.CodePoint) {
      StatsField.CodePoint codePoint = (StatsField.CodePoint) field;
      gen.writeFieldName(EXPR);
      writeFunctionOfReference(codePoint.kind().function(), codePoint.sourceId(), gen);
    }

    gen.writeFieldName(DATA_TYPE);
    SchemaParser.toJson(field.dataType(), gen);
    gen.writeEndObject();
  }

  // {"type": "apply", "function": {"catalog": "iceberg_functions", "identifier": [name]},
  //  "arguments": [{"type": "reference", "id": sourceId}]}
  private static void writeFunctionOfReference(String function, int sourceId, JsonGenerator gen)
      throws IOException {
    gen.writeStartObject();
    gen.writeStringField(TYPE, APPLY);
    gen.writeObjectFieldStart(FUNCTION);
    gen.writeStringField(CATALOG, ICEBERG_FUNCTIONS);
    gen.writeArrayFieldStart(IDENTIFIER);
    gen.writeString(function);
    gen.writeEndArray();
    gen.writeEndObject();
    gen.writeArrayFieldStart(ARGUMENTS);
    gen.writeStartObject();
    gen.writeStringField(TYPE, REFERENCE);
    gen.writeNumberField(ID, sourceId);
    gen.writeEndObject();
    gen.writeEndArray();
    gen.writeEndObject();
  }

  public static StatsField fromJson(String json) {
    return JsonUtil.parse(json, StatsFieldParser::fromJson);
  }

  public static StatsField fromJson(JsonNode json) {
    Preconditions.checkArgument(
        json.isObject(), "Cannot parse stats field from non-object: %s", json);
    int fieldId = JsonUtil.getInt(FIELD_ID, json);
    String type = JsonUtil.getString(TYPE, json);
    Type dataType = json.has(DATA_TYPE) ? SchemaParser.typeFromJson(json.get(DATA_TYPE)) : null;

    if (StatsField.COLLATION_VALUE.equals(type)) {
      return StatsField.collationValue(
          fieldId,
          JsonUtil.getInt(SOURCE_ID, json),
          CollationName.parse(JsonUtil.getString(COLLATION, json)),
          JsonUtil.getStringOrNull(VERSION, json));
    }

    if (StatsField.EXPR_VALUE.equals(type) && json.has(EXPR)) {
      StatsField codePoint = parseCodePoint(fieldId, json.get(EXPR));
      if (codePoint != null) {
        return codePoint;
      }
    }

    return new StatsField.Unknown(fieldId, type, dataType, toString(json));
  }

  /** Recognizes {@code [iceberg_functions.]min_code_point(ref(id))} and the max form. */
  private static StatsField parseCodePoint(int fieldId, JsonNode expr) {
    if (!expr.isObject() || !APPLY.equals(JsonUtil.getStringOrNull(TYPE, expr))) {
      return null;
    }

    String function = functionName(expr.get(FUNCTION));
    JsonNode args = expr.get(ARGUMENTS);
    if (function == null || args == null || !args.isArray() || args.size() != 1) {
      return null;
    }

    JsonNode arg = args.get(0);
    if (!arg.isObject() || !REFERENCE.equals(JsonUtil.getStringOrNull(TYPE, arg)) || !arg.has(ID)) {
      return null;
    }

    int sourceId = JsonUtil.getInt(ID, arg);
    if (StatsField.CodePoint.Kind.MIN.function().equals(function)) {
      return StatsField.minCodePoint(fieldId, sourceId);
    } else if (StatsField.CodePoint.Kind.MAX.function().equals(function)) {
      return StatsField.maxCodePoint(fieldId, sourceId);
    }

    return null;
  }

  private static String functionName(JsonNode ref) {
    if (ref == null) {
      return null;
    } else if (ref.isTextual()) {
      return ref.asText();
    }

    JsonNode identifier = ref.isArray() ? ref : ref.get(IDENTIFIER);
    if (ref.isObject()) {
      String catalog = JsonUtil.getStringOrNull(CATALOG, ref);
      if (catalog != null && !ICEBERG_FUNCTIONS.equals(catalog)) {
        return null;
      }
    }

    if (identifier == null || !identifier.isArray() || identifier.size() != 1) {
      return null;
    }

    return identifier.get(0).asText();
  }

  private static String toString(JsonNode json) {
    try {
      return JsonUtil.mapper().writeValueAsString(json);
    } catch (JsonProcessingException e) {
      throw new UncheckedIOException(e);
    }
  }
}
