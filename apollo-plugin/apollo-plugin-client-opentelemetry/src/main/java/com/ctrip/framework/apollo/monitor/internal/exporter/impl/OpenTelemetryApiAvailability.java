/*
 * Copyright 2022 Apollo Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */
package com.ctrip.framework.apollo.monitor.internal.exporter.impl;

/**
 * Checks whether the OpenTelemetry API is on the classpath.
 *
 * <p>The class deliberately does not reference an OpenTelemetry type in its signature or in a
 * static initializer: loading it would then fail for exactly the reason this check is supposed to
 * detect. The type is therefore resolved by name at runtime.
 *
 * <p>It is a top level class on purpose. A nested class would be loaded by the same loader as the
 * exporter, which is what makes the check meaningful, but a nested class referenced from its
 * outer class can raise an {@link IllegalAccessError} when the outer class was defined by a
 * different class loader.
 */
final class OpenTelemetryApiAvailability {

  private static final String GLOBAL_CLASS = "io.opentelemetry.api.GlobalOpenTelemetry";

  private static final Boolean AVAILABLE = detect();

  private OpenTelemetryApiAvailability() {}

  static boolean isAvailable() {
    return AVAILABLE;
  }

  private static Boolean detect() {
    try {
      Class.forName(GLOBAL_CLASS, false, OpenTelemetryApiAvailability.class.getClassLoader());
      return Boolean.TRUE;
    } catch (Throwable t) {
      return Boolean.FALSE;
    }
  }
}
