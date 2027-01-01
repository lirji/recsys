import com.lrj.authz.protocol.AuthzEngine;
import com.lrj.authz.sdk.RemoteAuthzEngine;
import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.platform.security.*;
import com.sun.net.httpserver.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.web.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Duration;

/** 专项 14 回环测试宿主。只装配正式签名、范围和权限守卫，最小写仅写入隔离演练表。 */
public class Batch2IdentityHost {
    private final String scope = System.getenv("RECSYS_INTEGRATION_SCOPE");
    private final AuthProperties props = new AuthProperties();
    private final PersonalAccess personal;
    private final AdvertiserAuthz ads;
    private final ResourceAccess console;
    private final Connection db;

    Batch2IdentityHost() throws Exception {
        props.setInternalSecret(System.getenv("RECSYS_INTERNAL_SECRET"));
        personal = new PersonalAccess(props, scope);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("engine", new RemoteAuthzEngine(System.getenv("AUTHZ_SERVER_URL"),
                System.getenv("AUTHZ_CLIENT_TOKEN"), Duration.ofSeconds(1), Duration.ofSeconds(3)));
        var engine = beans.getBeanProvider(AuthzEngine.class);
        ads = new AdvertiserAuthz(System.getenv("RECSYS_AUTHZ_MODE"), engine);
        console = new ResourceAccess(props, engine, scope);
        db = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + System.getenv("RX_PORT") +
                "/identity?connectTimeout=3&socketTimeout=5", "postgres", System.getenv("RX_PASSWORD"));
    }

    /** 先验来源及有效期限，再分开检查会话许可。 */
    private int personal(String path) throws SQLException {
        var who = personal.current();
        try (var query = db.prepareStatement("SELECT sessions FROM preferences_v1.preference_head " +
                "WHERE scope=? AND subject=? AND source=? AND enabled AND valid_until>now()")) {
            query.setString(1, scope);
            query.setString(2, who.subject());
            query.setString(3, who.source());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return 403;
                if (path.contains("/sessions/") && (!rows.getBoolean(1) || who.device().equals("-"))) return 403;
                return 200;
            }
        }
    }

    private int decide(String method, String path) throws SQLException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) return 401;
        if (path.equals("/api/me/preferences") || path.equals("/api/me/sessions/check")) return personal(path);
        if (path.equals("/api/console/identity/7")) {
            console.require("incident", "7", "view");
            return 200;
        }
        if (!path.matches("/api/advertiser/[78]/identity/(read(/1)?|make/[13]|review/2)")) return 404;
        var parts = path.split("/");
        long object = Long.parseLong(parts[3]);
        boolean write = method.equals("POST");
        String action = write ? parts[5] : "read";
        if (!ads.pilotAllowed(scope, object, "finance_" + action, write)) return 403;
        if (write) {
            try (var stmt = db.prepareStatement("INSERT INTO rehearsal VALUES(?, ?, ?) ON CONFLICT DO NOTHING")) {
                stmt.setLong(1, object);
                stmt.setString(2, parts[6]);
                stmt.setString(3, ads.catalogActor());
                stmt.executeUpdate();
            }
        }
        if (parts.length == 7) {
            try (var stmt = db.prepareStatement("SELECT actor FROM rehearsal WHERE object_id=? AND command_id=?")) {
                stmt.setLong(1, object);
                stmt.setString(2, parts[6]);
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next() || !rows.getString(1).equals(ads.catalogActor())) return 404;
                }
            }
        }
        return 200;
    }

    /** HTTP 适配层保留原路径、请求头和方法，拒绝任何终端凭据下传。 */
    private void handle(HttpExchange exchange) throws java.io.IOException {
        String path = exchange.getRequestURI().getPath();
        int[] status = {500};
        try {
            if (exchange.getRequestHeaders().containsKey("Authorization")) throw new IllegalStateException();
            var request = new MockHttpServletRequest(exchange.getRequestMethod(), path);
            exchange.getRequestHeaders().forEach((key, values) -> values.forEach(v -> request.addHeader(key, v)));
            new InternalTokenAuthFilter(props).doFilter(request, new MockHttpServletResponse(), (req, res) -> {
                try {
                    status[0] = decide(exchange.getRequestMethod(), path);
                } catch (SQLException failure) {
                    throw new java.io.IOException(failure);
                }
            });
        } catch (ResponseStatusException denied) {
            status[0] = denied.getStatusCode().value();
        } catch (Exception error) {
            System.err.println(error.getClass().getName());
        } finally {
            SecurityContextHolder.clearContext();
        }
        byte[] bytes = status[0] == 200 ? scope.getBytes(StandardCharsets.UTF_8) : new byte[0];
        exchange.getResponseHeaders().set("X-Identity-Decision", "service");
        exchange.sendResponseHeaders(status[0], bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }

    public static void main(String[] args) throws Exception {
        var host = new Batch2IdentityHost();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])), 8);
        server.createContext("/api/", host::handle);
        server.start();
    }
}
