package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.junit.jupiter.api.Test;

class CryptoTest {
    private static String scrypt(String password, String salt, int n, int r, int p) {
        byte[] key = Crypto.scrypt(password.getBytes(StandardCharsets.UTF_8), salt.getBytes(StandardCharsets.UTF_8), n, r, p, 64);
        return HexFormat.of().formatHex(key);
    }

    // RFC 7914, section 12
    @Test
    void scryptMatchesRfc7914Vectors() {
        assertEquals(
            "77d6576238657b203b19ca42c18a0497f16b4844e3074ae8dfdffa3fede21442"
                + "fcd0069ded0948f8326a753a0fc81f17e8d3e0fb2e0d3628cf35e20c38d18906",
            scrypt("", "", 16, 1, 1));
        assertEquals(
            "fdbabe1c9d3472007856e7190d01e9fe7c6ad7cbc8237830e77376634b373162"
                + "2eaf30d92e22a3886ff109279d9830dac727afb94a83ee6d8360cbdfa2cc0640",
            scrypt("password", "NaCl", 1024, 8, 16));
    }

    // RFC 9106, section 5.3: the library really computes Argon2id, version 0x13
    @Test
    void argon2idMatchesTheRfc9106Vector() {
        byte[] password = new byte[32];
        Arrays.fill(password, (byte) 1);
        byte[] salt = new byte[16];
        Arrays.fill(salt, (byte) 2);
        byte[] secret = new byte[8];
        Arrays.fill(secret, (byte) 3);
        byte[] data = new byte[12];
        Arrays.fill(data, (byte) 4);
        Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(3).withMemoryAsKB(32).withParallelism(4)
            .withSalt(salt).withSecret(secret).withAdditional(data)
            .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(parameters);
        byte[] tag = new byte[32];
        generator.generateBytes(password, tag);
        assertEquals("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659", HexFormat.of().formatHex(tag));
    }

    @Test
    void newPasswordsAreArgon2idWithTheRequiredParametersAndAUniqueSalt() {
        String one = Crypto.hashPassword("space-rocks-safe-2026");
        String two = Crypto.hashPassword("space-rocks-safe-2026");
        String[] parts = one.split("\\$");
        // "", argon2id, v=19, m=19456,t=2,p=1, salt, hash
        assertEquals("argon2id", parts[1]);
        assertEquals("v=19", parts[2]);
        assertEquals("m=19456,t=2,p=1", parts[3]);
        assertTrue(Crypto.ARGON_MEMORY_KIB >= 19 * 1024 && Crypto.ARGON_ITERATIONS == 2 && Crypto.ARGON_LANES == 1);
        assertEquals(16, Base64.getDecoder().decode(parts[4]).length);
        assertEquals(32, Base64.getDecoder().decode(parts[5]).length);
        assertNotEquals(one, two);
        assertNotEquals(one.split("\\$")[4], two.split("\\$")[4], "a new random salt every time");
        assertFalse(Crypto.needsRehash(one));

        Set<String> salts = new HashSet<>();
        for (int i = 0; i < 5; i++) salts.add(Crypto.hashPassword("same").split("\\$")[4]);
        assertEquals(5, salts.size());
    }

    @Test
    void argon2idHashesVerifyAndRejectWrongPasswordsAndDamagedHashes() {
        String hash = Crypto.hashPassword("space-rocks-safe-2026");
        assertTrue(Crypto.verifyPassword("space-rocks-safe-2026", "", hash));
        assertFalse(Crypto.verifyPassword("space-rocks-safe-2027", "", hash));
        assertFalse(Crypto.verifyPassword("", "", hash));
        assertFalse(Crypto.verifyPassword("space-rocks-safe-2026", "", hash.substring(0, hash.length() - 4)));
        assertFalse(Crypto.verifyPassword("space-rocks-safe-2026", "", hash.replace("$argon2id$v=19", "$argon2id$v=16")));
        // a row that asks for gigabytes is refused, not computed
        assertFalse(Crypto.verifyPassword("x", "", hash.replace("m=19456", "m=4000000")));
        assertFalse(Crypto.verifyPassword("x", "", "$argon2id$garbage"));
        // unicode and long passwords
        String unicode = Crypto.hashPassword("pässwörd-日本語-🚀-" + "x".repeat(100));
        assertTrue(Crypto.verifyPassword("pässwörd-日本語-🚀-" + "x".repeat(100), "", unicode));
    }

    @Test
    void anUnknownUsernameDummyHashCostsTheSameAsARealCheck() {
        long before = Crypto.HASHES.get();
        Crypto.verifyAgainstDummy("whatever-password");
        assertEquals(before + 1, Crypto.HASHES.get());
    }

