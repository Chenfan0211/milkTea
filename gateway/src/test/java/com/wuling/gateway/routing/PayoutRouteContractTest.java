package com.wuling.gateway.routing;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
class PayoutRouteContractTest {
    @Test void callbackRoutesPrecedeDefaultServer() throws Exception {
        for (String name : new String[]{"application.yml","application-dev.yml"}) {
            String cfg = Files.readString(Path.of("src/main/resources",name));
            int fallback = cfg.lastIndexOf("Path=/api/v1/**");
            assertTrue(fallback > 0);
            for (String path : new String[]{"/api/v1/app/payout/notify","/api/v1/app/yeepay/**"}) {
                String pathLine = cfg.lines().filter(line -> line.contains("Path=") && line.contains(path)).findFirst().orElseThrow();
                int route = cfg.indexOf(pathLine);
                assertTrue(route > 0 && route < fallback);
                String definition = cfg.substring(cfg.lastIndexOf("- id:",route),route);
                assertTrue(definition.contains("- id: trade-app") && (definition.contains("lb://wuling-trade-service") || definition.contains("http://127.0.0.1:8084")));
            }
        }
    }
}
