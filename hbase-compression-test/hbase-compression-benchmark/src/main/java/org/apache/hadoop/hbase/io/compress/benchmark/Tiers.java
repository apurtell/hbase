/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.hadoop.hbase.io.compress.benchmark;

import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The implementation tier of the Java codecs, a benchmark parameter. Each JMH fork is a fresh JVM,
 * so setup can force the tier before any codec class is initialized.
 */
@InterfaceAudience.Private
final class Tiers {

  /** The parameter value that leaves the tier to the JVM: the highest it supports. */
  static final String DEFAULT = "default";

  private Tiers() {
  }

  /**
   * Forces the given tier, unless it is {@link #DEFAULT}, and checks that the Java codecs use it.
   * Call first in setup, before any Java codec class is initialized.
   */
  static void force(String tier) {
    if (DEFAULT.equals(tier)) {
      return;
    }
    System.setProperty(Tier.PROPERTY, tier);
    if (Tier.selected() != Integer.parseInt(tier)) {
      throw new IllegalStateException("Cannot use tier " + tier + " of the Java codecs: tier "
        + Tier.selected() + " was selected on Java " + Tier.runtimeVersion());
    }
  }
}
