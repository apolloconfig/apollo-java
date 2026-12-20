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
import static java.nio.charset.StandardCharsets.UTF_8;

import com.ctrip.framework.apollo.Config;
import com.ctrip.framework.apollo.ConfigService;
import com.ctrip.framework.apollo.enums.ConfigSourceType;
import com.ctrip.framework.apollo.openapi.client.ApolloOpenApiClient;
import com.ctrip.framework.apollo.openapi.client.exception.ApolloOpenApiException;
import com.ctrip.framework.apollo.openapi.dto.NamespaceReleaseDTO;
import com.ctrip.framework.apollo.openapi.dto.OpenAppDTO;
import com.ctrip.framework.apollo.openapi.dto.OpenAppNamespaceDTO;
import com.ctrip.framework.apollo.openapi.dto.OpenCreateAppDTO;
import com.ctrip.framework.apollo.openapi.dto.OpenItemDTO;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Separate JVMs ensure each cold start reads from the intended source. */
public final class SdkCheck {
  private static final String A = System.getProperty("app.id");
  private static final String B = A + "-b";
  private static final String USER = "apollo";
  private static final String ENV = "LOCAL";
  private static final String CLUSTER = "default";
  private static final String NS = "application";
  private static final String KEY = "smoke.flag";
  private static final String FILE = "shared.yml";
  private static final String PORTAL = "http://127.0.0.1:8070";

  // Stock test account of the disposable in-memory Quick Start instance.
  private static final String AUTH =
      "Basic " + Base64.getEncoder().encodeToString("apollo:admin".getBytes(UTF_8));
  private static final ApolloOpenApiClient API = client(AUTH);

  private static ApolloOpenApiClient client(String auth) {
    return ApolloOpenApiClient.newBuilder().withPortalUrl(PORTAL).withToken(auth)
        .withConnectTimeout(3000).withReadTimeout(15000).build();
  }