    @Test
    void oldScryptHashesStillVerifyAndAreMarkedForRehashing() {
        String salt = Crypto.randomHex(16);
        assertEquals(32, salt.length());
        String hash = Crypto.hashLegacyPassword("space-rocks-safe-2026", salt);
        assertEquals(128, hash.length());
        assertTrue(Crypto.needsRehash(hash));
        assertFalse(Crypto.isArgon2(hash));
        assertTrue(Crypto.verifyPassword("space-rocks-safe-2026", salt, hash));
        assertFalse(Crypto.verifyPassword("space-rocks-safe-2027", salt, hash));
        assertFalse(Crypto.verifyPassword("space-rocks-safe-2026", salt, "not hex"));
        // weaker Argon2id parameters are upgraded too
        assertTrue(Crypto.needsRehash("$argon2id$v=19$m=4096,t=1,p=1$c2FsdHNhbHRzYWx0$AAAAAAAAAAAAAAAAAAAAAA"));
    }

    @Test
    void saltIsUsedAsItsUtf8BytesNotHexDecoded() {
        String salt = "00ff00ff00ff00ff00ff00ff00ff00ff";
        byte[] expected = Crypto.scrypt("pw-for-salt-test".getBytes(StandardCharsets.UTF_8), salt.getBytes(StandardCharsets.UTF_8), 16384, 8, 1, 64);
        assertEquals(HexFormat.of().formatHex(expected), Crypto.hashLegacyPassword("pw-for-salt-test", salt));
    }

    @Test
    void loneSurrogatesEncodeAsReplacementCharacter() {
        assertEquals("efbfbd61", HexFormat.of().formatHex(Crypto.utf8("\ud800a")));
    }

    // memory stays bounded: at most two hashes at a time, the rest wait their turn (or get a 503 after 5 s)
    @Test
    void manyHashesAtOnceAllFinishWithoutMoreThanTwoRunningTogether() throws Exception {
        // four at once is inside the queue bound (two running, six waiting): all of them are served, none turned away
        ExecutorService pool = Executors.newFixedThreadPool(4);
        long usedBefore = usedHeap();
        try {
            java.util.List<Future<Boolean>> results = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) results.add(pool.submit(() -> Crypto.verifyPassword("x", "", Crypto.hashPassword("x"))));
            for (Future<Boolean> result : results) assertTrue(result.get(60, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertTrue(Crypto.PEAK.get() >= 1 && Crypto.PEAK.get() <= 2, "peak " + Crypto.PEAK.get());
        System.out.printf("peak concurrent hashes %d; heap before %d MB, after four concurrent hash+verify pairs %d MB%n",
            Crypto.PEAK.get(), usedBefore >> 20, usedHeap() >> 20);
    }

    @Test
    void aBurstBeyondTheQueueGetsBusyAtOnceAndNeverRunsMoreThanTheSlots() throws Exception {
        int threads = 3 * (Crypto.HASH_SLOTS + Crypto.MAX_WAITING);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.List<Future<String>> results = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    try {
                        return Crypto.verifyPassword("x", "", Crypto.hashPassword("x")) ? "ok" : "wrong";
                    } catch (Errors.Failure e) {
                        return e.status + ":" + e.code;
                    }
                }));
            }
            go.countDown();
            int ok = 0;
            int busy = 0;
            for (Future<String> result : results) {
                String outcome = result.get(120, TimeUnit.SECONDS);
                if (outcome.equals("ok")) ok++;
                else if (outcome.equals("503:busy")) busy++;
                else throw new AssertionError("unexpected outcome " + outcome);
            }
            assertTrue(ok >= 1, "some requests are served");
            assertTrue(busy >= 1, "a burst beyond the queue is turned away, ok=" + ok + " busy=" + busy);
            assertTrue(Crypto.PEAK.get() <= Crypto.HASH_SLOTS, "peak " + Crypto.PEAK.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private static long usedHeap() {
        System.gc();
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    @Test
    void recoveryCodesAreRandomReadableAndHashedWithoutRegardToSpelling() {
        Set<String> codes = new HashSet<>();
        for (int i = 0; i < 50; i++) {
            String code = Crypto.randomRecoveryCode();
            assertTrue(code.matches("[A-Z2-9]{5}(-[A-Z2-9]{5}){3}"), code);
            assertFalse(code.matches(".*[01IO].*"), code);
            codes.add(code);
        }
        assertEquals(50, codes.size());
        String code = "ABCDE-FGHJK-MNPQR-STUVW";
        assertEquals(Crypto.recoveryHash(code), Crypto.recoveryHash("abcde fghjk mnpqr stuvw"));
        assertEquals(Crypto.recoveryHash(code), Crypto.recoveryHash("  ABCDEFGHJKMNPQRSTUVW "));
        assertNotEquals(Crypto.recoveryHash(code), Crypto.recoveryHash("ABCDE-FGHJK-MNPQR-STUVX"));
        assertEquals(64, Crypto.recoveryHash(code).length());
    }
}
