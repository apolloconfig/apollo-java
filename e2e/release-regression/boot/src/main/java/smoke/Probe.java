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
package smoke;

import com.ctrip.framework.apollo.ConfigService;
import com.ctrip.framework.apollo.enums.ConfigSourceType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootVersion;
import org.springframework.context.annotation.Configuration;

@Configuration
public class Probe {
  public static void main(String[] args) throws Exception {
    try (var ctx = SpringApplication.run(Probe.class, args)) {
      var cfg = ConfigService.getAppConfig();
      var env = ctx.getEnvironment();
      String key = "smoke.flag";
      String expect = System.getProperty("expect");
      String next = System.getProperty("next");
      var source = next == null ? ConfigSourceType.LOCAL : ConfigSourceType.REMOTE;
      if (!expect.equals(cfg.getProperty(key, null)) || !expect.equals(env.getProperty(key))
          || source != cfg.getSourceType()) {
        throw new AssertionError("Expected " + expect + " from " + source + ", got "
            + cfg.getProperty(key, null) + "/" + env.getProperty(key) + "/" + cfg.getSourceType());
      }
      if (next != null) {
        var seen = new LinkedBlockingQueue<String>();
        cfg.addChangeListener(e -> {
          if (e.isChanged(key)) {
            seen.add(e.getChange(key).getOldValue() + "->" + e.getChange(key).getNewValue());
          }
        });
        Files.createFile(Path.of("ready"));
        String evt = seen.poll(35, TimeUnit.SECONDS);
        if (!(expect + "->" + next).equals(evt) || !next.equals(cfg.getProperty(key, null))
            || !next.equals(env.getProperty(key))) {
          throw new AssertionError("Expected " + expect + "->" + next + ", got " + evt
              + ", SDK " + cfg.getProperty(key, null) + ", Spring " + env.getProperty(key));
        }
      }
      System.out.println("PASS Boot " + SpringBootVersion.getVersion() + " " + source
          + " " + expect + (next == null ? "" : "->" + next));
    }
  }
}
