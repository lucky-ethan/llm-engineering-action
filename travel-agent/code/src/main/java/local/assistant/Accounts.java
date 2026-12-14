package local.assistant;

import jakarta.servlet.http.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.*;
import java.time.Duration;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static local.assistant.DeskStore.*;

record Account(String id, String name, String department, boolean admin) {
    void requireAdmin() {
        if (!admin) throw new AccessFault(403, "只有工作区管理员可以执行此操作。");
    }
}

final class AccessFault extends RuntimeException {
    final int status;
    AccessFault(int status, String message) { super(message); this.status = status; }
    static AccessFault missing() { return new AccessFault(404, "未找到可访问的记录。"); }
    static AccessFault busy() { return new AccessFault(409, "当前对话正在处理或已变更，请刷新后继续。"); }
}

@RestControllerAdvice
final class DeskErrors {
    @ExceptionHandler(AccessFault.class)
    ResponseEntity<?> denied(AccessFault e) {
        return ResponseEntity.status(e.status).body(Map.of("message", e.getMessage()));
    }
    @ExceptionHandler(DeskStore.Duplicate.class)
    ResponseEntity<?> duplicate() {
        return ResponseEntity.status(409).body(Map.of("message", "记录已存在，请刷新后重试。"));
    }
    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> badInput(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("message", Objects.toString(e.getMessage(),"参数无效。")));
    }
    @ExceptionHandler(DeskStore.Failure.class)
    ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).body(Map.of("message", "数据库暂不可用，请稍后重试。"));
    }
}

/** A ticket identifies a server-side account. Client-supplied user IDs never select a data scope. */
@RestController
@RequestMapping("/api")
final class Accounts implements WebMvcConfigurer, HandlerInterceptor {
    private static final Duration TTL = Duration.ofDays(14);
    private static final SecureRandom RANDOM = new SecureRandom();
    private final DeskStore db;
    private final String cookie;
    private final ArrayDeque<Long> attempts = new ArrayDeque<>();

