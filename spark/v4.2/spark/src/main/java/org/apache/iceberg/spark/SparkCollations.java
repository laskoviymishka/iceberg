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

import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.relocated.com.google.common.base.Splitter;
import org.apache.iceberg.relocated.com.google.common.collect.Maps;
import org.apache.spark.sql.catalyst.util.CollationFactory;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.StringType;
import org.apache.spark.sql.types.StringType$;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Maps between Spark collations and Iceberg collation names.
 *
 * <p>Spark names collations {@code <locale>[_CI][_AI][_RTRIM]} with ISO 3166 alpha-3 regions (for
 * example {@code de_DEU_CI_AI}); Iceberg names them {@code icu.<locale>[-ci][-ai][-rtrim]} with
 * alpha-2 regions ({@code icu.de_DE-ci-ai}). Spark's root collation {@code UNICODE} is {@code
 * icu.und}. {@code UTF8_LCASE} has no Iceberg name: it is a Spark-specific provider.
 *
 * <p>Some Iceberg collations have no Spark collation: {@code -ltrim} and {@code -trim}. Spark reads
 * those columns as UTF-8 strings, which the spec allows for readers that do not support a
 * collation.
 */
public class SparkCollations {
  private static final Logger LOG = LoggerFactory.getLogger(SparkCollations.class);

  private static final Map<String, String> ALPHA3_TO_ALPHA2 = Maps.newHashMap();
  private static final Map<String, String> ALPHA2_TO_ALPHA3 = Maps.newHashMap();

  static {
    for (String alpha2 : Locale.getISOCountries()) {
      try {
        String alpha3 = new Locale("", alpha2).getISO3Country();
        ALPHA3_TO_ALPHA2.put(alpha3, alpha2);
        ALPHA2_TO_ALPHA3.put(alpha2, alpha3);
      } catch (MissingResourceException e) {
        // no alpha-3 code for this region
      }
    }
  }

  private SparkCollations() {}

  /** Whether a Spark type is a string with a non-default collation. */
  public static boolean isCollated(DataType type) {
    return type instanceof StringType
        && ((StringType) type).collationId() != CollationFactory.UTF8_BINARY_COLLATION_ID;
  }

  /**
   * Returns the Iceberg collation of a Spark string type, or null for {@code UTF8_BINARY}.
   *
   * @throws UnsupportedOperationException if the Spark collation has no Iceberg name
   */
  public static CollationName toIceberg(DataType type) {
    if (!isCollated(type)) {
      return null;
    }

    CollationFactory.Collation collation =
        CollationFactory.fetchCollation(((StringType) type).collationId());
    return toIceberg(collation.collationName, collation.provider);
  }

  @SuppressWarnings("checkstyle:CyclomaticComplexity")
  static CollationName toIceberg(String sparkName, String provider) {
    String name = sparkName.toUpperCase(Locale.ROOT);
    CollationName.Trim trim = CollationName.Trim.NONE;
    if (name.endsWith("_RTRIM")) {
      trim = CollationName.Trim.RTRIM;
      name = name.substring(0, name.length() - "_RTRIM".length());
    }

    if (CollationFactory.PROVIDER_SPARK.equals(provider)) {
      if ("UTF8_BINARY".equals(name)) {
        return CollationName.utf8(trim);
      }

      throw unsupported(sparkName, "Spark-specific collations have no Iceberg equivalent");
    }

    // icu: <language>[_<Script>][_<REGION3>][_CS|_CI][_AS|_AI]
    String[] parts = Splitter.on('_').splitToList(sparkName).toArray(new String[0]);
    boolean ci = false;
    boolean ai = false;
    int localeParts = parts.length - (trim != CollationName.Trim.NONE ? 1 : 0);
    while (localeParts > 1) {
      String modifier = parts[localeParts - 1].toUpperCase(Locale.ROOT);
      if ("CI".equals(modifier)) {
        ci = true;
      } else if ("AI".equals(modifier)) {
        ai = true;
      } else if (!"CS".equals(modifier) && !"AS".equals(modifier)) {
        break;
      }

      localeParts -= 1;
    }

    if (localeParts == 1 && "UNICODE".equalsIgnoreCase(parts[0])) {
      return CollationName.icu(CollationName.ROOT_LANGUAGE, null, ci, ai, trim);
    }

    // <language>[_<Script>][_<REGION3>]
    String language = parts[0].toLowerCase(Locale.ROOT);
    String script = null;
    String region = null;
    for (int i = 1; i < localeParts; i += 1) {
      if (i == 1 && parts[i].length() == 4) {
        script =
            parts[i].substring(0, 1).toUpperCase(Locale.ROOT)
                + parts[i].substring(1).toLowerCase(Locale.ROOT);
      } else if (i == localeParts - 1 && region == null) {
        region = ALPHA3_TO_ALPHA2.get(parts[i].toUpperCase(Locale.ROOT));
        if (region == null) {
          throw unsupported(sparkName, "unknown region " + parts[i]);
        }
      } else {
        throw unsupported(sparkName, "unrecognized locale");
      }
    }

    try {
      return CollationName.icu(language, script, region, ci, ai, trim);
    } catch (IllegalArgumentException e) {
      throw unsupported(sparkName, e.getMessage());
    }
  }

