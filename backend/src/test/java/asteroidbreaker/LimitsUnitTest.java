package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class LimitsUnitTest {
    @Test
    void aWindowAllowsTheLimitThenRefusesUntilItEnds() {
        AtomicLong now = new AtomicLong(1000);
        RateLimiter limiter = new RateLimiter(3, 60_000, now::get);
        assertTrue(limiter.allow("a") && limiter.allow("a") && limiter.allow("a"));
        assertFalse(limiter.allow("a"));
        assertTrue(limiter.allow("b"), "keys are independent");
        now.addAndGet(59_999);
        assertFalse(limiter.allow("a"));
        now.addAndGet(2);
        assertTrue(limiter.allow("a"), "a new window");
    }

    @Test
    void failuresAreCountedSeparatelyFromChecksAndCanBeReset() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter failures = new RateLimiter(2, 1000, now::get);
        assertFalse(failures.blocked("x"));
        failures.record("x");
        assertFalse(failures.blocked("x"));
        failures.record("x");
        assertTrue(failures.blocked("x"));
        failures.reset("x");
        assertFalse(failures.blocked("x"));
        failures.record("x");
        failures.record("x");
        now.set(1001);
        assertFalse(failures.blocked("x"), "expired");
    }

    @Test
    void retryAfterIsTheWholeSecondsLeftInTheWindowAndAtLeastOne() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter limiter = new RateLimiter(1, 60_000, now::get);
        assertEquals(1, limiter.retryAfterSeconds("unknown"));
        assertTrue(limiter.allow("a"));
        assertEquals(60, limiter.retryAfterSeconds("a"));
        now.set(1);
        assertEquals(60, limiter.retryAfterSeconds("a"), "a partly used second rounds up");
        now.set(30_000);
        assertEquals(30, limiter.retryAfterSeconds("a"));
        now.set(59_999);
        assertEquals(1, limiter.retryAfterSeconds("a"));
    }

    @Test
    void madeUpKeysCannotUseUnboundedMemory() {
        RateLimiter limiter = new RateLimiter(1, 3_600_000);
        // far more keys than the cap: the limiter keeps working and does not grow past it
        for (int i = 0; i < 100_000; i++) assertTrue(limiter.allow("key-" + i));
        assertTrue(limiter.allow("one-more"));
        assertTrue(limiter.size() <= 20_000, "size " + limiter.size());
    }

    @Test
    void expiredKeysAreForgottenByTheFirstRequestAfterTheirWindowAndLiveOnesAreKept() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter limiter = new RateLimiter(5, 1000, now::get);
        for (int i = 0; i < 100; i++) limiter.record("old-" + i);
        assertEquals(100, limiter.size());
        now.set(500);
        limiter.record("young");
        assertEquals(101, limiter.size(), "nothing has expired yet");
        now.set(1001);
        // a check of another key is enough: no timer and no database
        assertFalse(limiter.blocked("someone-else"));
        assertEquals(1, limiter.size(), "the 100 expired keys are gone, the live one stays");
        assertFalse(limiter.blocked("young"));
        now.set(1600);
        limiter.record("next");
        assertEquals(2, limiter.size(), "a sweep runs at most once per window: young expires only at the next one");
        now.set(2100);
        limiter.record("last");
        assertEquals(2, limiter.size(), "young is gone; next and last remain");
    }

    @Test
    void theClientIsTheEntryTheTrustedProxyAdded() {
        // one proxy: the last entry. Whatever the client put in front is ignored.
        assertEquals("203.0.113.9", ClientAddress.resolve("203.0.113.9", "10.1.1.1", 1));
        assertEquals("203.0.113.9", ClientAddress.resolve("6.6.6.6, 203.0.113.9", "10.1.1.1", 1));
        assertEquals("203.0.113.9", ClientAddress.resolve("1.1.1.1, 2.2.2.2,203.0.113.9", "10.1.1.1", 1));
        // two proxies: the second from the right, so the proxy that is not ours is skipped
        assertEquals("203.0.113.9", ClientAddress.resolve("6.6.6.6, 203.0.113.9, 172.70.1.1", "10.1.1.1", 2));
        assertEquals("2001:db8::1", ClientAddress.resolve("2001:db8::1", "10.1.1.1", 1));
        // no proxy configured: the header is ignored completely
        assertEquals("10.1.1.1", ClientAddress.resolve("203.0.113.9", "10.1.1.1", 0));
        // fewer entries than proxies, no header, or something that is not an address: the socket address
        assertEquals("10.1.1.1", ClientAddress.resolve("203.0.113.9", "10.1.1.1", 2));
        assertEquals("10.1.1.1", ClientAddress.resolve("", "10.1.1.1", 1));
        assertEquals("10.1.1.1", ClientAddress.resolve(null, "10.1.1.1", 1));
        assertEquals("10.1.1.1", ClientAddress.resolve("<script>", "10.1.1.1", 1));
        assertEquals("10.1.1.1", ClientAddress.resolve("a".repeat(100), "10.1.1.1", 1));
    }

    @Test
    void aLoggedPathCannotInjectLinesOrRunOn() {
        assertEquals("/api/health", RequestLog.safePath("/api/health"));
        assertEquals("/api/x%0AFAKE", RequestLog.safePath("/api/x%0AFAKE"));
        assertEquals("/api/x?FAKE?status?200", RequestLog.safePath("/api/x\nFAKE status=200"));
        assertEquals(120, RequestLog.safePath("/" + "a".repeat(500)).length());
        assertEquals("-", RequestLog.safePath(null));
    }
}
