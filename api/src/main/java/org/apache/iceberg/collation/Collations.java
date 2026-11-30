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
package org.apache.iceberg.collation;

import java.util.Comparator;
import org.apache.iceberg.relocated.com.google.common.base.Preconditions;
import org.apache.iceberg.types.Comparators;

/**
 * Process-wide access to collation comparators.
 *
 * <p>The default provider handles {@code utf8} collations itself and loads the ICU provider from
 * iceberg-core when ICU4J is on the classpath. Engines may install their own provider with {@link
 * #setProvider(CollationProvider)}.
 */
public class Collations {
  private static final String ICU_PROVIDER_CLASS =
      "org.apache.iceberg.collation.IcuCollationProvider";

  private static volatile CollationProvider provider = null;
  private static volatile CollationBoundsReusePolicy reusePolicy =
      CollationBoundsReusePolicy.asciiOnly();

  private Collations() {}

  public static CollationProvider provider() {
    if (provider == null) {
      synchronized (Collations.class) {
        if (provider == null) {
          provider = new DefaultProvider(loadIcu());
        }
      }
    }

    return provider;
  }

  /** Installs a provider, or restores the default provider when {@code newProvider} is null. */
  public static void setProvider(CollationProvider newProvider) {
    synchronized (Collations.class) {
      provider = newProvider;
    }
  }

  /** The policy readers use to decide whether bounds from another version can prune. */
  public static CollationBoundsReusePolicy reusePolicy() {
    return reusePolicy;
  }

  public static void setReusePolicy(CollationBoundsReusePolicy newPolicy) {
    reusePolicy = newPolicy != null ? newPolicy : CollationBoundsReusePolicy.asciiOnly();
  }

  public static boolean isSupported(CollationName collation) {
    return provider().supports(collation);
  }

  public static Comparator<CharSequence> comparator(CollationName collation) {
    Preconditions.checkArgument(
        isSupported(collation),
        "Unsupported collation: %s (is ICU4J on the classpath?)",
        collation);
    return provider().comparator(collation);
  }

  public static String version(CollationName collation) {
    return provider().version(collation);
  }

  private static CollationProvider loadIcu() {
    try {
      return (CollationProvider)
          Class.forName(ICU_PROVIDER_CLASS, true, Collations.class.getClassLoader())
              .getDeclaredConstructor()
              .newInstance();
    } catch (ReflectiveOperationException | LinkageError e) {
      // iceberg-core or ICU4J is missing; only utf8 collations are supported
      return null;
    }
  }

  /** UTF-8 byte order with optional trimming, the {@code utf8} provider. */
  static class Utf8Provider implements CollationProvider {
    @Override
    public boolean supports(CollationName collation) {
      return collation.provider() == CollationName.Provider.UTF8;
    }

    @Override
    public Comparator<CharSequence> comparator(CollationName collation) {
      Comparator<CharSequence> bytes = Comparators.charSequences();
      CollationName.Trim trim = collation.trim();
      if (trim == CollationName.Trim.NONE) {
        return bytes;
      }

      return (left, right) ->
          bytes.compare(trim.apply(left.toString()), trim.apply(right.toString()));
    }

    @Override
    public String version(CollationName collation) {
      return null;
    }
  }

  private static class DefaultProvider implements CollationProvider {
    private final CollationProvider utf8 = new Utf8Provider();
    private final CollationProvider icu;

    private DefaultProvider(CollationProvider icu) {
      this.icu = icu;
    }

    private CollationProvider delegate(CollationName collation) {
      if (utf8.supports(collation)) {
        return utf8;
      } else if (icu != null && icu.supports(collation)) {
        return icu;
      }

      return null;
    }

    @Override
    public boolean supports(CollationName collation) {
      return delegate(collation) != null;
    }

    @Override
    public Comparator<CharSequence> comparator(CollationName collation) {
      CollationProvider delegate = delegate(collation);
      Preconditions.checkArgument(delegate != null, "Unsupported collation: %s", collation);
      return delegate.comparator(collation);
    }

    @Override
    public String version(CollationName collation) {
      CollationProvider delegate = delegate(collation);
      Preconditions.checkArgument(delegate != null, "Unsupported collation: %s", collation);
      return delegate.version(collation);
    }
  }
}
