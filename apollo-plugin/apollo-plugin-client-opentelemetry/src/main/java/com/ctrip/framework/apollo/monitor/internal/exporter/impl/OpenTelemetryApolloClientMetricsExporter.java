/*
 * Copyright 2026 Apollo Authors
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

import com.ctrip.framework.apollo.core.utils.DeferredLoggerFactory;
import com.ctrip.framework.apollo.monitor.internal.exporter.AbstractApolloClientMetricsExporter;
import com.ctrip.framework.apollo.monitor.internal.exporter.ApolloClientMetricsExporter;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.metrics.ObservableDoubleGauge;
import io.opentelemetry.api.metrics.ObservableDoubleMeasurement;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;

/**
 * OpenTelemetry implementation of Apollo client metrics exporter.
 * Only uses OpenTelemetry API layer (no SDK dependency).
 *
 * <p>Two design notes that matter for correctness:
 *
 * <ul>
 *   <li>The global OpenTelemetry instance is never claimed eagerly.
 *       {@link GlobalOpenTelemetry#get()} registers a no-op global as a side effect, which would
 *       make a later {@code OpenTelemetrySdk.buildAndRegisterGlobal()} fail with
 *       {@link IllegalStateException}.
 *       This exporter therefore uses {@link GlobalOpenTelemetry#getOrNoop()} and re-resolves the
 *       global on every use, so it works whether Apollo starts before or after the application's
 *       OpenTelemetry SDK is registered.
 *   <li>Gauges are asynchronous (observable) instruments. A synchronous gauge only reports a point
 *       when it is set, so an idle collection cycle drops the series entirely for delta-preferred
 *       metric readers. Observable gauges are asked for their value on every collection, so the
 *       last known value keeps being reported.
 * </ul>
 *
 * @author leon.he@walmart.com
 */
