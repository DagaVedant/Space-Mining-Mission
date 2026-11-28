package asteroidbreaker;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.generators.SCrypt;
import org.bouncycastle.crypto.params.Argon2Parameters;

/**
 * Passwords, tokens and ids. New passwords use Argon2id; the scrypt hashes the Node backend stored are still
 * verified and are replaced on the next successful login.
 */
final class Crypto {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder B64 = Base64.getEncoder().withoutPadding();
    // Node encodes a lone surrogate as U+FFFD; Java's default would write '?'
    private static final byte[] REPLACEMENT = {(byte) 0xEF, (byte) 0xBF, (byte) 0xBD};

    // Argon2id, OWASP minimum: 19 MiB of memory, 2 passes, 1 lane
    static final int ARGON_MEMORY_KIB = 19 * 1024;
    static final int ARGON_ITERATIONS = 2;
    static final int ARGON_LANES = 1;
    private static final int ARGON_SALT_BYTES = 16;
    private static final int ARGON_HASH_BYTES = 32;
    private static final String ARGON_PREFIX = "$argon2id$v=19$m=" + ARGON_MEMORY_KIB + ",t=" + ARGON_ITERATIONS + ",p=" + ARGON_LANES + "$";
    // Hashes run at most two at a time (about 19 MiB each), so a burst of logins cannot exhaust a 512 MB instance.
    // (One slot on a single CPU was tried: other routes got faster but fewer sign-ins finished, so it stays at two.)
    static final int HASH_SLOTS = 2;
    private static final long SLOT_WAIT_SECONDS = 5;
    // Only this many requests wait for a slot; the rest get the 503 at once instead of waiting up to 5 s for it. In a
    // flood test at 0.1 CPU (260 sign-ins at once) this turned 199 client timeouts into 9. It does not make the
    // server faster: the CPU is the limit there, and /api/live was slow in both cases.
    static final int MAX_WAITING = 6;
    private static final Semaphore SLOTS = new Semaphore(HASH_SLOTS);
    /** Hashes running plus requests waiting for a slot. */
    private static final AtomicInteger IN_FLIGHT = new AtomicInteger();
    /** Counts every password hash computed, so tests can see that an unknown username still costs a hash. */
    static final AtomicLong HASHES = new AtomicLong();
    /** Hashes running right now, and the most there have ever been at once (never above HASH_SLOTS). */
    private static final AtomicInteger RUNNING = new AtomicInteger();
    static final AtomicInteger PEAK = new AtomicInteger();

    /** A valid hash nobody knows the password of, verified when the username does not exist. */
    private static final String DUMMY = hashPassword(randomHex(24));

    private Crypto() {}

    static String randomHex(int bytes) {
        byte[] data = new byte[bytes];
        RANDOM.nextBytes(data);
        return HEX.formatHex(data);
    }

    static String randomToken() {
        byte[] data = new byte[32];
        RANDOM.nextBytes(data);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    // no 0, 1, I, O: the code is read and typed by people
    private static final String RECOVERY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    /** 20 characters of 5 bits each, 100 bits, shown as four groups. */
    static String randomRecoveryCode() {
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            if (i > 0 && i % 5 == 0) code.append('-');
            code.append(RECOVERY_ALPHABET.charAt(RANDOM.nextInt(RECOVERY_ALPHABET.length())));
        }
        return code.toString();
    }

    /** Hash of a recovery code as typed: case, dashes and spaces do not matter. A fast hash is enough for 100 random bits. */
    static String recoveryHash(String code) {
        StringBuilder clean = new StringBuilder();
        for (char c : code.toUpperCase(Locale.ROOT).toCharArray()) if (Character.isLetterOrDigit(c)) clean.append(c);
        return sha256Hex("recovery:" + clean);
    }

    static boolean sameHash(String a, String b) {
        return MessageDigest.isEqual(utf8(a), utf8(b));
    }

