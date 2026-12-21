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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

public class SimpleOpenTelemetryApolloClientMetricsExporterTest {

  private OpenTelemetryApolloClientMetricsExporter exporter;

  @Before
  public void setUp() {
    exporter = new OpenTelemetryApolloClientMetricsExporter();
    // Note: We don't call doInit() because it requires GlobalOpenTelemetry
    // In a real test environment, you would need to setup OpenTelemetry first
  }

  @Test
  public void testIsSupport() {
    assertTrue(exporter.isSupport("opentelemetry"));
    assertFalse(exporter.isSupport("prometheus"));
    assertFalse(exporter.isSupport("other"));
    assertFalse(exporter.isSupport(null));
  }

  @Test
  public void testResponseWithoutInit() {
    // Even without init, response should return a status message
    String response = exporter.response();
    assertNotNull(response);
    assertTrue(response.contains("OpenTelemetry metrics exporter status"));
  }

  @Test
  public void testRegisterOrUpdateCounterSampleWithoutInit() {
    // This should not throw exception even without init
    String name = "test_counter";
    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");

    exporter.registerOrUpdateCounterSample(name, tags, 1.0);
  }

  @Test
  public void testRegisterOrUpdateGaugeSampleWithoutInit() {
    // This should not throw exception even without init
    String name = "test_gauge";
    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");

    exporter.registerOrUpdateGaugeSample(name, tags, 3.14);
  }

  @Test
  public void testEmptyTags() {
    String name = "test_metric";
    Map<String, String> emptyTags = new HashMap<>();

    exporter.registerOrUpdateCounterSample(name, emptyTags, 1.0);
    exporter.registerOrUpdateGaugeSample(name, emptyTags, 2.0);
  }

  @Test
  public void testNullTags() {
    String name = "test_metric";

    exporter.registerOrUpdateCounterSample(name, null, 1.0);
    exporter.registerOrUpdateGaugeSample(name, null, 2.0);
  }

  @Test
  public void testNullAndEmptyTagsAfterInitialization() {
    // Exercise null and empty tags on an initialized exporter. doInit() does not need an
    // OpenTelemetry SDK, it only prepares the internal maps, so the exporter can be initialized
    // here as well.
    exporter.doInit();

    exporter.registerOrUpdateCounterSample("test_counter", null, 1.0);
    exporter.registerOrUpdateCounterSample("test_counter", new HashMap<>(), 1.0);
    exporter.registerOrUpdateGaugeSample("test_gauge", null, 1.0);
    exporter.registerOrUpdateGaugeSample("test_gauge", new HashMap<>(), 1.0);

    String response = exporter.response();
    assertTrue(response.contains("OpenTelemetry metrics exporter status"));
  }

  /**
   * Reads a stream fully. {@link java.io.InputStream#readAllBytes()} is Java 9 and later, but this
   * module is still built with JDK 8, so the bytes are collected manually.
   */
  private static byte[] readAllBytes(java.io.InputStream in) throws java.io.IOException {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    byte[] buffer = new byte[4096];
    int read;
    while ((read = in.read(buffer)) != -1) {
      out.write(buffer, 0, read);
    }
    return out.toByteArray();
  }

  /**
   * Regression test: the exporter must stay loadable and instantiable when the OpenTelemetry API is
   * absent from the classpath.
   *
   * <p>The exporter factory instantiates every exporter returned by {@code ServiceLoader} before it
   * checks {@code isSupport} against the configured external type. When the Prometheus exporter is
   * selected, no OpenTelemetry API is on the classpath, so class initialization must not touch any
   * {@code io.opentelemetry} type. A static field of an OpenTelemetry metric type would break this,
   * because its initialization forces the type to be loaded.
   */
  @Test
  public void exporterLoadsWithoutTheOpenTelemetryApi() throws Exception {
    final String exporterName = "com.ctrip.framework.apollo.monitor.internal.exporter.impl."
        + "OpenTelemetryApolloClientMetricsExporter";

    // The whole exporter package is loaded child-first, so that the exporter and its helper
    // classes are defined by the isolated loader. Otherwise the parent loader, which already has
    // the classes, would be consulted first and the isolation would have no effect.
    final String exporterPackage = "com.ctrip.framework.apollo.monitor.internal.exporter.impl.";

    ClassLoader withoutOpenTelemetry = new ClassLoader(getClass().getClassLoader()) {
      @Override
      protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (name.startsWith("io.opentelemetry.")) {
          throw new ClassNotFoundException(name);
        }
        if (!name.startsWith(exporterPackage)) {
          return super.loadClass(name, resolve);
        }
        synchronized (getClassLoadingLock(name)) {
          Class<?> loaded = findLoadedClass(name);
          if (loaded == null) {
            byte[] bytes;
            try (java.io.InputStream in = getClass().getClassLoader()
                .getResourceAsStream(name.replace('.', '/') + ".class")) {
              if (in == null) {
                throw new ClassNotFoundException(name);
              }
              bytes = readAllBytes(in);
            } catch (java.io.IOException e) {
              throw new ClassNotFoundException(name, e);
            }
            loaded = defineClass(name, bytes, 0, bytes.length);
          }
          if (resolve) {
            resolveClass(loaded);
          }
          return loaded;
        }
      }
    };

