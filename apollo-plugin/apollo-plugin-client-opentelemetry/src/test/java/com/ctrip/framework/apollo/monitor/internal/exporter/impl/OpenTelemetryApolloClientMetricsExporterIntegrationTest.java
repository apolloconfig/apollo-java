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

import static com.ctrip.framework.apollo.monitor.internal.ApolloClientMonitorConstant.THROWABLE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.ctrip.framework.apollo.exceptions.ApolloConfigException;
import com.ctrip.framework.apollo.monitor.internal.event.ApolloClientMonitorEvent;
import com.ctrip.framework.apollo.monitor.internal.listener.ApolloClientMonitorEventListener;
import com.ctrip.framework.apollo.monitor.internal.listener.impl.DefaultApolloClientExceptionApi;
import com.ctrip.framework.apollo.util.ConfigUtil;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Integration tests using a real OpenTelemetry SDK to verify exported metric values.
 */
public class OpenTelemetryApolloClientMetricsExporterIntegrationTest {

  private SdkMeterProvider meterProvider;
  private InMemoryMetricReader reader;
  private OpenTelemetryApolloClientMetricsExporter exporter;

  @Before
  public void setUp() {
    reader = InMemoryMetricReader.create();
    meterProvider = SdkMeterProvider.builder().registerMetricReader(reader).build();
    OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setMeterProvider(meterProvider).build();
    GlobalOpenTelemetry.set(sdk);

    exporter = new OpenTelemetryApolloClientMetricsExporter();
    exporter.doInit();
  }

  @After
  public void tearDown() {
    GlobalOpenTelemetry.resetForTest();
    meterProvider.close();
  }

  private double latestGaugeValue(String metricName, String tagValue) {
    for (MetricData md : reader.collectAllMetrics()) {
      if (!metricName.equals(md.getName())) {
        continue;
      }
      return md.getDoubleGaugeData().getPoints().stream()
          .filter(p -> tagValue.equals(p.getAttributes()
              .get(io.opentelemetry.api.common.AttributeKey.stringKey("thread_pool_name"))))
          .findFirst()
          .orElseThrow(() -> new AssertionError("No gauge point found for metric '" + metricName
              + "' with tag value '" + tagValue + "', all metrics: " + reader.collectAllMetrics()))
          .getValue();
    }
    throw new AssertionError("Metric not found: " + metricName);
  }

  private double latestCounterValue(String metricName) {
    for (MetricData md : reader.collectAllMetrics()) {
      if (metricName.equals(md.getName())) {
        return md.getDoubleSumData().getPoints().stream().findFirst()
            .orElseThrow(() -> new AssertionError("No counter point for " + metricName)).getValue();
      }
    }
    throw new AssertionError("Metric not found: " + metricName);
  }

  @Test
  public void gaugeShouldReflectLatestValueAfterUpdates() {
    Map<String, String> tags = new HashMap<>();
    tags.put("thread_pool_name", "ConfigService");

    exporter.registerOrUpdateGaugeSample("apollo_client_thread_pool_queue_size", tags, 5.0);
    // force collection so subsequent update is a new delta
    reader.collectAllMetrics();
    exporter.registerOrUpdateGaugeSample("apollo_client_thread_pool_queue_size", tags, 10.0);
    reader.collectAllMetrics();
    exporter.registerOrUpdateGaugeSample("apollo_client_thread_pool_queue_size", tags, 3.0);

    assertEquals(3.0, latestGaugeValue("apollo_client_thread_pool_queue_size", "ConfigService"),
        0.0001);
  }