    static String sha256Hex(String value) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(utf8(value)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void acquireSlot() {
        if (IN_FLIGHT.incrementAndGet() > HASH_SLOTS + MAX_WAITING) {
            IN_FLIGHT.decrementAndGet();
            throw new Errors.Failure(503, "The server is busy. Try again shortly.", "busy");
        }
        boolean acquired = false;
        try {
            acquired = SLOTS.tryAcquire(SLOT_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (!acquired) IN_FLIGHT.decrementAndGet();
        }
        if (!acquired) throw new Errors.Failure(503, "The server is busy. Try again shortly.", "busy");
    }

    /** The counter goes down first, so a request that comes straight after this one is not counted twice. */
    private static void releaseSlot() {
        IN_FLIGHT.decrementAndGet();
        SLOTS.release();
    }

    private static void started() {
        HASHES.incrementAndGet();
        PEAK.accumulateAndGet(RUNNING.incrementAndGet(), Math::max);
    }

    static byte[] scrypt(byte[] password, byte[] salt, int n, int r, int p, int length) {
        acquireSlot();
        try {
            started();
            return SCrypt.generate(password, salt, n, r, p, length);
        } finally {
            RUNNING.decrementAndGet();
            releaseSlot();
        }
    }

    static byte[] argon2id(byte[] password, byte[] salt, int memoryKib, int iterations, int lanes, int length) {
        acquireSlot();
        try {
            started();
            Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(memoryKib)
                .withIterations(iterations)
                .withParallelism(lanes)
                .withSalt(salt)
                .build();
            Argon2BytesGenerator generator = new Argon2BytesGenerator();
            generator.init(parameters);
            byte[] out = new byte[length];
            generator.generateBytes(password, out);
            return out;
        } finally {
            RUNNING.decrementAndGet();
            releaseSlot();
        }
    }

    /** A new Argon2id hash with its own random salt: $argon2id$v=19$m=19456,t=2,p=1$salt$hash (standard encoding). */
    static String hashPassword(String password) {
        byte[] salt = new byte[ARGON_SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] hash = argon2id(utf8(password), salt, ARGON_MEMORY_KIB, ARGON_ITERATIONS, ARGON_LANES, ARGON_HASH_BYTES);
        return ARGON_PREFIX + B64.encodeToString(salt) + "$" + B64.encodeToString(hash);
    }

    /** scryptSync(password, salt, 64): N=16384, r=8, p=1, the salt string used as its own UTF-8 bytes. */
    static String hashLegacyPassword(String password, String salt) {
        return HEX.formatHex(scrypt(utf8(password), utf8(salt), 16384, 8, 1, 64));
    }

    static boolean isArgon2(String stored) {
        return stored != null && stored.startsWith("$argon2id$");
    }

    /** True for scrypt hashes and for Argon2id hashes made with weaker parameters than today's. */
    static boolean needsRehash(String stored) {
        return stored == null || !stored.startsWith(ARGON_PREFIX);
    }

    /** Checks a password against either kind of stored hash; the salt column is only used by scrypt hashes. */
    static boolean verifyPassword(String password, String salt, String stored) {
        return isArgon2(stored) ? verifyArgon2(password, stored) : verifyLegacy(password, salt, stored);
    }

    /** Costs as much as a real check, for a username that does not exist. */
    static void verifyAgainstDummy(String password) {
        verifyArgon2(password, DUMMY);
    }

    private static boolean verifyLegacy(String password, String salt, String expectedHex) {
        byte[] expected;
        try {
            expected = HEX.parseHex(expectedHex);
        } catch (IllegalArgumentException e) {
            return false;
        }
        byte[] candidate = scrypt(utf8(password), utf8(salt), 16384, 8, 1, 64);
        return MessageDigest.isEqual(candidate, expected);
    }

    private static boolean verifyArgon2(String password, String stored) {
        // $argon2id$v=19$m=..,t=..,p=..$salt$hash
        String[] parts = stored.split("\\$");
        if (parts.length != 6 || !parts[2].equals("v=19")) return false;
        try {
            String[] params = parts[3].split(",");
            int memory = Integer.parseInt(params[0].substring(2));
            int iterations = Integer.parseInt(params[1].substring(2));
            int lanes = Integer.parseInt(params[2].substring(2));
            // the value comes from our own database, but never let a bad row ask for gigabytes
            if (memory < 8 || memory > 64 * 1024 || iterations < 1 || iterations > 10 || lanes < 1 || lanes > 4) return false;
            byte[] salt = Base64.getDecoder().decode(parts[4]);
            byte[] expected = Base64.getDecoder().decode(parts[5]);
            if (expected.length < 16 || expected.length > 64) return false;
            byte[] candidate = argon2id(utf8(password), salt, memory, iterations, lanes, expected.length);
            return MessageDigest.isEqual(candidate, expected);
        } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            return false;
        }
    }

    static byte[] utf8(String value) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .replaceWith(REPLACEMENT)
                .encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