  private static UnsupportedOperationException unsupported(String sparkName, String reason) {
    return new UnsupportedOperationException(
        String.format(
            Locale.ROOT,
            "Cannot store Spark collation %s in an Iceberg table: %s",
            sparkName,
            reason));
  }

  /**
   * Returns the Spark string type for an Iceberg collation. Collations Spark cannot express are
   * read as {@code UTF8_BINARY} strings.
   */
  public static DataType toSpark(CollationName collation) {
    if (collation == null || collation.isByteOrder()) {
      return StringType$.MODULE$;
    }

    String sparkName = sparkName(collation);
    if (sparkName == null) {
      LOG.warn("Spark does not support collation {}; reading values as UTF-8 strings", collation);
      return StringType$.MODULE$;
    }

    try {
      return StringType$.MODULE$.apply(sparkName);
    } catch (Exception e) { // Spark throws SparkException, which Scala does not declare
      // Spark lists only locales with their own collation data (de, de_AUT, but not de_DE); a
      // region without a tailoring uses its language's collation, as ICU's fallback does
      if (collation.region() != null) {
        String withoutRegion =
            sparkName(
                CollationName.icu(
                    collation.language(),
                    collation.script(),
                    null,
                    collation.caseInsensitive(),
                    collation.accentInsensitive(),
                    collation.trim()));
        try {
          return StringType$.MODULE$.apply(withoutRegion);
        } catch (Exception ignored) {
          // fall through
        }
      }

      LOG.warn(
          "Spark does not support collation {} ({}); reading values as UTF-8 strings",
          collation,
          sparkName);
      return StringType$.MODULE$;
    }
  }

  @SuppressWarnings("checkstyle:CyclomaticComplexity")
  private static String sparkName(CollationName collation) {
    if (collation.trim() == CollationName.Trim.LTRIM
        || collation.trim() == CollationName.Trim.TRIM) {
      return null;
    }

    String suffix = collation.trim() == CollationName.Trim.RTRIM ? "_RTRIM" : "";
    if (collation.provider() == CollationName.Provider.UTF8) {
      return "UTF8_BINARY" + suffix;
    }

    if (collation.isRoot()) {
      StringBuilder root = new StringBuilder("UNICODE");
      if (collation.caseInsensitive()) {
        root.append("_CI");
      }

      if (collation.accentInsensitive()) {
        root.append("_AI");
      }

      return root.append(suffix).toString();
    }

    StringBuilder name = new StringBuilder(collation.language());
    if (collation.script() != null) {
      name.append('_').append(collation.script());
    }

    if (collation.region() != null) {
      String alpha3 = ALPHA2_TO_ALPHA3.get(collation.region());
      if (alpha3 == null) {
        return null;
      }

      name.append('_').append(alpha3);
    }

    if (collation.caseInsensitive()) {
      name.append("_CI");
    }

    if (collation.accentInsensitive()) {
      name.append("_AI");
    }

    return name.append(suffix).toString();
  }
}