  @Test
  public void gaugeWithDifferentTagsShouldRecordSeparateSeries() {
    Map<String, String> tags1 = new HashMap<>();
    tags1.put("thread_pool_name", "ConfigService");
    Map<String, String> tags2 = new HashMap<>();
    tags2.put("thread_pool_name", "RemoteConfigLongPollService");

    exporter.registerOrUpdateGaugeSample("apollo_client_thread_pool_active_task_count", tags1, 1.0);
    exporter.registerOrUpdateGaugeSample("apollo_client_thread_pool_active_task_count", tags2, 7.0);

    assertEquals(1.0,
        latestGaugeValue("apollo_client_thread_pool_active_task_count", "ConfigService"), 0.0001);
    assertEquals(7.0, latestGaugeValue("apollo_client_thread_pool_active_task_count",
        "RemoteConfigLongPollService"), 0.0001);
  }

  @Test
  public void counterShouldAccumulateAcrossUpdates() {
    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");

    reader.collectAllMetrics();
    exporter.registerOrUpdateCounterSample("apollo_client_exception_num", tags, 2.0);
    reader.collectAllMetrics();
    exporter.registerOrUpdateCounterSample("apollo_client_exception_num", tags, 3.0);

    assertEquals(5.0, latestCounterValue("apollo_client_exception_num"), 0.0001);
  }

  /**
   * Regression test: a gauge series must survive a collection cycle in which no new event happened.
   *
   * <p>A synchronous gauge only produces a point when it is set, so with a delta-preferred metric
   * reader the series disappears from the second collection onwards. Observable gauges are asked
   * for their value on every collection, so the last known value keeps being reported.
   */
  @Test
  public void gaugeShouldStillBeReportedWhenNoNewEventHappened() {
    InMemoryMetricReader deltaReader = InMemoryMetricReader.createDelta();
    SdkMeterProvider deltaProvider =
        SdkMeterProvider.builder().registerMetricReader(deltaReader).build();
    OpenTelemetrySdk deltaSdk = OpenTelemetrySdk.builder().setMeterProvider(deltaProvider).build();

    GlobalOpenTelemetry.resetForTest();
    GlobalOpenTelemetry.set(deltaSdk);
    try {
      OpenTelemetryApolloClientMetricsExporter deltaExporter =
          new OpenTelemetryApolloClientMetricsExporter();
      deltaExporter.doInit();

      Map<String, String> tags = new HashMap<>();
      tags.put("namespace", "application");
      deltaExporter.registerOrUpdateGaugeSample("apollo_client_namespace_item_num", tags, 12.0);

      // First collection happens right after the event and must contain the gauge.
      assertEquals("first collection should report the gauge", 1,
          gaugePointCount(deltaReader, "apollo_client_namespace_item_num"));
      // No further event happens: the idle collection must still report the last known value.
      assertEquals("idle collection should still report the gauge", 1,
          gaugePointCount(deltaReader, "apollo_client_namespace_item_num"));

      assertEquals(12.0, gaugeValue(deltaReader, "apollo_client_namespace_item_num"), 0.0001);
    } finally {
      GlobalOpenTelemetry.resetForTest();
      deltaProvider.close();
    }
  }

  /**
   * Regression test: initializing the exporter before the application registers its OpenTelemetry
   * SDK must not prevent the SDK from being registered afterwards, and metrics must be exported
   * once the SDK is available.
   */
  @Test
  public void sdkCanBeRegisteredAfterExporterIsInitialized() {
    GlobalOpenTelemetry.resetForTest();

    // Apollo starts first: the exporter initializes while no SDK is registered.
    OpenTelemetryApolloClientMetricsExporter earlyExporter =
        new OpenTelemetryApolloClientMetricsExporter();
    earlyExporter.doInit();

    // The application registers its SDK afterwards. This must not fail.
    InMemoryMetricReader lateReader = InMemoryMetricReader.create();
    SdkMeterProvider lateProvider =
        SdkMeterProvider.builder().registerMetricReader(lateReader).build();
    OpenTelemetrySdk.builder().setMeterProvider(lateProvider).buildAndRegisterGlobal();

    try {
      Map<String, String> tags = new HashMap<>();
      tags.put("namespace", "application");
      earlyExporter.registerOrUpdateCounterSample("apollo_client_exception_num", tags, 4.0);

      assertTrue("exporter should report a meter once the SDK is registered",
          earlyExporter.response().contains("Meter: apollo-client"));

      // The counter must actually reach the SDK, not just be reported as registered.
      assertEquals("the counter must be exported once the SDK is registered", 1,
          counterPointCount(lateReader, "apollo_client_exception_num"));
      assertEquals(4.0, counterValue(lateReader, "apollo_client_exception_num"), 0.0001);
    } finally {
      GlobalOpenTelemetry.resetForTest();
      lateProvider.close();
    }
  }

