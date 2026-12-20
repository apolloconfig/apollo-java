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
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ApolloOpenApiClientStickySessionTest {

  private static final byte[] KEEP_ALIVE_RESPONSE =
      ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n[]")
          .getBytes(StandardCharsets.UTF_8);

  private HttpServer server;
  private final AtomicReference<String> secondRequestCookie = new AtomicReference<>();
  private final AtomicInteger requestCount = new AtomicInteger();

  @Before
  public void setUp() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/openapi/v1/apps", exchange -> {
      int count = requestCount.incrementAndGet();
      if (count == 2) {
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
    ApolloOpenApiClient client =
        ApolloOpenApiClient.newBuilder().withPortalUrl(portalUrl).withToken("token").build();

    client.getAllApps();
    client.getAllApps();

    assertEquals(2, requestCount.get());
    assertNull(secondRequestCookie.get());
  }

  @Test
  public void opensNewConnectionAfterTimeToLive() throws Exception {
    try (ServerSocket serverSocket = new ServerSocket()) {
      serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
      AtomicInteger acceptedConnections = new AtomicInteger();
      Thread acceptor =
          new Thread(() -> acceptKeepAliveConnections(serverSocket, acceptedConnections));
      acceptor.setDaemon(true);
      acceptor.start();

      String portalUrl = "http://127.0.0.1:" + serverSocket.getLocalPort();
      ApolloOpenApiClient client = ApolloOpenApiClient.newBuilder().withPortalUrl(portalUrl)
          .withToken("token").withConnectionTimeToLive(1, TimeUnit.SECONDS).build();

      client.getAllApps();
      client.getAllApps();
      assertEquals(1, acceptedConnections.get());

      Thread.sleep(1500);
      client.getAllApps();
      assertTrue(acceptedConnections.get() >= 2);
    }
  }

  private static void acceptKeepAliveConnections(ServerSocket serverSocket,
      AtomicInteger acceptedConnections) {
    while (!serverSocket.isClosed()) {
      try {
        Socket socket = serverSocket.accept();
        acceptedConnections.incrementAndGet();
        Thread handler = new Thread(() -> serveKeepAlive(socket));
        handler.setDaemon(true);
        handler.start();
      } catch (IOException ex) {
        return;
      }
    }
  }

  private static void serveKeepAlive(Socket socket) {
    try (Socket ignored = socket) {
      socket.setSoTimeout(5000);
      InputStream in = socket.getInputStream();
      OutputStream out = socket.getOutputStream();
      while (readHeaders(in)) {
        out.write(KEEP_ALIVE_RESPONSE);
        out.flush();
      }
    } catch (IOException ex) {
      // The client closes the socket when the pooled connection expires.
    }
  }

  private static boolean readHeaders(InputStream in) throws IOException {
    int matched = 0;
    int[] headerEnd = {'\r', '\n', '\r', '\n'};
    int value;
    while ((value = in.read()) != -1) {
      matched = value == headerEnd[matched] ? matched + 1 : 0;
      if (matched == headerEnd.length) {
        return true;
      }
    }
    return false;
  }
}
