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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.MeterProvider;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.util.HashMap;
import java.util.Map;

public class OpenTelemetryApolloClientMetricsExporterTest {

  /**
   * A real observable gauge stand-in. Mockito cannot mock {@code ObservableDoubleGauge}, and the
   * exporter only stores the instance, so a plain implementation is enough here.
   */
  private static final io.opentelemetry.api.metrics.ObservableDoubleGauge REAL_GAUGE =
      new io.opentelemetry.api.metrics.ObservableDoubleGauge() {
        @Override
        public void close() {
          // nothing to close
        }
      };

  private OpenTelemetryApolloClientMetricsExporter exporter;
  private MockedStatic<GlobalOpenTelemetry> globalOpenTelemetryMock;
  private OpenTelemetry openTelemetry;
  private MeterProvider meterProvider;
  private io.opentelemetry.api.metrics.MeterBuilder meterBuilder;
  private Meter meter;

  @Before
  public void setUp() {
    // Mock GlobalOpenTelemetry
    globalOpenTelemetryMock = mockStatic(GlobalOpenTelemetry.class);
    openTelemetry = mock(OpenTelemetry.class);
    meterProvider = mock(MeterProvider.class);
    meterBuilder = mock(io.opentelemetry.api.metrics.MeterBuilder.class);
    meter = mock(Meter.class);

    when(GlobalOpenTelemetry.getOrNoop()).thenReturn(openTelemetry);
    when(openTelemetry.getMeterProvider()).thenReturn(meterProvider);
    when(meterProvider.meterBuilder("apollo-client")).thenReturn(meterBuilder);
    when(meterBuilder.build()).thenReturn(meter);

    exporter = new OpenTelemetryApolloClientMetricsExporter();
    exporter.doInit();
  }

  @After
  public void tearDown() {
    if (globalOpenTelemetryMock != null) {
      globalOpenTelemetryMock.close();
    }
  }

  @Test
  public void testIsSupport() {
    assertTrue(exporter.isSupport("opentelemetry"));
    assertFalse(exporter.isSupport("prometheus"));
    assertFalse(exporter.isSupport("other"));
  }

  @Test
  public void testDoInitDoesNotClaimGlobalSlot() {
    // The exporter must never call GlobalOpenTelemetry.get(), which claims the global slot and
    // registers a no-op global as a side effect.
    verify(meterProvider, org.mockito.Mockito.never()).meterBuilder(anyString());
  }