  @Test
  public void exporterShouldNotClaimTheGlobalOpenTelemetrySlot() {
    GlobalOpenTelemetry.resetForTest();

    // Apollo starts first and the exporter resolves the global.
    OpenTelemetryApolloClientMetricsExporter earlyExporter =
        new OpenTelemetryApolloClientMetricsExporter();
    earlyExporter.doInit();
    earlyExporter.registerOrUpdateGaugeSample("apollo_client_namespace_item_num", new HashMap<>(),
        1.0);

    // The global must still be unset so the application can register its SDK.
    assertFalse("exporter must not claim the global OpenTelemetry slot",
        GlobalOpenTelemetry.isSet());
  }

  /**
   * Regression test: a gauge value that was recorded before the OpenTelemetry SDK was registered
   * must be exported once the SDK becomes available, even when no further gauge update happens.
   *
   * <p>The value is cached while no meter is available, but the observable gauge can only be
   * created once a meter exists. Without reconciling the cached values with the registered gauges
   * during the periodic export, the gauge would never be created and the cached value would stay
   * invisible.
   */
  @Test
  public void gaugeRecordedBeforeSdkRegistrationIsExportedAfterRegistration() {
    GlobalOpenTelemetry.resetForTest();

    OpenTelemetryApolloClientMetricsExporter earlyExporter =
        new OpenTelemetryApolloClientMetricsExporter();
    earlyExporter.doInit();

    // Record the value while no SDK is registered: it can only be cached.
    Map<String, String> tags = new HashMap<>();
    tags.put("namespace", "application");
    earlyExporter.registerOrUpdateGaugeSample("apollo_client_namespace_item_num", tags, 12.0);

    // The application registers its SDK afterwards.
    InMemoryMetricReader lateReader = InMemoryMetricReader.create();
    SdkMeterProvider lateProvider =
        SdkMeterProvider.builder().registerMetricReader(lateReader).build();
    OpenTelemetrySdk.builder().setMeterProvider(lateProvider).buildAndRegisterGlobal();

    try {
      // The periodic export reconciles the cached values with the registered gauges. No further
      // gauge update happens, so this is the only chance to create the observable gauge.
      earlyExporter.updateMetricsData();

      assertEquals("the cached gauge must be exported after the SDK was registered", 1,
          gaugePointCount(lateReader, "apollo_client_namespace_item_num"));
      assertEquals(12.0, gaugeValue(lateReader, "apollo_client_namespace_item_num"), 0.0001);
    } finally {
      GlobalOpenTelemetry.resetForTest();
      lateProvider.close();
    }
  }

