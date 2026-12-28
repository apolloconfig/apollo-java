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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;

/**
 * OpenTelemetry implementation of Apollo client metrics exporter.
 * Only uses OpenTelemetry API layer (no SDK dependency).
 *
 * <p>Design notes that matter for correctness:
 *
 * <ul>
 *   <li>The global OpenTelemetry instance is never claimed eagerly. {@code
 *       GlobalOpenTelemetry.get()} registers a no-op global as a side effect, which would make a
 *       later {@code OpenTelemetrySdk.buildAndRegisterGlobal()} fail with
 *       {@link IllegalStateException}. The global is therefore resolved without claiming it, and
 *       re-resolved on every use, so the exporter works whether Apollo starts before or after the
 *       application registers its SDK.
 *   <li>The global is resolved through {@code GlobalOpenTelemetry.getOrNoop()} when the runtime
 *       OpenTelemetry API provides it. That method only exists from OpenTelemetry 1.57.0 on, while
 *       older BOMs (for example Spring Boot 3.3, which selects 1.37.0) do not have it. The lookup
 *       is therefore reflective, and on older API versions the exporter peeks at the registered
 *       instance instead, so that a missing method never surfaces as {@link NoSuchMethodError}.
 *   <li>No OpenTelemetry metric type is instantiated while the class initializes. The factory
 *       instantiates every exporter loaded through {@code ServiceLoader} before it checks {@code
 *       isSupport}, so this class has to stay loadable when the OpenTelemetry API is absent
 *       altogether (for example when the Prometheus exporter is selected).
 *   <li>The global instance is looked up without claiming the global slot. The supported setups
 *       are:
 *       <ul>
 *         <li>OpenTelemetry API 1.57.0 or later: the global is read through
 *             {@code GlobalOpenTelemetry.getOrNoop()}, which never claims the slot.
 *         <li>OpenTelemetry API 1.37.0 to 1.56.x, without the Java Agent: the registered instance
 *             is read from the private field of {@code GlobalOpenTelemetry}, so a later
 *             {@code buildAndRegisterGlobal()} still works.
 *         <li>With the Java Agent, on any API version: the agent intercepts
 *             {@code GlobalOpenTelemetry.get()} and never writes the private field, so the field
 *             alone cannot be used, and {@code getOrNoop()} may answer with a no-op even when the
 *             API version provides it. Set the system property
 *             {@code apollo.client.monitor.opentelemetry.use-agent=true} to let the exporter ask
 *             for the instance through {@code get()}. The option takes precedence over the API
 *             version lookup. Without it the exporter reports an uninitialized meter, because it
 *             cannot tell an agent provided instance from an unset global.
 *       </ul>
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

  /**
   * System property that allows the OpenTelemetry Java Agent to provide the global instance.
   *
   * <p>See {@link GlobalLookup#isAgentAllowed()} for why this is opt-in.
   */
  static final String AGENT_OPTION = "apollo.client.monitor.opentelemetry.use-agent";
  private static final String METER_NAME = "apollo-client";
  private static final String COUNTER_UNIT = "1";
  private static final String GAUGE_UNIT = "1";


  private final Logger logger =
      DeferredLoggerFactory.getLogger(OpenTelemetryApolloClientMetricsExporter.class);

  /**
   * Latest known value of every gauge series. Indexed by metric name first and by attribute set
   * second, so that a gauge callback only visits its own series and the reconciliation can iterate
   * the metric names directly.
   */
  private final Map<String, Map<Attributes, Double>> gaugeValues = new ConcurrentHashMap<>();

  /**
   * Observable gauges created so far. An observable instrument is registered once per meter; the
   * callback attached to it reports the cached values on every collection.
   */
  private final Map<String, ObservableDoubleGauge> gaugeMap = new ConcurrentHashMap<>();

  /**
   * Metric names for which no observable gauge could be created. Used to avoid retrying a
   * registration that the OpenTelemetry API rejected.
   */
  private final Map<String, Boolean> failedGauges = new ConcurrentHashMap<>();

  /**
   * Guards the creation of the observable gauges, so that a gauge update racing the periodic
   * reconciliation cannot register the same metric name twice.
   */
  private final Object gaugeRegistrationLock = new Object();

  /**
   * Counters created so far, keyed by metric name.
   */
  private final Map<String, DoubleCounter> counterMap = new ConcurrentHashMap<>();

  /**
   * Counter deltas that were recorded while no meter was available. The listener has already reset
   * its own counter to zero by the time the sample is handed over, so discarding the value here
   * would lose it permanently. The deltas are flushed as soon as a meter becomes available.
   */
  private final Map<SeriesKey, Double> pendingCounters = new ConcurrentHashMap<>();

  /**
   * Guards the "meter unavailable" warning so that it is logged once per state change instead of
   * once per sample. A default installation polls every ten seconds and reports dozens of samples
   * per tick, which would otherwise flood the log while no SDK is registered.
   */
  private volatile boolean meterUnavailable;

  /**
   * Set when the OpenTelemetry API cannot be used at all, for example because it is absent from
   * the classpath or the runtime denied access to the global instance.
   *
   * <p>In that state the exporter must not touch any OpenTelemetry type, not even to build the
   * attributes of a sample: the always active collection thread would otherwise raise a
   * {@link NoClassDefFoundError} on every tick.
   */
  private volatile boolean disabled;

  @Override
  public void doInit() {
    // Check the OpenTelemetry API up front. When it is absent from the classpath, the exporter
    // must not touch any OpenTelemetry type at all, not even to build the attributes of a
    // sample: the always active collection thread would raise a NoClassDefFoundError on every
    // tick.
    if (!isOpenTelemetryApiAvailable()) {
      disable("The OpenTelemetry API is not on the classpath", null);
      return;
    }
    logger.info("OpenTelemetry metrics exporter initialized for meter: {}", METER_NAME);
  }

  /**
   * Checks whether the OpenTelemetry API can be used at all.
   *
   * <p>The check lives in a separate class on purpose: it must not reference an OpenTelemetry
   * type itself, because the whole point is to find out whether such a type can be loaded. The
   * helper caches the result, so the check costs nothing after the first call.
   */
  private static boolean isOpenTelemetryApiAvailable() {
    return OpenTelemetryApiAvailability.isAvailable();
  }

  @Override
  public boolean isSupport(String form) {
    return OPENTELEMETRY.equals(form);
  }

  @Override
  public void registerOrUpdateCounterSample(String name, Map<String, String> tags,
      double incrValue) {
    if (disabled || !isOpenTelemetryApiAvailable()) {
      // The OpenTelemetry API is unusable. Building the attributes would load an OpenTelemetry
      // type and fail, so the sample is dropped instead of breaking the collection thread. The
      // availability is checked here as well, because the exporter may be used before it was
      // initialized.
      return;
    }
    Attributes attributes = getOrCreateAttributes(tags);
    SeriesKey series = new SeriesKey(name, attributes);

    Meter meter = getMeter();
    if (meter == null) {
      // Keep the delta instead of dropping it: the listener already reset its own counter.
      pendingCounters.merge(series, incrValue, Double::sum);
      return;
    }
    addToCounter(meter, name, attributes, incrValue);
    Double pending = pendingCounters.remove(series);
    if (pending != null) {
      addToCounter(meter, name, attributes, pending);
    }

    if (logger.isDebugEnabled()) {
      logger.debug("Updated OpenTelemetry counter '{}' with value: {}, tags: {}", name, incrValue,
          tags);
    }
  }

  @Override
  public void registerOrUpdateGaugeSample(String name, Map<String, String> tags, double value) {
    if (disabled || !isOpenTelemetryApiAvailable()) {
      // See registerOrUpdateCounterSample: no OpenTelemetry type may be touched here.
      return;
    }
    // Remember the latest value of this series. The observable gauge callback reports it on every
    // collection, so a series is not lost while it stays idle.
    Attributes attributes = getOrCreateAttributes(tags);
    gaugeValues.computeIfAbsent(name, key -> new ConcurrentHashMap<>()).put(attributes, value);

    Meter meter = getMeter();
    if (meter == null) {
      return;
    }
    registerGauge(meter, name);

    if (logger.isDebugEnabled()) {
      logger.debug("Updated OpenTelemetry gauge '{}' with value: {}, tags: {}", name, value, tags);
    }
  }

  /**
   * Adds the given delta to the counter of the metric, creating the counter on first use.
   */
  private void addToCounter(Meter meter, String name, Attributes attributes, double delta) {
    DoubleCounter counter = counterMap.computeIfAbsent(name, key -> meter.counterBuilder(key)
        .setDescription("Apollo counter metrics").setUnit(COUNTER_UNIT).ofDoubles().build());
    counter.add(delta, attributes);
  }

  /**
   * Creates the observable gauge for the given metric name if it does not exist yet. The
   * registration is idempotent, so calling it repeatedly for the same name is a no-op.
   *
   * <p>The creation happens inside {@link ConcurrentHashMap#computeIfAbsent}, so a gauge update
   * that races the periodic reconciliation cannot register the same name twice. A second
   * registration would attach a second SDK callback and overwrite the first handle, leaving the
   * first registration unreachable but still active.
   */
  private void registerGauge(Meter meter, String name) {
    if (failedGauges.containsKey(name)) {
      return;
    }
    // The creation is guarded by a lock so that a gauge update racing the periodic
    // reconciliation cannot register the same name twice. A second registration would attach a
    // second SDK callback and overwrite the first handle, leaving the first registration
    // unreachable but still active.
    synchronized (gaugeRegistrationLock) {
      if (gaugeMap.containsKey(name) || failedGauges.containsKey(name)) {
        return;
      }
      ObservableDoubleGauge gauge =
          meter.gaugeBuilder(name).setDescription("Apollo gauge metrics").setUnit(GAUGE_UNIT)
              .buildWithCallback(measurement -> reportGaugeValues(measurement, name));
      if (gauge == null) {
        failedGauges.put(name, Boolean.TRUE);
        return;
      }
      gaugeMap.put(name, gauge);
    }
  }

  /**
   * Reconciles the cached values with the registered instruments.
   *
   * <p>Samples that are recorded before the OpenTelemetry SDK is registered are buffered but cannot
   * be exported yet, because no meter is available at that point. Without this reconciliation the
   * observable gauge would only be created once the very same metric name was updated again, and
   * the buffered counter deltas would never be flushed. This method is called from the periodic
   * export so that the buffered data is exported as soon as an SDK becomes available.
   */
  private void reconcilePendingSamples() {
    Meter meter = getMeter();
    if (meter == null) {
      return;
    }
    for (SeriesKey series : pendingCounters.keySet()) {
      Double delta = pendingCounters.remove(series);
      if (delta != null) {
        addToCounter(meter, series.name, series.attributes, delta);
      }
    }
    for (String name : gaugeValues.keySet()) {
      registerGauge(meter, name);
    }
  }

  /**
   * Called by the periodic export before the listeners are processed, so that samples which were
   * buffered before the OpenTelemetry SDK became available are exported.
   */
  @Override
  protected void updateMetricsData() {
    if (disabled) {
      // Draining the listeners would reset their counters while the samples cannot be exported,
      // so the samples would be lost. Leave the listeners untouched instead.
      return;
    }
    reconcilePendingSamples();
    if (listeners != null) {
      super.updateMetricsData();
    }
  }

  /**
   * Reports every cached gauge value of the given metric to the SDK. Invoked on each collection by
   * the SDK, which keeps idle series alive. Only the series of this metric are visited.
   */
  private void reportGaugeValues(ObservableDoubleMeasurement measurement, String metricName) {
    if (disabled) {
      // The exporter was disabled after the gauges had been registered. The SDK keeps invoking
      // the callback, but the cached values are stale from then on, so nothing is reported.
      return;
    }
    Map<Attributes, Double> series = gaugeValues.get(metricName);
    if (series == null) {
      return;
    }
    series.forEach((attributes, value) -> measurement.record(value, attributes));
  }

  @Override
  public String response() {
    // Return simple status information since we're only using API layer
    int counterCount = counterMap.size();
    int gaugeCount = gaugeMap.size();

    String meterStatus = getMeter() != null ? METER_NAME : "not initialized";
    return String.format(
        "OpenTelemetry metrics exporter status - Counters: %d, Gauges: %d, Meter: %s", counterCount,
        gaugeCount, meterStatus);
  }

  /**
   * Resolves the meter from the currently registered global OpenTelemetry instance, without
   * claiming the global slot. The global is re-resolved on every call so that the exporter picks up
   * the application SDK once it is registered.
   *
   * @return the meter, or {@code null} when no OpenTelemetry SDK is registered yet
   */
  private Meter getMeter() {
    try {
      OpenTelemetry openTelemetry = GlobalLookup.registeredOpenTelemetry();
      if (openTelemetry == null) {
        logMeterUnavailableOnce();
        return null;
      }
      MeterProvider meterProvider = openTelemetry.getMeterProvider();
      if (meterProvider == null) {
        logMeterUnavailableOnce();
        return null;
      }
      Meter meter = meterProvider.meterBuilder(METER_NAME).build();
      if (meterUnavailable) {
        meterUnavailable = false;
        logger.info("OpenTelemetry meter '{}' is available again, metrics are exported",
            METER_NAME);
      }
      return meter;
    } catch (NoClassDefFoundError | NoSuchMethodError e) {
      // The OpenTelemetry API is absent or incompatible. The exporter cannot work at all, so it
      // disables itself instead of failing on every collection tick.
      disable("The OpenTelemetry API is missing or incompatible with this exporter", e);
      return null;
    } catch (IllegalStateException e) {
      // The global instance cannot be inspected, for example because the runtime denied the
      // reflective access. Buffering samples would never resolve that, so the exporter is
      // disabled with an actionable message.
      disable("The global OpenTelemetry instance cannot be inspected", e);
      return null;
    } catch (Throwable t) {
      // Degrade instead of failing the caller's configuration access.
      logMeterUnavailableOnce(t);
      return null;
    }
  }

  /**
   * Disables the exporter and reports the reason once.
   */
  private void disable(String reason, Throwable cause) {
    if (disabled) {
      return;
    }
    disabled = true;
    // The SDK may keep invoking the callbacks of the gauges that were registered before. Closing
    // them stops the SDK from asking for values that are stale from now on.
    for (ObservableDoubleGauge gauge : gaugeMap.values()) {
      try {
        gauge.close();
      } catch (Throwable t) {
        // The gauge could not be closed, the callback reports nothing anyway.
      }
    }
    gaugeMap.clear();
    if (cause == null) {
      logger.warn("Apollo client metrics are not exported through OpenTelemetry because {}. "
          + "The exporter has been disabled.", reason);
    } else {
      logger.warn("Apollo client metrics are not exported through OpenTelemetry because {}. "
          + "The exporter has been disabled.", reason, cause);
    }
  }

  private void logMeterUnavailableOnce() {
    if (!meterUnavailable) {
      meterUnavailable = true;
      logger.warn(
          "No OpenTelemetry SDK is registered yet, Apollo client metrics are buffered until one "
              + "becomes available. Register an OpenTelemetry SDK with "
              + "OpenTelemetrySdk.buildAndRegisterGlobal(), and make sure the OpenTelemetry API on "
              + "the classpath is at least 1.37.0.");
    }
  }

  private void logMeterUnavailableOnce(Throwable cause) {
    if (!meterUnavailable) {
      meterUnavailable = true;
      logger.warn(
          "The OpenTelemetry global instance cannot be used, Apollo client metrics are buffered "
              + "until a compatible OpenTelemetry API and SDK are available. Make sure the "
              + "OpenTelemetry API on the classpath is at least 1.37.0.",
          cause);
    }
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
   * Resolves the registered global OpenTelemetry instance without claiming the global slot.
   *
   * <p>The lookup lives in its own class on purpose: it is only initialized when a meter is
   * actually needed, so the exporter itself stays loadable when the OpenTelemetry API is absent
   * from the classpath.
   */
  private static final class GlobalLookup {

    /**
     * {@code GlobalOpenTelemetry.getOrNoop()}, available from OpenTelemetry 1.57.0 on. {@code null}
     * when the runtime API version does not provide it.
     */
    private static final Method GET_OR_NOOP = findGetOrNoop();

    /**
     * The field holding the registered global instance, used as a fallback on API versions without
     * {@code getOrNoop()} so that the slot can be inspected without being claimed.
     */
    private static final Field REGISTERED = findRegisteredField();

    /**
     * Whether the OpenTelemetry Java Agent may provide the global instance.
     *
     * <p>The agent intercepts {@code GlobalOpenTelemetry.get()} and answers with its own instance,
     * while the private field of {@code GlobalOpenTelemetry} stays null. Reading the field alone
     * would therefore report "no SDK registered" although the agent provides a working one.
     *
     * <p>Using {@code get()} is opt-in, because on a plain runtime it registers a no-op instance
     * as a side effect, which would break a later {@code buildAndRegisterGlobal()}. When the option
     * is enabled the exporter asks for the instance anyway, so that an agent managed runtime works
     * as well.
     *
     * <p>The option is read on every lookup, so that it can also be set at runtime.
     */
    static boolean isAgentAllowed() {
      return Boolean.getBoolean(AGENT_OPTION);
    }

    /**
     * Returns the registered global instance, or {@code null} when nothing is registered yet.
     *
     * @throws IllegalStateException when the runtime denied access to the global instance, so that
     *         the caller can disable the exporter with an actionable message instead of silently
     *         buffering samples forever
     */
    static OpenTelemetry registeredOpenTelemetry() {
      return registeredOpenTelemetry(GET_OR_NOOP, REGISTERED);
    }

    /**
     * Resolves the registered global instance.
     *
     * <p>The lookup is a separate method so that both branches can be exercised from a test: the
     * current API takes the {@code getOrNoop()} path, while an older API takes the legacy path
     * that reads the private field.
     *
     * @param getOrNoop the {@code getOrNoop()} method, {@code null} on an API version without it
     * @param registeredField the field holding the registered instance
     * @return the registered global instance, or {@code null} when nothing is registered yet
     */
    static OpenTelemetry registeredOpenTelemetry(Method getOrNoop, Field registeredField) {
      // The agent option takes precedence over the API lookup. With the Java Agent the global
      // instance is provided by instrumentation, so getOrNoop() may report a no-op even when the
      // API version has it, while get() answers with a working instance.
      if (isAgentAllowed()) {
        return registeredOpenTelemetry(registeredField);
      }
      if (getOrNoop != null) {
        try {
          OpenTelemetry openTelemetry = (OpenTelemetry) getOrNoop.invoke(null);
          return openTelemetry == OpenTelemetry.noop() ? null : openTelemetry;
        } catch (Exception e) {
          throw new IllegalStateException("GlobalOpenTelemetry.getOrNoop() failed", e);
        }
      }
      return registeredOpenTelemetry(registeredField);
    }

    /**
     * Reads the registered global instance from the private field, for API versions without
     * {@code getOrNoop()}.
     *
     * <p>The lookup is a separate method so that it can be exercised with a field of a different
     * class, which is what the legacy path does at runtime.
     *
     * @param registeredField the field holding the registered instance, {@code null} when the
     *        reflective access was denied
     * @return the registered global instance, or {@code null} when nothing is registered yet
     * @throws IllegalStateException when the field cannot be read, so that the caller can disable
     *         the exporter with an actionable message instead of silently buffering samples
     *         forever
     */
    static OpenTelemetry registeredOpenTelemetry(Field registeredField) {
      if (registeredField == null) {
        throw new IllegalStateException("The global OpenTelemetry instance cannot be inspected on "
            + "this OpenTelemetry API version: access to the private field of "
            + "GlobalOpenTelemetry was denied. Use OpenTelemetry 1.57.0 or later, or open the "
            + "package for reflective access.");
      }
      // Legacy API version: read the registered instance directly. This must not go through
      // GlobalOpenTelemetry.get(), because that accessor claims the global slot with a no-op
      // instance when nothing is registered, which would break a later buildAndRegisterGlobal().
      try {
        Object registered = registeredField.get(null);
        if (registered == null && !isAgentAllowed()) {
          return null;
        }
        // Something is registered already, so the accessor cannot claim anything new. With the
        // agent option enabled this is also the way to reach an instance that the agent provides
        // without ever being written to the private field.
        OpenTelemetry openTelemetry = GlobalOpenTelemetry.get();
        return openTelemetry == OpenTelemetry.noop() ? null : openTelemetry;
      } catch (Exception e) {
        throw new IllegalStateException("GlobalOpenTelemetry instance lookup failed", e);
      }
    }

    private static Method findGetOrNoop() {
      try {
        return GlobalOpenTelemetry.class.getMethod("getOrNoop");
      } catch (Throwable t) {
        return null;
      }
    }

    private static Field findRegisteredField() {
      try {
        Field field = GlobalOpenTelemetry.class.getDeclaredField("globalOpenTelemetry");
        field.setAccessible(true);
        return field;
      } catch (Throwable t) {
        return null;
      }
    }
  }

  /**
   * Identifies a series by its metric name and attribute set.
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
