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

import com.ibm.icu.text.Collator;
import com.ibm.icu.text.RuleBasedCollator;
import com.ibm.icu.util.ULocale;
import java.io.Serializable;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.iceberg.relocated.com.google.common.collect.Maps;

/**
 * The {@code icu} provider: the Unicode Collation Algorithm with CLDR locale data, from ICU4J.
 *
 * <p>Modifiers map to collator settings as the spec defines:
 *
 * <ul>
 *   <li>none: tertiary strength, case level off
 *   <li>{@code ci}: secondary strength, case level off
 *   <li>{@code ai}: primary strength, case level on
 *   <li>{@code ci-ai}: primary strength, case level off
 * </ul>
 *
 * ICU4J is not a dependency of iceberg-core; engines provide it. Spark bundles it, so bounds
 * written under Spark use the same collation data Spark compares with.
 */
public class IcuCollationProvider implements CollationProvider {
  private static final Set<String> LANGUAGES =
      Arrays.stream(Collator.getAvailableULocales())
          .map(ULocale::getLanguage)
          .collect(Collectors.toUnmodifiableSet());

  private final Map<CollationName, Collator> prototypes = Maps.newConcurrentMap();

  @Override
  public boolean supports(CollationName collation) {
    // ICU silently falls back to the root collation for unknown locales, so check the language
    return collation.provider() == CollationName.Provider.ICU
        && (collation.isRoot() || LANGUAGES.contains(collation.language()));
  }

  @Override
  public Comparator<CharSequence> comparator(CollationName collation) {
    return new IcuComparator(collation, prototype(collation));
  }

  @Override
  public String version(CollationName collation) {
    return prototype(collation).getVersion().toString();
  }

  private Collator prototype(CollationName collation) {
    return prototypes.computeIfAbsent(collation, IcuCollationProvider::newCollator);
  }

  private static Collator newCollator(CollationName collation) {
    Collator collator = Collator.getInstance(new ULocale(collation.locale()));
    boolean ci = collation.caseInsensitive();
    boolean ai = collation.accentInsensitive();
    if (ai) {
      collator.setStrength(Collator.PRIMARY);
      if (!ci && collator instanceof RuleBasedCollator) {
        ((RuleBasedCollator) collator).setCaseLevel(true);
      }
    } else if (ci) {
      collator.setStrength(Collator.SECONDARY);
    } else {
      collator.setStrength(Collator.TERTIARY);
    }

    return collator.freeze();
  }

  /** Clones the frozen prototype per thread: a shared frozen collator serializes callers. */
  private static class IcuComparator implements Comparator<CharSequence>, Serializable {
    private final CollationName collation;
    private final transient Collator prototype;
    private transient ThreadLocal<Collator> collators;

    private IcuComparator(CollationName collation, Collator prototype) {
      this.collation = collation;
      this.prototype = prototype;
    }

    private Collator collator() {
      if (collators == null) {
        Collator source = prototype != null ? prototype : newCollator(collation);
        this.collators = ThreadLocal.withInitial(() -> source.cloneAsThawed().freeze());
      }

      return collators.get();
    }

    @Override
    public int compare(CharSequence left, CharSequence right) {
      CollationName.Trim trim = collation.trim();
      return collator().compare(trim.apply(left.toString()), trim.apply(right.toString()));
    }
  }
}
