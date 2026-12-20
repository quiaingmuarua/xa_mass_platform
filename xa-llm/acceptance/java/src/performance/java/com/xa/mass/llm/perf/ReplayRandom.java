package com.xa.mass.llm.perf;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * MT19937 with the original workload's Python v2 integer and ASCII seed expansion.
 * Only used to replay the frozen schedule and delays, never for credentials.
 */
final class ReplayRandom {
    private final int[] state = new int[624];
    private int index = 624;
    ReplayRandom(int seed) { this(new int[] {seed}); }
    ReplayRandom(String seed) { this(words(seed.getBytes(UTF_8))); }
    private static int[] words(byte[] data) {
        byte[] digest = Data.hash("SHA-512", data);
        var buffer = ByteBuffer.allocate((data.length + 67) / 4 * 4).order(ByteOrder.BIG_ENDIAN);
        buffer.position(buffer.capacity() - data.length - 64);
        buffer.put(data).put(digest);
        int[] keys = new int[buffer.capacity() / 4];
        for (int i = 0; i < keys.length; i++)
            keys[i] = buffer.getInt(buffer.capacity() - 4 * i - 4);
        return keys;
    }

    private ReplayRandom(int[] keys) {
        state[0] = 19650218;
        for (int i = 1; i < 624; i++)
            state[i] = 1812433253 * mix(state[i - 1]) + i;
        int i = 1, j = 0;
        for (int k = Math.max(624, keys.length); k > 0; k--) {
            state[i] = (state[i] ^ mix(state[i - 1]) * 1664525) + keys[j] + j;
            if (++i == 624) {
                state[0] = state[623];
                i = 1;
            }
            if (++j == keys.length)
                j = 0;
        }

        for (int k = 623; k > 0; k--) {
            state[i] = (state[i] ^ mix(state[i - 1]) * 1566083941) - i;
            if (++i == 624) {
                state[0] = state[623];
                i = 1;
            }
        }

        state[0] = Integer.MIN_VALUE;
    }

    private int mix(int value) { return value ^ (value >>> 30); }
    private int next() {
        if (index == 624) {
            for (int i = 0; i < 624; i++) {
                int value = (state[i] & Integer.MIN_VALUE) | (state[(i + 1) % 624] & Integer.MAX_VALUE);
                state[i] = state[(i + 397) % 624] ^ (value >>> 1) ^ ((value & 1) == 0 ? 0 : 0x9908b0df);
            }
            index = 0;
        }

        int n = state[index++];
        n ^= n >>> 11;
        n ^= (n << 7) & 0x9d2c5680;
        n ^= (n << 15) & 0xefc60000;
        return n ^ (n >>> 18);
    }

    int below(int bound) {
        int bits = Integer.numberOfLeadingZeros(bound);
        int n;
        do {
            n = next() >>> bits;
        } while (n >= bound);
        return n;
    }

    double fraction() { return ((next() >>> 5) * 67108864.0 + (next() >>> 6)) / 9007199254740992.0; }
    void shuffle(int[] values) {
        for (int i = values.length - 1; i > 0; i--) {
            int j = below(i + 1), tmp = values[i];
            values[i] = values[j];
            values[j] = tmp;
        }
    }
}