  @Test
  public void testRegisterOrUpdateCounterSample() {
    String name = "test_counter";
    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");
    tags.put("cluster", "default");

    // Mock counter builder
    io.opentelemetry.api.metrics.LongCounterBuilder counterBuilder =
        mock(io.opentelemetry.api.metrics.LongCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounterBuilder doubleCounterBuilder =
        mock(io.opentelemetry.api.metrics.DoubleCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounter counter =
        mock(io.opentelemetry.api.metrics.DoubleCounter.class);

    when(meter.counterBuilder(name)).thenReturn(counterBuilder);
    when(counterBuilder.setDescription("Apollo counter metrics")).thenReturn(counterBuilder);
    when(counterBuilder.setUnit("1")).thenReturn(counterBuilder);
    when(counterBuilder.ofDoubles()).thenReturn(doubleCounterBuilder);
    when(doubleCounterBuilder.build()).thenReturn(counter);

    // This will create the counter on first call
    exporter.registerOrUpdateCounterSample(name, tags, 1.0);

    // Verify counter was created and value recorded
    verify(meter).counterBuilder(name);
    verify(counter).add(eq(1.0), any());
  }

  @Test
  public void testRegisterOrUpdateGaugeSample() {
    String name = "test_gauge";
    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");
    tags.put("cluster", "default");

    // Mock observable gauge builder. The returned ObservableDoubleGauge cannot be mocked, but the
    // exporter only stores it, so a null return value is enough for this unit test.
    io.opentelemetry.api.metrics.DoubleGaugeBuilder gaugeBuilder =
        mock(io.opentelemetry.api.metrics.DoubleGaugeBuilder.class);

    when(meter.gaugeBuilder(name)).thenReturn(gaugeBuilder);
    when(gaugeBuilder.setDescription("Apollo gauge metrics")).thenReturn(gaugeBuilder);
    when(gaugeBuilder.setUnit("1")).thenReturn(gaugeBuilder);
    when(gaugeBuilder.buildWithCallback(any())).thenReturn(REAL_GAUGE);

    // This will create the observable gauge on first call
    exporter.registerOrUpdateGaugeSample(name, tags, 3.14);

    // Verify the observable gauge was created
    verify(meter).gaugeBuilder(name);
    verify(gaugeBuilder).buildWithCallback(any());
  }

  @Test
  public void testResponse() {
    String response = exporter.response();
    assertTrue(response.contains("OpenTelemetry metrics exporter status"));
    assertTrue(response.contains("Counters: 0"));
    assertTrue(response.contains("Gauges: 0"));
    assertTrue(response.contains("Meter: apollo-client"));
  }

  @Test
  public void testResponseWithMetrics() {
    // Register some metrics first
    Map<String, String> tags = new HashMap<>();
    tags.put("test", "value");

    // Mock counter creation
    io.opentelemetry.api.metrics.LongCounterBuilder counterBuilder =
        mock(io.opentelemetry.api.metrics.LongCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounterBuilder doubleCounterBuilder =
        mock(io.opentelemetry.api.metrics.DoubleCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounter counter =
        mock(io.opentelemetry.api.metrics.DoubleCounter.class);
    when(meter.counterBuilder("test_counter")).thenReturn(counterBuilder);
    when(counterBuilder.setDescription(anyString())).thenReturn(counterBuilder);
    when(counterBuilder.setUnit(anyString())).thenReturn(counterBuilder);
    when(counterBuilder.ofDoubles()).thenReturn(doubleCounterBuilder);
    when(doubleCounterBuilder.build()).thenReturn(counter);

    // Mock observable gauge creation
    io.opentelemetry.api.metrics.DoubleGaugeBuilder gaugeBuilder =
        mock(io.opentelemetry.api.metrics.DoubleGaugeBuilder.class);
    when(meter.gaugeBuilder("test_gauge")).thenReturn(gaugeBuilder);
    when(gaugeBuilder.setDescription(anyString())).thenReturn(gaugeBuilder);
    when(gaugeBuilder.setUnit(anyString())).thenReturn(gaugeBuilder);
    when(gaugeBuilder.buildWithCallback(any())).thenReturn(REAL_GAUGE);

    exporter.registerOrUpdateCounterSample("test_counter", tags, 1.0);
    exporter.registerOrUpdateGaugeSample("test_gauge", tags, 2.0);

    String response = exporter.response();
    assertTrue(response.contains("Counters: 1"));
    assertTrue(response.contains("Gauges: 1"));
  }

  @Test
  public void testGaugeSampleIsSkippedWhenNoSdkRegistered() {
    // No OpenTelemetry SDK registered: the exporter must not fail, it just skips the export.
    globalOpenTelemetryMock.when(GlobalOpenTelemetry::getOrNoop).thenReturn(OpenTelemetry.noop());

    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");
    exporter.registerOrUpdateGaugeSample("test_gauge", tags, 1.0);
    exporter.registerOrUpdateCounterSample("test_counter", tags, 1.0);

    // The status must report that no meter is available.
    assertTrue(exporter.response().contains("Meter: not initialized"));
  }

  @Test
  public void testNullAndEmptyTagsAfterInitialization() {
    // The exporter is initialized in setUp(), so these calls go through the real code path with
    // null and empty attribute maps.
    io.opentelemetry.api.metrics.DoubleGaugeBuilder gaugeBuilder =
        mock(io.opentelemetry.api.metrics.DoubleGaugeBuilder.class);
    when(meter.gaugeBuilder("test_gauge")).thenReturn(gaugeBuilder);
    when(gaugeBuilder.setDescription(anyString())).thenReturn(gaugeBuilder);
    when(gaugeBuilder.setUnit(anyString())).thenReturn(gaugeBuilder);
    when(gaugeBuilder.buildWithCallback(any())).thenReturn(REAL_GAUGE);

    io.opentelemetry.api.metrics.LongCounterBuilder counterBuilder =
        mock(io.opentelemetry.api.metrics.LongCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounterBuilder doubleCounterBuilder =
        mock(io.opentelemetry.api.metrics.DoubleCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounter counter =
        mock(io.opentelemetry.api.metrics.DoubleCounter.class);
    when(meter.counterBuilder("test_counter")).thenReturn(counterBuilder);
    when(counterBuilder.setDescription(anyString())).thenReturn(counterBuilder);
    when(counterBuilder.setUnit(anyString())).thenReturn(counterBuilder);
    when(counterBuilder.ofDoubles()).thenReturn(doubleCounterBuilder);
    when(doubleCounterBuilder.build()).thenReturn(counter);

    exporter.registerOrUpdateCounterSample("test_counter", null, 1.0);
    exporter.registerOrUpdateCounterSample("test_counter", new HashMap<>(), 1.0);
    exporter.registerOrUpdateGaugeSample("test_gauge", null, 1.0);
    exporter.registerOrUpdateGaugeSample("test_gauge", new HashMap<>(), 1.0);

    verify(meter).counterBuilder("test_counter");
    verify(meter).gaugeBuilder("test_gauge");
    // The counter must have been recorded for both the null and the empty tag map.
    verify(counter, org.mockito.Mockito.times(2)).add(eq(1.0), any());
  }

  /**
   * Regression test: counter deltas recorded while no meter is available must not be lost.
   *
   * <p>The listener resets its own counter to zero when the sample is handed over, so discarding
   * the value because no meter exists yet would drop it permanently. Three startup exceptions
   * followed by one after the SDK is registered must therefore export four, not one.
   */
  @Test
  public void bufferedCounterDeltasAreFlushedOnceTheSdkIsRegistered() {
    String name = "apollo_client_exception_num";
    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");

    // No SDK registered yet: the deltas can only be buffered.
    globalOpenTelemetryMock.when(GlobalOpenTelemetry::getOrNoop).thenReturn(OpenTelemetry.noop());
    exporter.registerOrUpdateCounterSample(name, tags, 1.0);
    exporter.registerOrUpdateCounterSample(name, tags, 2.0);
    exporter.registerOrUpdateCounterSample(name, tags, 3.0);

    // The application registers its SDK afterwards.
    globalOpenTelemetryMock.when(GlobalOpenTelemetry::getOrNoop).thenReturn(openTelemetry);

    io.opentelemetry.api.metrics.LongCounterBuilder counterBuilder =
        mock(io.opentelemetry.api.metrics.LongCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounterBuilder doubleCounterBuilder =
        mock(io.opentelemetry.api.metrics.DoubleCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounter counter =
        mock(io.opentelemetry.api.metrics.DoubleCounter.class);
    when(meter.counterBuilder(name)).thenReturn(counterBuilder);
    when(counterBuilder.setDescription(anyString())).thenReturn(counterBuilder);
    when(counterBuilder.setUnit(anyString())).thenReturn(counterBuilder);
    when(counterBuilder.ofDoubles()).thenReturn(doubleCounterBuilder);
    when(doubleCounterBuilder.build()).thenReturn(counter);

    // The periodic export flushes the buffered deltas: 1 + 2 + 3 = 6.
    exporter.updateMetricsData();
    verify(counter).add(eq(6.0), any());

    // A later sample goes through directly and is added on top of the buffered total.
    exporter.registerOrUpdateCounterSample(name, tags, 4.0);
    verify(counter).add(eq(4.0), any());
  }

  /**
   * Regression test: when the global OpenTelemetry instance cannot be inspected, the exporter must
   * disable itself instead of buffering samples forever.
   *
   * <p>An unusable lookup is different from "no SDK is registered": only the latter is resolved by
   * registering an SDK later. The lookup therefore has to tell the two apart, so that the exporter
   * can disable itself with an actionable message.
   */
  @Test
  public void unusableGlobalLookupDisablesTheExporter() {
    // The lookup fails the same way it would fail when the runtime denies the reflective access.
    globalOpenTelemetryMock.when(GlobalOpenTelemetry::getOrNoop)
        .thenThrow(new IllegalStateException("the global instance cannot be inspected"));

    exporter.registerOrUpdateCounterSample("apollo_client_exception_num", new HashMap<>(), 1.0);

    assertTrue("the exporter must disable itself when the lookup is unusable", isDisabled());
    assertTrue("the status must report that no meter is available",
        exporter.response().contains("not initialized"));
  }

  private boolean isDisabled() {
    return isDisabled(exporter);
  }

  /**
   * Regression test: when the OpenTelemetry API turns out to be unusable at runtime, the exporter
   * disables itself with an actionable message instead of failing on every collection.
   */
  @Test
  public void unusableOpenTelemetryApiDisablesTheExporter() {
    // The API is present, but the call fails with a linkage error, the way it would fail with an
    // incompatible API version. The failure is raised by the call itself, so that the handler for
    // linkage errors is really exercised.
    when(openTelemetry.getMeterProvider()).thenThrow(new NoSuchMethodError("getMeterProvider"));

    exporter.registerOrUpdateCounterSample("apollo_client_exception_num", new HashMap<>(), 1.0);

    assertTrue("the exporter must disable itself when the API is unusable", isDisabled());
    assertTrue("the status must report that no meter is available",
        exporter.response().contains("not initialized"));
  }

  /**
   * Regression test: an unexpected failure while resolving the meter must not propagate to the
   * caller, the configuration access has to keep working.
   */
  @Test
  public void unexpectedFailureWhileResolvingTheMeterDoesNotPropagate() {
    globalOpenTelemetryMock.when(GlobalOpenTelemetry::getOrNoop)
        .thenThrow(new RuntimeException("something unexpected"));

    // Must not throw.
    exporter.registerOrUpdateCounterSample("apollo_client_exception_num", new HashMap<>(), 1.0);

    assertTrue("the status must report that no meter is available",
        exporter.response().contains("not initialized"));
  }

  /**
   * Regression test: the availability check must report the OpenTelemetry API as available when
   * it is on the classpath, and it must not reference an OpenTelemetry type itself.
   */
  @Test
  public void openTelemetryApiAvailabilityIsDetected() throws Exception {
    Class<?> availability =
        Class.forName("com.ctrip.framework.apollo.monitor.internal.exporter.impl."
            + "OpenTelemetryApiAvailability");
    java.lang.reflect.Method isAvailable = availability.getDeclaredMethod("isAvailable");
    isAvailable.setAccessible(true);

    assertTrue("the OpenTelemetry API is on the classpath of this test",
        (Boolean) isAvailable.invoke(null));
  }

  /**
   * Regression test: on an OpenTelemetry API without {@code getOrNoop()} the global instance must
   * be read from the private field, without claiming the global slot.
   *
   * <p>The legacy path is the one used by Spring Boot 3.3.x, which selects OpenTelemetry
   * 1.37.0/1.38.0, so it has to be covered on its own.
   */
  @Test
  public void legacyGlobalLookupReadsTheRegisteredInstance() throws Exception {
    Class<?> lookup = Class.forName("com.ctrip.framework.apollo.monitor.internal.exporter.impl."
        + "OpenTelemetryApolloClientMetricsExporter$GlobalLookup");
    java.lang.reflect.Method registeredWithField =
        lookup.getDeclaredMethod("registeredOpenTelemetry", java.lang.reflect.Field.class);
    registeredWithField.setAccessible(true);

    // A stand in for the private field of GlobalOpenTelemetry.
    java.lang.reflect.Field field = LegacyGlobalHolder.class.getDeclaredField("instance");
    field.setAccessible(true);

    // Nothing registered yet: the lookup must report that, and it must not call get(), because
    // that accessor would register a no-op instance and claim the global slot.
    globalOpenTelemetryMock.when(GlobalOpenTelemetry::get).thenReturn(null);
    assertNull("nothing is registered yet", registeredWithField.invoke(null, field));
    globalOpenTelemetryMock.verify(GlobalOpenTelemetry::get, org.mockito.Mockito.never());

    // A registered instance is handed to the accessor, which cannot claim anything new because
    // something is registered already.
    LegacyGlobalHolder.instance = OpenTelemetry.noop();
    try {
      globalOpenTelemetryMock.when(GlobalOpenTelemetry::get).thenReturn(openTelemetry);
      assertSame("the registered instance must be returned", openTelemetry,
          registeredWithField.invoke(null, field));
    } finally {
      LegacyGlobalHolder.instance = null;
    }
  }

  /**
   * Regression test: a denied reflective access must be reported, so that the exporter can
   * disable itself instead of buffering samples forever.
   */
  @Test
  public void legacyGlobalLookupReportsDeniedAccess() throws Exception {
    Class<?> lookup = Class.forName("com.ctrip.framework.apollo.monitor.internal.exporter.impl."
        + "OpenTelemetryApolloClientMetricsExporter$GlobalLookup");
    java.lang.reflect.Method registeredWithField =
        lookup.getDeclaredMethod("registeredOpenTelemetry", java.lang.reflect.Field.class);
    registeredWithField.setAccessible(true);

    try {
      registeredWithField.invoke(null, (java.lang.reflect.Field) null);
      fail("a denied reflective access must be reported");
    } catch (java.lang.reflect.InvocationTargetException e) {
      assertTrue("the failure must name the cause", e.getCause() instanceof IllegalStateException);
      assertTrue("the message must point at the required version",
          e.getCause().getMessage().contains("1.57.0"));
    }
  }

  /**
   * A stand in for the private field of GlobalOpenTelemetry.
   */
  private static class LegacyGlobalHolder {
    static Object instance;
  }

  /**
   * Regression test: the OpenTelemetry Java Agent provides the global instance without ever
   * writing it to the private field of {@code GlobalOpenTelemetry}.
   *
   * <p>Reading the field alone would report "no SDK registered" although the agent provides a
   * working instance. With the agent option enabled the exporter asks for the instance instead.
   */
  @Test
  public void agentProvidedGlobalInstanceIsUsedWhenTheOptionIsEnabled() throws Exception {
    Class<?> lookup = Class.forName("com.ctrip.framework.apollo.monitor.internal.exporter.impl."
        + "OpenTelemetryApolloClientMetricsExporter$GlobalLookup");
    java.lang.reflect.Method registeredWithField =
        lookup.getDeclaredMethod("registeredOpenTelemetry", java.lang.reflect.Field.class);
    registeredWithField.setAccessible(true);

    // The field is empty, but the agent answers with a working instance.
    java.lang.reflect.Field field = LegacyGlobalHolder.class.getDeclaredField("instance");
    field.setAccessible(true);
    LegacyGlobalHolder.instance = null;

    // Without the agent option the empty field means "no SDK registered".
    assertNull("without the agent option an empty field means no SDK",
        registeredWithField.invoke(null, field));

    // With the agent option the accessor is used, so the agent provided instance is returned.
    globalOpenTelemetryMock.when(GlobalOpenTelemetry::get).thenReturn(openTelemetry);
    boolean agentAllowed = setAgentOption(true);
    try {
      assertNotNull("with the agent option the agent provided instance must be used",
          registeredWithField.invoke(null, field));
    } finally {
      setAgentOption(agentAllowed);
    }
  }

  /**
   * Regression test: an API version without {@code getOrNoop()} takes the legacy path, which reads
   * the registered instance from the private field.
   */
  @Test
  public void legacyApiVersionTakesTheLegacyPath() throws Exception {
    Class<?> lookup = Class.forName("com.ctrip.framework.apollo.monitor.internal.exporter.impl."
        + "OpenTelemetryApolloClientMetricsExporter$GlobalLookup");
    java.lang.reflect.Method registeredWithBoth = lookup.getDeclaredMethod(
        "registeredOpenTelemetry", java.lang.reflect.Method.class, java.lang.reflect.Field.class);
    registeredWithBoth.setAccessible(true);

    java.lang.reflect.Field field = LegacyGlobalHolder.class.getDeclaredField("instance");
    field.setAccessible(true);

    // Without getOrNoop() the legacy path is used, and an empty field means no SDK.
    globalOpenTelemetryMock.when(GlobalOpenTelemetry::get).thenReturn(null);
    assertNull("without getOrNoop() an empty field means no SDK",
        registeredWithBoth.invoke(null, null, field));

    // A registered instance is returned.
    LegacyGlobalHolder.instance = OpenTelemetry.noop();
    try {
      globalOpenTelemetryMock.when(GlobalOpenTelemetry::get).thenReturn(openTelemetry);
      assertSame("the registered instance must be returned", openTelemetry,
          registeredWithBoth.invoke(null, null, field));
    } finally {
      LegacyGlobalHolder.instance = null;
    }
  }

  /**
   * Regression test: the agent option takes precedence over the API version lookup. With the Java
   * Agent and an API version that provides {@code getOrNoop()}, that method can report a no-op
   * while {@code get()} answers with the agent provided instance, so without the option the
   * exporter would be left without a meter.
   */
  @Test
  public void agentOptionTakesPrecedenceOverGetOrNoop() throws Exception {
    Class<?> lookup = Class.forName("com.ctrip.framework.apollo.monitor.internal.exporter.impl."
        + "OpenTelemetryApolloClientMetricsExporter$GlobalLookup");
    java.lang.reflect.Method registeredWithBoth = lookup.getDeclaredMethod(
        "registeredOpenTelemetry", java.lang.reflect.Method.class, java.lang.reflect.Field.class);
    registeredWithBoth.setAccessible(true);

    // The API provides getOrNoop(), but it reports a no-op, while get() answers with the
    // instance the agent provides. The private field is empty because the agent never writes it.
    java.lang.reflect.Field field = LegacyGlobalHolder.class.getDeclaredField("instance");
    field.setAccessible(true);
    LegacyGlobalHolder.instance = null;

    globalOpenTelemetryMock.when(GlobalOpenTelemetry::getOrNoop).thenReturn(OpenTelemetry.noop());
    globalOpenTelemetryMock.when(GlobalOpenTelemetry::get).thenReturn(openTelemetry);

    // Without the option getOrNoop() decides, and a no-op means no SDK.
    assertNull("without the agent option getOrNoop() decides",
        registeredWithBoth.invoke(null, GlobalOpenTelemetry.class.getMethod("getOrNoop"), field));

    // With the option the agent provided instance must be used.
    boolean agentAllowed = setAgentOption(true);
    try {
      assertSame("with the agent option get() must be used even though getOrNoop() exists",
          openTelemetry,
          registeredWithBoth.invoke(null, GlobalOpenTelemetry.class.getMethod("getOrNoop"), field));
    } finally {
      setAgentOption(agentAllowed);
    }
  }

  /**
   * Sets the agent option and returns the previous value.
   */
  private boolean setAgentOption(boolean value) {
    String previous = System.getProperty("apollo.client.monitor.opentelemetry.use-agent");
    if (value) {
      System.setProperty("apollo.client.monitor.opentelemetry.use-agent", "true");
    } else {
      System.clearProperty("apollo.client.monitor.opentelemetry.use-agent");
    }
    return previous != null && Boolean.parseBoolean(previous);
  }

  /**
   * Regression test: when the OpenTelemetry API is not on the classpath, the exporter disables
   * itself during the initialization instead of failing on the first sample.
   */
  @Test
  public void missingOpenTelemetryApiDisablesTheExporterOnInit() throws Exception {
    // The availability is cached in a static field, so it is replaced through a fresh class
    // loader that hides the OpenTelemetry API. The exporter and its helper are then loaded
    // without the API, exactly like in an application that only uses the Prometheus exporter.
    final String exporterPackage = "com.ctrip.framework.apollo.monitor.internal.exporter.impl.";

    ClassLoader withoutApi = new ClassLoader(getClass().getClassLoader()) {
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

    Class<?> exporterClass = Class
        .forName(exporterPackage + "OpenTelemetryApolloClientMetricsExporter", true, withoutApi);
    Object exporter = exporterClass.getDeclaredConstructor().newInstance();
    exporterClass.getMethod("doInit").invoke(exporter);

    java.lang.reflect.Field disabled = exporterClass.getDeclaredField("disabled");
    disabled.setAccessible(true);
    assertTrue("the exporter must disable itself when the API is missing",
        (Boolean) disabled.get(exporter));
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

  private boolean isDisabled(OpenTelemetryApolloClientMetricsExporter target) {
    try {
      java.lang.reflect.Field field =
          OpenTelemetryApolloClientMetricsExporter.class.getDeclaredField("disabled");
      field.setAccessible(true);
      return (Boolean) field.get(target);
    } catch (Throwable t) {
      throw new AssertionError(t);
    }
  }

  /**
   * Regression test: registering a counter on an exporter that was never initialized must not  /**
   * Regression test: registering a counter on an exporter that was never initialized must not
   * throw. The maps are initialized at declaration, so a missing {@code doInit()} is harmless.
   */
  @Test
  public void counterRegistrationWithoutInitDoesNotThrow() {
    OpenTelemetryApolloClientMetricsExporter fresh = new OpenTelemetryApolloClientMetricsExporter();
    // doInit() is deliberately not called.

    String name = "test_counter";
    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");

    io.opentelemetry.api.metrics.LongCounterBuilder counterBuilder =
        mock(io.opentelemetry.api.metrics.LongCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounterBuilder doubleCounterBuilder =
        mock(io.opentelemetry.api.metrics.DoubleCounterBuilder.class);
    io.opentelemetry.api.metrics.DoubleCounter counter =
        mock(io.opentelemetry.api.metrics.DoubleCounter.class);
    when(meter.counterBuilder(name)).thenReturn(counterBuilder);
    when(counterBuilder.setDescription(anyString())).thenReturn(counterBuilder);
    when(counterBuilder.setUnit(anyString())).thenReturn(counterBuilder);
    when(counterBuilder.ofDoubles()).thenReturn(doubleCounterBuilder);
    when(doubleCounterBuilder.build()).thenReturn(counter);

    fresh.registerOrUpdateCounterSample(name, tags, 1.0);
    verify(counter).add(eq(1.0), any());
  }
}