public class OpenTelemetryApolloClientMetricsExporter extends AbstractApolloClientMetricsExporter
    implements ApolloClientMetricsExporter {

  private static final String OPENTELEMETRY = "opentelemetry";
  private static final String METER_NAME = "apollo-client";
  private static final String COUNTER_UNIT = "1";
  private static final String GAUGE_UNIT = "1";

  /**
   * Placeholder used when the OpenTelemetry API unexpectedly returns a null observable gauge.
   */
  private static final ObservableDoubleGauge NOOP_OBSERVABLE_GAUGE = new ObservableDoubleGauge() {
    @Override
    public void close() {
      // nothing to close
    }
  };

  private final Logger logger =
      DeferredLoggerFactory.getLogger(OpenTelemetryApolloClientMetricsExporter.class);

  /**
   * Latest known value of every gauge series, keyed by metric name plus attribute set.
   */
  private final Map<SeriesKey, Double> gaugeValues = new ConcurrentHashMap<>();

  /**
   * Observable gauges created so far. An observable instrument is registered once per meter; the
   * callback attached to it reports the cached values on every collection.
   */
  private final Map<String, ObservableDoubleGauge> gaugeMap = new ConcurrentHashMap<>();

  private Map<String, DoubleCounter> counterMap;

  @Override
  public void doInit() {
    // Initialize maps
    counterMap = new ConcurrentHashMap<>();
    logger.info("OpenTelemetry metrics exporter initialized for meter: {}", METER_NAME);
  }

  @Override
  public boolean isSupport(String form) {
    return OPENTELEMETRY.equals(form);
  }

  @Override
  public void registerOrUpdateCounterSample(String name, Map<String, String> tags,
      double incrValue) {
    Meter meter = getMeter();
    if (meter == null) {
      logger.warn("OpenTelemetry meter not available yet, skipping counter registration for '{}'",
          name);
      return;
    }
    DoubleCounter counter = counterMap.computeIfAbsent(name, key -> meter.counterBuilder(key)
        .setDescription("Apollo counter metrics").setUnit(COUNTER_UNIT).ofDoubles().build());
    Attributes attributes = getOrCreateAttributes(tags);
    counter.add(incrValue, attributes);

    if (logger.isDebugEnabled()) {
      logger.debug("Updated OpenTelemetry counter '{}' with value: {}, tags: {}", name, incrValue,
          tags);
    }
  }

  @Override
  public void registerOrUpdateGaugeSample(String name, Map<String, String> tags, double value) {
    // Remember the latest value of this series. The observable gauge callback reports it on every
    // collection, so a series is not lost while it stays idle.
    Attributes attributes = getOrCreateAttributes(tags);
    gaugeValues.put(new SeriesKey(name, attributes), value);

    Meter meter = getMeter();
    if (meter == null) {
      logger.warn("OpenTelemetry meter not available yet, skipping gauge registration for '{}'",
          name);
      return;
    }
    registerGauge(meter, name);

    if (logger.isDebugEnabled()) {
      logger.debug("Updated OpenTelemetry gauge '{}' with value: {}, tags: {}", name, value, tags);
    }
  }

  /**
   * Creates the observable gauge for the given metric name if it does not exist yet. The
   * registration is idempotent, so calling it repeatedly for the same name is a no-op.
   */
  private void registerGauge(Meter meter, String name) {
    // A null gauge is not expected from the OpenTelemetry API, but be defensive so that a
    // failure here does not break the metrics collection.
    gaugeMap.computeIfAbsent(name, key -> {
      ObservableDoubleGauge gauge =
          meter.gaugeBuilder(key).setDescription("Apollo gauge metrics").setUnit(GAUGE_UNIT)
              .buildWithCallback(measurement -> reportGaugeValues(measurement, key));
      return gauge != null ? gauge : NOOP_OBSERVABLE_GAUGE;
    });
  }

  /**
   * Reconciles the cached gauge values with the registered observable gauges.
   *
   * <p>A gauge value that was recorded before the OpenTelemetry SDK was registered is cached but
   * cannot be exported yet, because no meter is available at that point. Without this
   * reconciliation the observable gauge would only be created once the very same metric name was
   * updated again, and the cached value would stay invisible until then. This method is called from
   * the periodic export so that the gauges are created as soon as an SDK becomes available.
   */
  private void reconcilePendingGauges() {
    Meter meter = getMeter();
    if (meter == null) {
      return;
    }
    for (String name : cachedGaugeNames()) {
      registerGauge(meter, name);
    }
  }

  /**
   * Collects the distinct metric names of all cached gauge values.
   */
  private java.util.Set<String> cachedGaugeNames() {
    java.util.Set<String> names = new java.util.HashSet<>();
    for (SeriesKey series : gaugeValues.keySet()) {
      names.add(series.name);
    }
    return names;
  }

  /**
   * Called by the periodic export before the listeners are processed, so that gauges which were
   * cached before the OpenTelemetry SDK became available are registered and exported.
   */
  @Override
  protected void updateMetricsData() {
    reconcilePendingGauges();
    if (listeners != null) {
      super.updateMetricsData();
    }
  }

  /**
   * Reports every cached gauge value of the given metric to the SDK. Invoked on each collection by
   * the SDK, which keeps idle series alive.
   */
  private void reportGaugeValues(ObservableDoubleMeasurement measurement, String metricName) {
    gaugeValues.forEach((series, value) -> {
      if (!series.name.equals(metricName)) {
        return;
      }
      measurement.record(value, series.attributes);
    });
  }

  @Override
  public String response() {
    // Return simple status information since we're only using API layer
    int counterCount = counterMap != null ? counterMap.size() : 0;
    int gaugeCount = gaugeMap != null ? gaugeMap.size() : 0;

    String meterStatus = getMeter() != null ? METER_NAME : "not initialized";
    return String.format(
        "OpenTelemetry metrics exporter status - Counters: %d, Gauges: %d, Meter: %s", counterCount,
        gaugeCount, meterStatus);
  }

  /**
   * Resolves the meter from the currently registered global OpenTelemetry instance.
   *
   * <p>{@link GlobalOpenTelemetry#getOrNoop()} is used on purpose: unlike {@link
   * GlobalOpenTelemetry#get()} it does not claim the global slot, so an application that registers
   * its OpenTelemetry SDK later is not affected by this exporter having been initialized first.
   * The global is re-resolved on every call so that the exporter picks up the SDK once it is
   * registered.
   *
   * @return the meter, or {@code null} when no OpenTelemetry SDK is registered yet
   */
  private Meter getMeter() {
    OpenTelemetry openTelemetry = GlobalOpenTelemetry.getOrNoop();
    if (openTelemetry == OpenTelemetry.noop()) {
      return null;
    }
    MeterProvider meterProvider = openTelemetry.getMeterProvider();
    if (meterProvider == null) {
      return null;
    }
    return meterProvider.meterBuilder(METER_NAME).build();
  }

  private Attributes getOrCreateAttributes(Map<String, String> tags) {
    if (tags == null || tags.isEmpty()) {
      return Attributes.empty();
    }
    AttributesBuilder builder = Attributes.builder();
    tags.forEach(builder::put);
    return builder.build();
  }

  /**
   * Identifies a gauge series by its metric name and attribute set.
   */
  private static final class SeriesKey {

    private final String name;
    private final Attributes attributes;

    private SeriesKey(String name, Attributes attributes) {
      this.name = name;
      this.attributes = attributes;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof SeriesKey)) {
        return false;
      }
      SeriesKey other = (SeriesKey) o;
      return name.equals(other.name) && attributes.equals(other.attributes);
    }

    @Override
    public int hashCode() {
      return 31 * name.hashCode() + attributes.hashCode();
    }
  }
}