  // Set up fixtures for operations outside the Java OpenAPI client's API.
  private static String post(String path, String body) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(PORTAL + "/openapi/v1/" + path))
        .header("Content-Type", "application/json").header("Authorization", AUTH)
        .timeout(Duration.ofSeconds(15)).POST(HttpRequest.BodyPublishers.ofString(body)).build();
    var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    check(response.statusCode() == 200, path + " returned HTTP " + response.statusCode());
    return response.body();
  }

  private static void check(boolean ok, String what) {
    if (!ok) {
      throw new AssertionError(what);
    }
  }

  private static void create(String id) {
    OpenAppDTO app = new OpenAppDTO();
    app.setAppId(id);
    app.setName(id);
    app.setOrgId("TEST1");
    app.setOrgName("Sample Department 1");
    app.setOwnerName(USER);
    app.setOwnerEmail("apollo@localhost");
    OpenCreateAppDTO req = new OpenCreateAppDTO();
    req.setApp(app);
    req.setAdmins(Set.of(USER));
    req.setAssignAppRoleToSelf(true);
    API.createApp(req);
  }

  private static String namespace(String app, String name, boolean shared) {
    OpenAppNamespaceDTO dto = new OpenAppNamespaceDTO();
    dto.setName(name);
    dto.setAppId(app);
    dto.setFormat(shared ? "properties" : "yml");
    dto.setPublic(shared);
    dto.setDataChangeCreatedBy(USER);
    return API.createAppNamespace(dto).getName();
  }

  private static void draft(String app, String ns, String v) {
    OpenItemDTO item = new OpenItemDTO();
    item.setKey(ns.equals(FILE) ? "content" : KEY);
    item.setValue(ns.equals(FILE) ? "owner: " + v + "\n" : v);
    item.setDataChangeCreatedBy(USER);
    API.createOrUpdateItem(app, ENV, CLUSTER, ns, item);
  }

  private static long release(String app, String ns, String v) {
    NamespaceReleaseDTO dto = new NamespaceReleaseDTO();
    dto.setReleaseTitle("sdk-" + v);
    dto.setReleasedBy(USER);
    long id = API.publishNamespace(app, ENV, CLUSTER, ns, dto).getId();
    check(id > 0, "missing release ID");
    return id;
  }

  private static void put(String app, String ns, String v) {
    draft(app, ns, v);
    release(app, ns, v);
  }

  private static LinkedBlockingQueue<String> changes(Config cfg, String key) {
    var events = new LinkedBlockingQueue<String>();
    cfg.addChangeListener(e -> {
      if (e.isChanged(key)) {
        var c = e.getChange(key);
        events.add(c.getOldValue() + "->" + c.getNewValue());
      }
    });
    return events;
  }

  private static void await(LinkedBlockingQueue<String> events, String expected) throws Exception {
    String actual = events.poll(35, TimeUnit.SECONDS);
    check(expected.equals(actual), "expected " + expected + ", got " + actual);
    System.out.println("  listener " + actual);
  }

  private static void confirm(Config cfg, String key, String v) {
    var actual = cfg.getProperty(key, "<missing>");
    check(v.equals(actual), key + " expected " + v + ", got " + actual);
  }

  private static void online() throws Exception {
    Config cfg = ConfigService.getAppConfig();
    confirm(cfg, KEY, "v1");
    check(cfg.getSourceType() == ConfigSourceType.REMOTE, "cold start source");
    var q = changes(cfg, KEY);
    draft(A, NS, "v2");
    check("v2".equals(API.getItem(A, ENV, CLUSTER, NS, KEY).getValue()), "draft not saved");
    check("v1".equals(API.getLatestActiveRelease(A, ENV, CLUSTER, NS)
        .getConfigurations().get(KEY)), "draft leaked into latest release");
    check(q.poll(1500, TimeUnit.MILLISECONDS) == null, "draft event");
    confirm(cfg, KEY, "v1");
    long id = release(A, NS, "v2");
    await(q, "v1->v2");
    confirm(cfg, KEY, "v2");
    API.rollbackRelease(ENV, id, USER);
    await(q, "v2->v1");
    confirm(cfg, KEY, "v1");
    System.out.println("PASS remote read, unpublished draft, publish and rollback");
  }

  private static void isolate() throws Exception {
    Config a = ConfigService.getConfig(A, FILE);
    Config b = ConfigService.getConfig(B, FILE);
    confirm(a, "owner", "alpha");
    confirm(b, "owner", "beta");
    var qa = changes(a, "owner");
    var qb = changes(b, "owner");
    put(B, FILE, "beta2");
    await(qb, "beta->beta2");
    check(qa.poll(1000, TimeUnit.MILLISECONDS) == null, "wrong application received event");
    confirm(a, "owner", "alpha");
    confirm(b, "owner", "beta2");
    System.out.println("PASS same YML namespace, different AppIds and isolated events");
  }

  private static void linked() throws Exception {
    String pub = namespace(A, "publicsdk", true);
    String body = """
        [{"appId":"%s","env":"LOCAL","clusterName":"default","appNamespaceName":"%s"}]
        """.formatted(B, pub);
    post("namespaces?operator=" + USER, body);
    var one = API.getNamespace(B, ENV, CLUSTER, pub, true, true);
    var many = API.getNamespaces(B, ENV, CLUSTER, true, true).stream()
        .filter(n -> pub.equals(n.getNamespaceName())).findFirst().orElseThrow();
    for (var n : List.of(one, many)) {
      check(n.getExtendInfo() != null && A.equals(n.getExtendInfo().getParentAppId()), "parentAppId");
    }
    check(pub.equals(API.getNamespace(B, ENV, CLUSTER, pub).getNamespaceName()), "legacy read");
    System.out.println("PASS OpenAPI namespace, list, parentAppId and legacy read");
  }

  private static void permissions() throws Exception {
    // The disposable H2 database and the token disappear with the server.
    String json = """
        {"name":"sdk-read-only","operations":["config:read"],"appIds":["%s"],
         "envs":["LOCAL"],"expires":"%s"}
        """.formatted(A, Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MILLIS));
    String body = post("user-tokens", json);
    String token = JsonParser.parseString(body).getAsJsonObject().get("tokenValue").getAsString();
    var reader = client("Bearer " + token);
    var item = reader.getItem(A, ENV, CLUSTER, NS, KEY);
    String original = item.getValue();
    check(original != null, "authorized read returned no value");
    item.setValue("must-not-be-saved");
    item.setDataChangeLastModifiedBy(USER);
    try {
      reader.updateItem(A, ENV, CLUSTER, NS, item);
      throw new AssertionError("read-only token was able to write");
    } catch (RuntimeException e) {
      Throwable cause = e;
      while (cause.getCause() != null) {
        cause = cause.getCause();
      }
      check(cause instanceof ApolloOpenApiException http && http.getStatus() == 403,
          "expected HTTP 403 for read-only token, got " + cause.getClass().getName());
    }
    check(original.equals(API.getItem(A, ENV, CLUSTER, NS, KEY).getValue()), "denied write persisted");
    System.out.println("PASS read-only token can read, write returns 403, value unchanged");
  }

  public static void main(String[] args) throws Exception {
    switch (args[0]) {
      case "setup" -> {
        for (String id : List.of(A, B)) {
          create(id);
          put(id, NS, "v1");
          check(FILE.equals(namespace(id, "shared", false)), "YML namespace name");
          put(id, FILE, id.equals(A) ? "alpha" : "beta");
        }
        System.out.println("PASS seeded " + A + " and " + B + " via ApolloOpenApiClient");
      }
      case "publish" -> put(A, NS, args[1]);
      case "online" -> online();
      case "isolate" -> isolate();
      case "linked" -> linked();
      case "permissions" -> permissions();
      case "recover" -> {
        Config cfg = ConfigService.getAppConfig();
        confirm(cfg, KEY, "v1");
        check(cfg.getSourceType() == ConfigSourceType.LOCAL, "cache did not load");
        var q = changes(cfg, KEY);
        Files.createFile(Path.of("ready"));
        await(q, "v1->v3");
        confirm(cfg, KEY, "v3");
        check(cfg.getSourceType() == ConfigSourceType.REMOTE, "remote did not recover");
        System.out.println("PASS cached v1 -> reconnected v3 in one JVM");
      }
      case "offline", "empty" -> {
        Config cfg = ConfigService.getAppConfig();
        boolean cached = args[0].equals("offline");
        confirm(cfg, KEY, cached ? "v1" : "<missing>");
        var expected = cached ? ConfigSourceType.LOCAL : ConfigSourceType.NONE;
        check(cfg.getSourceType() == expected, "expected " + expected + ", got " + cfg.getSourceType());
        System.out.println("PASS offline " + cfg.getSourceType());
      }
      default -> throw new IllegalArgumentException(args[0]);
    }
  }
}
