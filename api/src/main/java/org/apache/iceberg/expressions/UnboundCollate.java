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

import org.apache.iceberg.collation.CollationName;
import org.apache.iceberg.exceptions.ValidationException;
import org.apache.iceberg.types.Type;
import org.apache.iceberg.types.Types;

/**
 * A string field compared under a collation, for example {@code collate(name, icu.en_US-ci) =
 * 'zebra'}.
 *
 * <p>Iceberg expressions compare strings by UTF-8 bytes. Predicates on this term compare under the
 * collation instead, and prune only with {@code collation-value} bounds, never with the field's
 * byte-order bounds.
 *
 * <p>REF-IMPL: there is no JSON form for this term; it is for in-process planning only.
 */
public class UnboundCollate<T> implements UnboundTerm<T> {
  private final NamedReference<T> ref;
  private final CollationName collation;

  UnboundCollate(NamedReference<T> ref, CollationName collation) {
    this.ref = ref;
    this.collation = collation;
  }

  @Override
  public BoundTerm<T> bind(Types.StructType struct, boolean caseSensitive) {
    BoundReference<T> boundRef = ref.bind(struct, caseSensitive);
    ValidationException.check(
        boundRef.type().typeId() == Type.TypeID.STRING,
        "Cannot bind collate, not a string: %s: %s",
        boundRef.name(),
        boundRef.type());
    return new BoundCollate<>(boundRef, collation);
  }

  @Override
  public NamedReference<T> ref() {
    return ref;
  }

  public CollationName collation() {
    return collation;
  }

  @Override
  public String toString() {
    return "collate(" + ref + ", " + collation + ")";
  }
}
