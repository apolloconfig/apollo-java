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
package com.ctrip.framework.apollo.openapi.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ApolloOpenApiClientStickySessionTest {

  private HttpServer server;
  private final AtomicReference<String> secondRequestCookie = new AtomicReference<>();
  private int requestCount;

  @Before
  public void setUp() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/openapi/v1/apps", exchange -> {
      requestCount++;
      if (requestCount == 2) {
        secondRequestCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
      }
      byte[] body = "[]".getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Set-Cookie", "SERVERID=node-1; Path=/");
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
  }

  @After
  public void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  public void doesNotReplayLoadBalancerStickyCookie() {
    String portalUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    ApolloOpenApiClient client = ApolloOpenApiClient.newBuilder().withPortalUrl(portalUrl)
        .withToken("token").build();

    client.getAllApps();
    client.getAllApps();

    assertEquals(2, requestCount);
    assertNull(secondRequestCookie.get());
  }
}