    // Sanity check: the isolated loader really does hide the OpenTelemetry API.
    try {
      Class.forName("io.opentelemetry.api.metrics.ObservableDoubleGauge", false,
          withoutOpenTelemetry);
      fail("the isolated loader is expected to hide the OpenTelemetry API");
    } catch (ClassNotFoundException expected) {
      // expected
    }

    Class<?> exporterClass = Class.forName(exporterName, true, withoutOpenTelemetry);
    assertTrue("the exporter must be defined by the isolated loader",
        exporterClass.getClassLoader() == withoutOpenTelemetry);

    Object instance = exporterClass.getDeclaredConstructor().newInstance();

    // The initialization detects the missing API and disables the exporter.
    java.lang.reflect.Method doInit = exporterClass.getMethod("doInit");
    doInit.invoke(instance);

    java.lang.reflect.Method isSupport = exporterClass.getMethod("isSupport", String.class);
    assertTrue("isSupport must work without the OpenTelemetry API",
        (Boolean) isSupport.invoke(instance, "opentelemetry"));
    assertFalse("another exporter must not be claimed",
        (Boolean) isSupport.invoke(instance, "prometheus"));

    // The collection thread must not fail either. Building the attributes of a sample touches an
    // OpenTelemetry type, so the sample methods have to detect the missing API before that and
    // disable the exporter instead of raising a NoClassDefFoundError on every tick.
    java.lang.reflect.Field disabledField = exporterClass.getDeclaredField("disabled");
    disabledField.setAccessible(true);

    java.lang.reflect.Method registerCounter = exporterClass
        .getMethod("registerOrUpdateCounterSample", String.class, Map.class, double.class);
    java.lang.reflect.Method registerGauge = exporterClass.getMethod("registerOrUpdateGaugeSample",
        String.class, Map.class, double.class);

    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");
    try {
      registerCounter.invoke(instance, "apollo_client_exception_num", tags, 1.0);
      registerGauge.invoke(instance, "apollo_client_namespace_item_num", tags, 1.0);
    } catch (java.lang.reflect.InvocationTargetException e) {
      fail("the sample methods must not fail without the OpenTelemetry API, but got "
          + e.getCause());
    }

    // The sample methods must also work on an instance that was never initialized, because the
    // factory instantiates every exporter before it checks isSupport.
    Class<?> freshExporterClass = Class.forName(exporterName, true, withoutOpenTelemetry);
    Object freshInstance = freshExporterClass.getDeclaredConstructor().newInstance();
    java.lang.reflect.Method freshCounter = freshExporterClass
        .getMethod("registerOrUpdateCounterSample", String.class, Map.class, double.class);
    java.lang.reflect.Method freshGauge = freshExporterClass
        .getMethod("registerOrUpdateGaugeSample", String.class, Map.class, double.class);
    try {
      freshCounter.invoke(freshInstance, "apollo_client_exception_num", tags, 1.0);
      freshGauge.invoke(freshInstance, "apollo_client_namespace_item_num", tags, 1.0);
    } catch (java.lang.reflect.InvocationTargetException e) {
      fail(
          "the sample methods must not fail on an uninitialized exporter, but got " + e.getCause());
    }

    // The exporter must have disabled itself: without the OpenTelemetry API it cannot export
    // anything, and the collection thread must not drain the listeners, because the samples
    // could not be exported and would be lost.
    assertTrue("the exporter must disable itself when the OpenTelemetry API is missing",
        (Boolean) disabledField.get(instance));

    // The status must report that the exporter is not initialized rather than throwing.
    java.lang.reflect.Method response = exporterClass.getMethod("response");
    assertNotNull("the status must be readable without the OpenTelemetry API",
        response.invoke(instance));
  }
}
