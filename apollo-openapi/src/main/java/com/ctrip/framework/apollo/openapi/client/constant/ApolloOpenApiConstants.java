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
package com.ctrip.framework.apollo.openapi.client.constant;

public interface ApolloOpenApiConstants {
  int DEFAULT_CONNECT_TIMEOUT = 1000; // 1 second
  int DEFAULT_READ_TIMEOUT = 5000; // 5 seconds
  // Recycle pooled connections so a keep-alive connection is not pinned to one Portal node.
  int CONNECTION_TIME_TO_LIVE_SECONDS = 30;
  int IDLE_CONNECTION_EVICT_SECONDS = 30;
  int MAX_CONNECTIONS_PER_ROUTE = 20;
  int MAX_CONNECTIONS_TOTAL = 50;
  String OPEN_API_V1_PREFIX = "/openapi/v1";
  String JSON_DATE_FORMAT = "yyyy-MM-dd'T'HH:mm:ss.SSSZ";

}