  /**
   * Regression test for the startup counter loss reported in review.
   *
   * <p>The listener resets its own counter as soon as the sample is handed over to the exporter.
   * When no meter is available at that moment, the sample must be buffered instead of dropped,
   * otherwise the value is lost permanently.
   *
   * <p>The reported sequence is: three exceptions before the SDK is registered, one early
   * collection, then one more exception. The exported counter must be four, not one.
   */
  @Test
  public void counterSamplesRecordedBeforeSdkRegistrationAreNotLost() {
    GlobalOpenTelemetry.resetForTest();

    // Apollo starts first, no SDK registered yet.
    TestableExporter earlyExporter = new TestableExporter();
    earlyExporter.doInit();

    // The real exception listener owns the counter and resets it when the sample is handed over.
    DefaultApolloClientExceptionApi exceptionListener =
        new DefaultApolloClientExceptionApi(new ConfigUtil());

    // Three exceptions before the SDK is registered.
    for (int i = 0; i < 3; i++) {
      exceptionListener.collect(exceptionEvent());
    }

    // The early collection happens while no meter is available. The listener resets its counter
    // when the sample is handed over, so the three exceptions would be lost here.
    earlyExporter.collectFrom(exceptionListener);

    // The application registers its SDK afterwards.
    InMemoryMetricReader lateReader = InMemoryMetricReader.create();
    SdkMeterProvider lateProvider =
        SdkMeterProvider.builder().registerMetricReader(lateReader).build();
    OpenTelemetrySdk.builder().setMeterProvider(lateProvider).buildAndRegisterGlobal();

    try {
      // The periodic export flushes the buffered samples now that a meter is available.
      earlyExporter.collectFrom(exceptionListener);

      // One more exception after the SDK is available.
      exceptionListener.collect(exceptionEvent());
      earlyExporter.collectFrom(exceptionListener);

      assertEquals("no counter sample may be lost during startup", 1,
          counterPointCount(lateReader, "apollo_client_exception_num"));
      assertEquals("three buffered exceptions plus the later one must total four", 4.0,
          counterValue(lateReader, "apollo_client_exception_num"), 0.0001);
    } finally {
      GlobalOpenTelemetry.resetForTest();
      lateProvider.close();
    }
  }

  private ApolloClientMonitorEvent exceptionEvent() {
    ApolloConfigException exception = new ApolloConfigException("test exception");
    return new ApolloClientMonitorEvent("exception", "exception",
        Collections.singletonMap(THROWABLE, exception));
  }

  /**
   * Exposes the periodic collection so that a test can drive it without starting the scheduler.
   */
  private static class TestableExporter extends OpenTelemetryApolloClientMetricsExporter {

    void collectFrom(ApolloClientMonitorEventListener listener) {
      this.listeners = Collections.singletonList(listener);
      updateMetricsData();
    }
  }

  private int counterPointCount(InMemoryMetricReader metricReader, String metricName) {
    int count = 0;
    for (MetricData md : metricReader.collectAllMetrics()) {
      if (metricName.equals(md.getName())) {
        count += md.getDoubleSumData().getPoints().size();
      }
    }
    return count;
  }

  private double counterValue(InMemoryMetricReader metricReader, String metricName) {
    for (MetricData md : metricReader.collectAllMetrics()) {
      if (metricName.equals(md.getName())) {
        return md.getDoubleSumData().getPoints().stream().findFirst()
            .orElseThrow(() -> new AssertionError("No counter point for " + metricName)).getValue();
      }
    }
    throw new AssertionError("No metric data for " + metricName);
  }

  private int gaugePointCount(InMemoryMetricReader metricReader, String metricName) {
    int count = 0;
    for (MetricData md : metricReader.collectAllMetrics()) {
      if (metricName.equals(md.getName())) {
        count += md.getDoubleGaugeData().getPoints().size();
      }
    }
    return count;
  }

  private double gaugeValue(InMemoryMetricReader metricReader, String metricName) {
    for (MetricData md : metricReader.collectAllMetrics()) {
      if (metricName.equals(md.getName())) {
        return md.getDoubleGaugeData().getPoints().stream().findFirst()
            .orElseThrow(() -> new AssertionError("No gauge point for " + metricName)).getValue();
      }
    }
    throw new AssertionError("Metric not found: " + metricName);
  }

  @Test
  public void exporterShouldReportStatus() {
    String response = exporter.response();
    assertNotNull(response);
    assertTrue(response.contains("OpenTelemetry metrics exporter status"));
  }
}
