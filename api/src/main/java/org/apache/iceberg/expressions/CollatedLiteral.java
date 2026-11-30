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

import java.nio.ByteBuffer;
import java.util.Comparator;
import java.util.Objects;
import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.collation.Collations;
import org.apache.iceberg.types.Type;

/**
 * A string literal bound to a {@link BoundCollate} term. Its comparator is the collation's, so
 * evaluators that compare with {@link Literal#comparator()} compare under the collation.
 */
class CollatedLiteral<T> implements Literal<T> {
  private final Literal<T> literal;
  private final CollationName collation;
  private transient volatile Comparator<T> comparator = null;

  CollatedLiteral(Literal<T> literal, CollationName collation) {
    this.literal = literal;
    this.collation = collation;
  }

  @Override
  public T value() {
    return literal.value();
  }

  @Override
  public <X> Literal<X> to(Type type) {
    return literal.to(type);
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
  public ByteBuffer toByteBuffer() {
    return literal.toByteBuffer();
  }

  @Override
  public String toString() {
    return literal.toString();
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    } else if (!(other instanceof CollatedLiteral)) {
      return false;
    }

    return Objects.equals(literal, ((CollatedLiteral<?>) other).literal);
  }

  @Override
  public int hashCode() {
    return literal.hashCode();
  }
}
