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
package org.apache.iceberg.expressions;

import java.util.Comparator;
import org.apache.iceberg.StructLike;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.collation.Collations;
import org.apache.iceberg.types.Type;

/**
 * A bound {@link UnboundCollate collate} term: the source string field's value, compared under a
 * collation.
 */
public class BoundCollate<T> implements BoundTerm<T> {
  private final BoundReference<T> ref;
  private final CollationName collation;
  private transient volatile Comparator<T> comparator = null;

  BoundCollate(BoundReference<T> ref, CollationName collation) {
    this.ref = ref;
    this.collation = collation;
  }

  @Override
  public BoundReference<T> ref() {
    return ref;
  }

  public CollationName collation() {
    return collation;
  }

  /** Whether this term's collation is the source field's own collation. */
  public boolean isFieldCollation() {
    return collation.equals(ref.field().collation());
  }

  @Override
  public Type type() {
    return ref.type();
  }

  @Override
  @SuppressWarnings("unchecked")
  public Comparator<T> comparator() {
    if (comparator == null) {
      this.comparator = (Comparator<T>) Collations.comparator(collation);
    }

    return comparator;
  }

  @Override
  public T eval(StructLike struct) {
    // collations change comparison only, not values
    return ref.eval(struct);
  }

  @Override
  public boolean isEquivalentTo(BoundTerm<?> other) {
    if (other instanceof BoundCollate) {
      BoundCollate<?> that = (BoundCollate<?>) other;
      return ref.isEquivalentTo(that.ref) && collation.equals(that.collation);
    }

    return false;
  }

  /** Returns a literal that compares under this term's collation. */
  Literal<T> collated(Literal<T> literal) {
    return new CollatedLiteral<>(literal, collation);
  }

  @Override
  public String toString() {
    return "collate(" + ref + ", " + collation + ")";
  }
}
