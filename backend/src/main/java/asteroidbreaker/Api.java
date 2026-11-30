package asteroidbreaker;

import asteroidbreaker.Errors.Failure;
import asteroidbreaker.Store.Auth;
import asteroidbreaker.Store.Credentials;
import asteroidbreaker.Store.LeaderboardRow;
import asteroidbreaker.Store.Rating;
import asteroidbreaker.Store.SaveRow;
import asteroidbreaker.Store.Stats;
import asteroidbreaker.Store.User;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class Api implements ErrorController {
    private static final Logger log = LoggerFactory.getLogger(Api.class);
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{3,24}");
    private static final Pattern BEARER = Pattern.compile("Bearer ([A-Za-z0-9_-]+)");
    private static final Pattern DISCOVERY = Pattern.compile("[a-z0-9-]{1,48}");
    private static final int MAX_SAVE_CHARS = 96_000;
    private static final long MINUTE = 60_000;

    private final Store store;
    private final Settings settings;
    private final PasswordPolicy passwords;
    private final Game game;
    /** Every request that checks or sets a password, per client address. */
    private final RateLimiter clients;
    /** Failed password checks (sign in, change, new recovery code, delete) per account: 10 per 15 minutes. */
    private final RateLimiter accountFailures = new RateLimiter(10, 15 * MINUTE);
    /** Account recovery is stricter: 10 attempts per hour per client and 5 failures per hour per account. */
    private final RateLimiter recoverClients = new RateLimiter(10, 60 * MINUTE);
    private final RateLimiter recoverFailures = new RateLimiter(5, 60 * MINUTE);
    /** GET /api/health runs a database query, so it is limited per client address (default 60 a minute). */
    private final RateLimiter healthChecks;
    /** Requests with a bearer token the database does not know (expired, signed out, made up), per client address. */
    private final RateLimiter badTokens;
    /** Cloud save writes per account (default 120 a minute); players at one school share an address, not an account. */
    private final RateLimiter saveWrites;
    private volatile boolean forwardedForLogged;

    Api(Store store, Settings settings, PasswordPolicy passwords, Game game) {
        this.store = store;
        this.settings = settings;
        this.passwords = passwords;
        this.game = game;
        this.clients = new RateLimiter(settings.authPerMinute(), MINUTE);
        this.healthChecks = new RateLimiter(settings.healthPerMinute(), MINUTE);
        this.badTokens = new RateLimiter(settings.badTokensPerMinute(), MINUTE);
        this.saveWrites = new RateLimiter(settings.savesPerMinute(), MINUTE);
    }

    /** Answers without touching the database, so it says the process is up even while the database is down. */
    @GetMapping("/api/live")
    ResponseEntity<String> live() {
        return Json.entity(200, Json.obj("ok", true));
    }

    @GetMapping("/api/health")
    ResponseEntity<String> health(HttpServletRequest request) {
        String from = clientAddress(request);
        if (!healthChecks.allow(from)) throw rateLimited("Too many health checks. Try again shortly.", healthChecks, from);
        store.ping();
        return Json.entity(200, Json.obj("ok", true));
    }

    @PostMapping("/api/auth/register")
    ResponseEntity<String> register(HttpServletRequest request) {
        limit(request);
        JsonNode body = body(request);
        String username = trim(text(body, "username"));
        String password = text(body, "password");
        if (!USERNAME.matcher(username).matches()) {
            throw new Failure(400, "Username must be 3-24 letters, numbers, or underscores.");
        }
        JsonNode accepted = body == null ? null : body.get("accepted");
        if (accepted == null || !accepted.isBoolean() || !accepted.booleanValue()) {
            throw new Failure(400, "You must accept the terms and the privacy policy, and be 13 or older, to create an account.", "terms_required");
        }
        requireStrong(password, username);
        User user = new User(Crypto.randomHex(16), username);
        String hash = Crypto.hashPassword(password);
        String recoveryCode = Crypto.randomRecoveryCode();
        try {
            // the salt column is only for old scrypt hashes; an Argon2id hash carries its own salt
            store.register(user, "", hash, Crypto.recoveryHash(recoveryCode));
        } catch (DuplicateKeyException e) {
            throw new Failure(409, "That username is already taken.");
        }
        return signedIn(user, store.createSession(user), recoveryCode, false);
    }

    @PostMapping("/api/auth/login")
    ResponseEntity<String> login(HttpServletRequest request) {
        limit(request);
        JsonNode body = body(request);
        String username = trim(text(body, "username"));
        String password = text(body, "password");
        String account = accountKey(username);
        throwIfLocked(accountFailures, account);
        Credentials row = findCredentials(username);
        // a missing user costs the same hash as a wrong password, so the time does not say which usernames exist
        boolean valid = false;
        if (password.length() <= 128) {
            if (row == null) Crypto.verifyAgainstDummy(password);
            else valid = Crypto.verifyPassword(password, row.salt(), row.passwordHash());
        }
        if (!valid) {
            accountFailures.record(account);
            throw new Failure(401, "Invalid username or password.");
        }
        accountFailures.reset(account);
        if (Crypto.needsRehash(row.passwordHash())) upgradeHash(row, password);
        return signedIn(row.user(), store.createSession(row.user()), null, row.mustChangePassword());
    }

    @PostMapping("/api/auth/logout")
    ResponseEntity<String> logout(HttpServletRequest request) {
        requireSession(request, true);
        String token = bearerToken(request);
        store.deleteSession(token);
        // the sockets that signed in with this session end with it; a match in progress is forfeited
        game.disconnectSession(Crypto.sha256Hex(token));
        return ResponseEntity.status(204).build();
    }

    @PostMapping("/api/auth/logout-all")
    ResponseEntity<String> logoutAll(HttpServletRequest request) {
        User user = requireSession(request, true).user();
        store.revokeSessions(user.id());
        game.disconnectAccount(user.id(), 4001, "session-ended");
        return ResponseEntity.status(204).build();
    }

    /** Needs the current password, which also clears a forced change. Every other session is signed out. */
    @PostMapping("/api/auth/password")
    ResponseEntity<String> changePassword(HttpServletRequest request) {
        limit(request);
        User user = requireSession(request, true).user();
        JsonNode body = body(request);
        String current = text(body, "currentPassword");
        String next = text(body, "newPassword");
        Credentials row = confirmPassword(user, current);
        requireStrong(next, user.username());
        if (next.equals(current)) throw new Failure(400, "Choose a password that is different from the current one.", "weak_password");
        String token = store.changePassword(user, row.passwordHash(), Crypto.hashPassword(next));
        if (token == null) throw new Failure(409, "Your password was changed somewhere else. Sign in again.", "conflict");
        // every older session is revoked, so every open socket of the account is signed out too
        game.disconnectAccount(user.id(), 4001, "session-ended");
        return Json.entity(200, Json.obj("token", token));
    }

    /** A signed-out user types the one-time recovery code instead of the password. The code is used up. */
    @PostMapping("/api/auth/recover")
    ResponseEntity<String> recover(HttpServletRequest request) {
        limit(request);
        String from = clientAddress(request);
        if (!recoverClients.allow(from)) throw rateLimited(recoverClients, from);
        JsonNode body = body(request);
        String username = trim(text(body, "username"));
        String code = text(body, "recoveryCode");
        String next = text(body, "newPassword");
        String account = accountKey(username);
        throwIfLocked(recoverFailures, account);
        Credentials row = findCredentials(username);
        // compared even when the user or the code is missing, so the answer and the time are the same
        String given = Crypto.recoveryHash(code.length() > 64 ? "" : code);
        String stored = row == null || row.recoveryHash() == null ? Crypto.recoveryHash(Crypto.randomHex(16)) : row.recoveryHash();
        if (!Crypto.sameHash(given, stored) || row == null || row.recoveryHash() == null) {
            recoverFailures.record(account);
            throw new Failure(401, "That username or recovery code is not right.", "invalid_recovery");
        }
        requireStrong(next, row.user().username());
        String newCode = Crypto.randomRecoveryCode();
        String token = store.recover(row.user(), row.recoveryHash(), Crypto.hashPassword(next), Crypto.recoveryHash(newCode));
        if (token == null) throw new Failure(401, "That username or recovery code is not right.", "invalid_recovery");
        recoverFailures.reset(account);
        game.disconnectAccount(row.user().id(), 4001, "session-ended");
        return signedIn(row.user(), token, newCode, false);
    }

    /** A new code replaces any earlier one; it is shown once and never stored in the clear. */
    @PostMapping("/api/auth/recovery-code")
    ResponseEntity<String> newRecoveryCode(HttpServletRequest request) {
        limit(request);
        User user = requireUser(request);
        confirmPassword(user, text(body(request), "password"));
        String code = Crypto.randomRecoveryCode();
        store.setRecoveryHash(user.id(), Crypto.recoveryHash(code));
        return Json.entity(200, Json.obj("recoveryCode", code));
    }

    /** Deletes the account and all of its data; see Store.deleteAccount for what happens to match history. */
    @DeleteMapping("/api/account")
    ResponseEntity<String> deleteAccount(HttpServletRequest request) {
        limit(request);
        User user = requireUser(request);
        confirmPassword(user, text(body(request), "password"));
        // sockets first, so a match in progress ends before its rows are removed
        game.disconnectAccount(user.id());
        store.deleteAccount(user.id());
        return ResponseEntity.status(204).build();
    }

    @GetMapping("/api/me")
    ResponseEntity<String> me(HttpServletRequest request) {
        User user = requireUser(request);
        return Json.entity(200, Json.obj("user", Json.obj("id", user.id(), "username", user.username())));
    }

    @GetMapping("/api/save")
    ResponseEntity<String> loadSave(HttpServletRequest request) {
        User user = requireUser(request);
        SaveRow row = store.findSave(user.id());
        if (row == null) throw new Failure(404, "No cloud save exists for this account.");
        // the stored payload is already JSON, so it is embedded as it is
        return Json.raw(200, "{\"save\":" + row.payload() + ",\"revision\":" + row.revision() + ",\"updatedAt\":" + row.updatedAt() + "}");
    }

    @PutMapping("/api/save")
    ResponseEntity<String> putSave(HttpServletRequest request) {
        User user = requireUser(request);
        if (!saveWrites.allow(user.id())) throw rateLimited("Too many saves. Try again shortly.", saveWrites, user.id());
        JsonNode body = body(request);
        JsonNode save = body == null ? null : body.get("save");
        JsonNode revisionNode = body == null ? null : body.get("revision");
        String payload = isSavePayload(save) ? stringify(save) : null;
        if (payload == null || payload.length() > MAX_SAVE_CHARS) {
            throw new Failure(400, "Save data is invalid or too large.");
        }
        double revisionValue = number(revisionNode);
        // the column is a 32-bit integer
        if (!(revisionValue >= 0 && revisionValue <= Integer.MAX_VALUE && revisionValue == Math.rint(revisionValue))) {
            throw new Failure(400, "A valid cloud revision is required.");
        }
        int revision = (int) revisionValue;
        long now = System.currentTimeMillis();
        Integer written = store.writeSave(user.id(), payload, revision, now);
        if (written == null) {
            return Json.entity(409, Json.obj("error", "Cloud save changed on another device.", "revision", store.currentRevision(user.id())));
        }
        return Json.entity(200, Json.obj("revision", written, "updatedAt", now));
    }

    @GetMapping("/api/pvp/stats")
    ResponseEntity<String> pvpStats(HttpServletRequest request) {
        User user = requireUser(request);
        Stats stats = store.stats(user.id());
        Rating rating = store.rating(user.id());
        return Json.entity(200, Json.obj(
            "wins", stats.wins(),
            "losses", stats.losses(),
            "rating", rating.rating(),
            "seasonRating", rating.seasonRating(),
            "season", rating.seasonKey()));
    }

    @GetMapping("/api/pvp/leaderboard")
    ResponseEntity<String> leaderboard(HttpServletRequest request) {
        requireUser(request);
        String season = Store.currentSeason();
        List<Object> players = new ArrayList<>();
        for (LeaderboardRow row : store.leaderboard(season)) {
            players.add(Json.obj("rank", players.size() + 1, "username", row.username(), "rating", row.rating()));
        }
        return Json.entity(200, Json.obj("season", season, "players", players));
    }

    /** Where the servlet container sends errors it raised itself, such as a malformed request line. */
    @RequestMapping("/error")
    ResponseEntity<String> error(HttpServletRequest request) {
        if (!(request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) instanceof Integer status)) {
            return Json.entity(404, Json.obj("error", "Not found."));
        }
        HttpStatus known = HttpStatus.resolve(status);
        return Json.entity(status, Json.obj("error", known == null ? "Request failed." : known.getReasonPhrase()));
    }

    // helpers

    private ResponseEntity<String> signedIn(User user, String token, String recoveryCode, boolean mustChangePassword) {
        Map<String, Object> body = Json.obj("token", token, "user", Json.obj("id", user.id(), "username", user.username()));
        if (recoveryCode != null) body.put("recoveryCode", recoveryCode);
        if (mustChangePassword) body.put("mustChangePassword", true);
        return Json.entity(200, body);
    }

    /** The signed-in user; an account that still has to choose a new password gets 403 instead. */
    private User requireUser(HttpServletRequest request) {
        return requireSession(request, false).user();
    }

    private Auth requireSession(HttpServletRequest request, boolean allowPasswordChange) {
        String token = bearerToken(request);
        Auth auth = null;
        if (token != null) {
            // each token the database has to look up costs a query: an address that keeps sending unknown ones waits
            String from = clientAddress(request);
            if (badTokens.blocked(from)) {
                throw rateLimited("Too many requests with an expired or invalid session. Try again shortly.", badTokens, from);
            }
            auth = store.authForToken(token);
            if (auth == null) badTokens.record(from);
        }
        if (auth == null) throw new Failure(401, "Sign in to use this feature.");
        if (auth.mustChangePassword() && !allowPasswordChange) {
            throw new Failure(403, "You need to choose a new password before you continue.", "password_change_required");
        }
        return auth;
    }

    /** Checks the password of a signed-in user (403, not 401: the session itself is fine) and counts a failure. */
    private Credentials confirmPassword(User user, String password) {
        String account = accountKey(user.username());
        throwIfLocked(accountFailures, account);
        Credentials row = store.findCredentials(user.username());
        if (row == null || password.length() > 128 || !Crypto.verifyPassword(password, row.salt(), row.passwordHash())) {
            accountFailures.record(account);
            throw new Failure(403, "That password is not right.", "wrong_password");
        }
        accountFailures.reset(account);
        return row;
    }

    private void requireStrong(String password, String username) {
        String reason = passwords.check(password, username);
        if (reason != null) throw new Failure(400, reason, "weak_password");
    }

    /** Replaces an old scrypt hash by an Argon2id one after a correct password; a failure here must not fail the login. */
    private void upgradeHash(Credentials row, String password) {
        try {
            store.rehash(row.user().id(), row.passwordHash(), Crypto.hashPassword(password));
        } catch (RuntimeException e) {
            log.warn("Could not upgrade a password hash: {}", e.getClass().getSimpleName());
        }
    }

    private static String accountKey(String username) {
        String key = username.toLowerCase(Locale.ROOT);
        return key.length() > 64 ? key.substring(0, 64) : key;
    }

    private static void throwIfLocked(RateLimiter failures, String account) {
        if (failures.blocked(account)) {
            throw new Failure(429, "Too many failed attempts for this account. Try again later.", "rate_limited", failures.retryAfterSeconds(account));
        }
    }

    private static Failure rateLimited(RateLimiter limiter, String key) {
        return rateLimited("Too many authentication attempts. Try again shortly.", limiter, key);
    }

    /** Every 429 says when to come back: the seconds left in the window that was used up. */
    private static Failure rateLimited(String message, RateLimiter limiter, String key) {
        return new Failure(429, message, "rate_limited", limiter.retryAfterSeconds(key));
    }

    /** Null for a username with a control character (NUL and the like): it cannot exist, and the database refuses it. */
    private Credentials findCredentials(String username) {
        for (int i = 0; i < username.length(); i++) {
            if (Character.isISOControl(username.charAt(i))) return null;
        }
        return store.findCredentials(username);
    }

    private static String bearerToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null) return null;
        var matcher = BEARER.matcher(header);
        return matcher.matches() ? matcher.group(1) : null;
    }

    private void limit(HttpServletRequest request) {
        String from = clientAddress(request);
        if (!clients.allow(from)) throw rateLimited(clients, from);
    }

    /** See ClientAddress: with TRUSTED_PROXIES proxies in front, the entry that many places from the right. */
    private String clientAddress(HttpServletRequest request) {
        String forwarded = String.join(",", Collections.list(request.getHeaders("X-Forwarded-For")));
        if (!forwardedForLogged && !forwarded.isEmpty()) {
            forwardedForLogged = true;
            // only the count, never an address: it shows whether TRUSTED_PROXIES matches the real proxy chain
            log.info("X-Forwarded-For has {} entries; TRUSTED_PROXIES is {}.", forwarded.split(",").length, settings.trustedProxies());
        }
        return ClientAddress.resolve(forwarded, request.getRemoteAddr(), settings.trustedProxies());
    }

    private static JsonNode body(HttpServletRequest request) {
        return (JsonNode) request.getAttribute(Edge.BODY);
    }

    /** A string field, or "" when it is missing or not a string. */
    private static String text(JsonNode body, String field) {
        JsonNode value = body == null ? null : body.get(field);
        return value != null && value.isTextual() ? value.textValue() : "";
    }

    /** String.prototype.trim: Unicode space separators and line terminators, not just ASCII blanks. */
    private static String trim(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isJsWhitespace(value.charAt(start))) start++;
        while (end > start && isJsWhitespace(value.charAt(end - 1))) end--;
        return value.substring(start, end);
    }

    private static boolean isJsWhitespace(char c) {
        return Character.getType(c) == Character.SPACE_SEPARATOR
            || (c >= '\t' && c <= '\r')
            || c == '\u2028' || c == '\u2029' || c == '\uFEFF';
    }

    /** NaN for anything that is not a JSON number. */
    private static double number(JsonNode node) {
        return node != null && node.isNumber() ? node.asDouble() : Double.NaN;
    }

    private static boolean nonNegative(JsonNode node) {
        double value = number(node);
        return Double.isFinite(value) && value >= 0;
    }

    private static String stringify(JsonNode node) {
        try {
            return Json.READER.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isSavePayload(JsonNode save) {
        if (save == null || !save.isObject()) return false;
        double version = number(save.get("v"));
        if (!(version == 1 || version == 2 || version == 3 || version == 4 || version == 5)) return false;
        if (!nonNegative(save.get("money")) || !nonNegative(save.get("lifetime")) || !nonNegative(save.get("sectorEarned"))) {
            return false;
        }
        // whole numbers such as 5.0 count as integers
        double sector = number(save.get("sector"));
        if (!(sector >= 0 && sector < 100 && sector == Math.rint(sector))) return false;
        JsonNode levels = save.get("levels");
        JsonNode won = save.get("won");
        if (levels == null || !levels.isObject() || won == null || !won.isBoolean()) return false;
        if (version == 4 || version == 5) {
            JsonNode discoveries = save.get("discoveries");
            if (discoveries == null || !discoveries.isArray() || discoveries.size() > 100) return false;
            for (JsonNode id : discoveries) {
                if (!id.isTextual() || !DISCOVERY.matcher(id.textValue()).matches()) return false;
            }
        }
        // the client repairs the contents, so only the shapes are checked here
        if (version == 5) {
            JsonNode company = save.get("company");
            JsonNode run = save.get("run");
            if (company == null || !company.isObject()) return false;
            return run != null && (run.isNull() || run.isObject());
        }
        return true;
    }
}
