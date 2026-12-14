Changes by Version
==================
Release Notes.

Apollo Java 2.6.0

------------------

* [Fix Apollo client local cache fallback for Spring Boot 3 executable JARs](https://github.com/apolloconfig/apollo-java/pull/136)
* [Fix `ConfigService.getConfig(appId, namespace)` returning the default app's configuration for YAML and YML namespaces](https://github.com/apolloconfig/apollo-java/pull/140)
* [Support `extendInfo`/`parentAppId` in OpenAPI `getNamespace(s)` client calls](https://github.com/apolloconfig/apollo-java/pull/144)
* [Export Apollo client metrics through OpenTelemetry, without claiming the global OpenTelemetry slot and with gauges that survive idle collections](https://github.com/apolloconfig/apollo-java/pull/149) (requires `apollo.client.monitor.enabled=true`)
* [Add an opt-in JUL to SLF4J bridge for MockWebServer logs](https://github.com/apolloconfig/apollo-java/pull/147)
* [Export Apollo client metrics through OpenTelemetry, without claiming the global OpenTelemetry slot and with gauges that survive idle collections](https://github.com/apolloconfig/apollo-java/pull/149) (requires `apollo.client.monitor.enabled=true`)
* [Fix Apollo bootstrap initialization on Spring Boot 4.2](https://github.com/apolloconfig/apollo-java/pull/152)
* [Stop the OpenAPI client from replaying load-balancer sticky cookies and keeping connections forever](https://github.com/apolloconfig/apollo-java/pull/153)

------------------
All issues and pull requests are [here](https://github.com/apolloconfig/apollo-java/milestone/6?closed=1)