    Accounts(DeskStore db, @org.springframework.beans.factory.annotation.Value("${server.port}") int port) {
        this.db = db;
        this.cookie = "desk_" + port;
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    @Override public boolean preHandle(HttpServletRequest req, HttpServletResponse response, Object handler) {
        response.setHeader("Cache-Control", "no-store");
        String origin = req.getHeader("Origin");
        String host = req.getServerName();
        if (!(host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]"))
                || (origin != null && !origin.equals(req.getScheme() + "://" + req.getHeader("Host")))
                || "cross-site".equals(req.getHeader("Sec-Fetch-Site"))) {
            throw new AccessFault(403, "只允许从本机同源访问。");
        }
        if (req.getDispatcherType() == jakarta.servlet.DispatcherType.ASYNC) return true;
        if (req.getRequestURI().startsWith("/api/auth/")) return true;
        if (req.getRequestURI().equals("/api/status")) return true;
        Account user = resolve(req);
        if (user == null) throw new AccessFault(401, "请先登录工作区。");
        req.setAttribute("account", user);
        return true;
    }

    private String ticket(HttpServletRequest req) {
        if (req.getCookies() != null) for (var entry : req.getCookies()) {
            if (cookie.equals(entry.getName())) return KnowledgeBase.digest(entry.getValue().getBytes(UTF_8));
        }
        return "";
    }

    private static Account user(java.sql.ResultSet rs) throws java.sql.SQLException {
        String id = rs.getString(1);
        return new Account(id, rs.getString(2), rs.getString(3), OWNER.equals(id));
    }

    private Account resolve(HttpServletRequest req) {
        return db.one("SELECT u.id,u.login,u.team FROM desk_users u JOIN desk_tickets t ON t.uid=u.id WHERE t.digest=? AND t.expires>?",
                Accounts::user, ticket(req), now());
    }

    private synchronized void protect() {
        long cutoff = now() - 60_000;
        while (!attempts.isEmpty() && attempts.getFirst() < cutoff) attempts.removeFirst();
        if (attempts.size() >= 40) throw new AccessFault(429, "登录尝试过于频繁，请稍后重试。");
        attempts.addLast(now());
    }

    private static byte[] derive(String password, String salt) {
        var spec = new PBEKeySpec(password.toCharArray(), HexFormat.of().parseHex(salt), 600000, 256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
        finally { spec.clearPassword(); }
    }

    record Credentials(String name, String password) {
        void check() {
            if (name == null || !name.matches("[\\p{IsHan}a-zA-Z0-9_.-]{2,32}"))
                throw new IllegalArgumentException("账号为 2～32 个汉字、字母、数字或 _ . -");
            if (password == null || password.isBlank() || password.length() < 8 || password.length() > 128)
                throw new IllegalArgumentException("密码须为 8～128 个字符。");
        }
        @Override public String toString() { return "Credentials[redacted]"; }
    }
    record Identity(Account account, boolean firstRun) {}
    @GetMapping("/auth/me")
    Identity identity(HttpServletRequest req) {
        return new Identity(resolve(req), noAccounts());
    }
    private boolean noAccounts() {
        return db.one("SELECT COUNT(*) FROM desk_users", r -> r.getLong(1)) == 0L;
    }

    @PostMapping("/auth/register")
    Account register(@RequestBody Credentials credentials, HttpServletRequest request, HttpServletResponse response) {
        protect();
        credentials.check();
        String salt = id();
        String secret = salt + "." + HexFormat.of().formatHex(derive(credentials.password, salt));
        Account account = db.atomic(() -> {
            db.one("SELECT v FROM desk_meta WHERE k='edition' FOR UPDATE", rs -> rs.getString(1));
            boolean first = noAccounts();
            var created = new Account(first ? OWNER : id(), credentials.name, "", first);
            try {
                db.execute("INSERT INTO desk_users(id,login,secret,team,created) VALUES(?,?,?,?,?)",
                        created.id(), created.name(), secret, "", now());
            } catch (DeskStore.Duplicate duplicate) { throw new AccessFault(409, "账号已存在，请直接登录。"); }
            Trips.seed(db, created.id());
            return created;
        });
        return issue(account, request, response);
    }

    @PostMapping("/auth/login")
    Account login(@RequestBody Credentials credentials, HttpServletRequest request, HttpServletResponse response) {
        protect();
        credentials.check();
        record Entry(Account account, String hash) {}
        Entry entry = db.one("SELECT id,login,team,secret FROM desk_users WHERE login=?",
                r -> new Entry(user(r), r.getString(4)), credentials.name);
        String[] parts = (entry == null ? id() + "." + id() + id() : entry.hash()).split("\\.");
        if (!MessageDigest.isEqual(derive(credentials.password, parts[0]), HexFormat.of().parseHex(parts[1])) || entry == null)
            throw new AccessFault(401, "账号或密码不正确。");
        return issue(entry.account(), request, response);
    }

    private Account issue(Account account, HttpServletRequest req, HttpServletResponse res) {
        db.execute("DELETE FROM desk_tickets WHERE expires<=? OR digest=?", now(), ticket(req));
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = HexFormat.of().formatHex(random);
        db.execute("INSERT INTO desk_tickets(digest,uid,expires) VALUES(?,?,?)",
                KnowledgeBase.digest(token.getBytes(UTF_8)), account.id(), now() + TTL.toMillis());
        setCookie(res, token, TTL);
        return account;
    }

    private void setCookie(HttpServletResponse res, String value, Duration age) {
        res.addHeader("Set-Cookie", ResponseCookie.from(cookie, value).path("/api").httpOnly(true)
                .sameSite("Strict").maxAge(age).build().toString());
    }

    @PostMapping("/auth/logout")
    void logout(HttpServletRequest req, HttpServletResponse res) {
        db.execute("DELETE FROM desk_tickets WHERE digest=?", ticket(req));
        setCookie(res, "", Duration.ZERO);
    }

    @GetMapping("/admin/users")
    List<Account> users(@RequestAttribute("account") Account actor) {
        actor.requireAdmin();
        return db.rows("SELECT id,login,team FROM desk_users ORDER BY created", Accounts::user);
    }

    record Team(String department) {}
    @PutMapping("/admin/users/{userId}/department")
    void assign(@RequestAttribute("account") Account actor, @PathVariable String userId, @RequestBody Team body) {
        actor.requireAdmin();
        if (body.department == null || !body.department.matches("[\\p{IsHan}a-zA-Z0-9 _.-]{0,32}"))
            throw new IllegalArgumentException("部门名最多 32 个字符。");
        if (db.execute("UPDATE desk_users SET team=? WHERE id=?", body.department.strip(), userId) != 1) throw AccessFault.missing();
    }
}
