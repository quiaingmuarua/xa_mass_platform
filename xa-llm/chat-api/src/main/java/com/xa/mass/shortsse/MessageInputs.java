package com.xa.mass.shortsse;

import com.xa.mass.server.task.call.TaskRpcStreamService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Instance-local bytes held during HTTP ingestion and the one-shot handoff to a verified route. */
final class MessageInputs {
    static final int MAX_REQUEST_BYTES = 32 * 1024 * 1024;
    private final int limit, total;
    private final AtomicLong used = new AtomicLong();

    MessageInputs(int limit, int total) {
        validate(limit, total);
        this.limit = limit;
        this.total = total;
    }

    static void validate(int limit, int total) {
        if (limit < 1 || limit > MAX_REQUEST_BYTES)
            throw new IllegalArgumentException("max-request-bytes requires 1.." + MAX_REQUEST_BYTES);
        if (total < limit || total > 256 * 1024 * 1024)
            throw new IllegalArgumentException("max-inflight-input-bytes must cover a request and be at most 268435456");
    }

    long used() { return used.get(); }

    private void reserve(int count) {
        long before;
        do {
            before = used.get();
            if (count > total - before) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "input_budget");
        } while (!used.compareAndSet(before, before + count));
    }

    final class Admission implements AutoCloseable {
        private int charge;

        byte[] read(HttpServletRequest request) throws IOException {
            long length = request.getContentLengthLong();
            if (length > limit) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            if (length >= 0) {
                reserve((int) length);
                charge = (int) length;
                var stream = request.getInputStream();
                var bytes = new byte[charge];
                if (stream.readNBytes(bytes, 0, charge) != charge || stream.read() != -1)
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                return bytes;
            }
            var stream = request.getInputStream();
            var buffer = new byte[Math.min(limit + 1, 8192)];
            var result = new ByteArrayOutputStream();
            int n;
            while ((n = stream.read(buffer, 0, Math.min(buffer.length, limit - charge + 1))) != -1) {
                if (n > limit - charge) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
                reserve(n);
                charge += n;
                result.write(buffer, 0, n);
            }
            return result.toByteArray();
        }

        // Both names are ASCII. An escaped request token can only be larger than its decoded name.
        void resize(int bytes) {
            if (bytes > limit) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            if (bytes > charge) reserve(bytes - charge);
            else used.addAndGet(bytes - charge);
            charge = bytes;
        }

        TaskRpcStreamService.PrivateInput transfer(Map<String, Object> fields) {
            return transfer(fields, null);
        }

        TaskRpcStreamService.PrivateInput transfer(Map<String, Object> fields, TaskRpcStreamService.Guard guard) {
            int bytes = charge;
            charge = 0;
            return new TaskRpcStreamService.PrivateInput(fields, () -> used.addAndGet(-bytes), guard);
        }

        @Override public void close() {
            if (charge > 0) used.addAndGet(-charge);
            charge = 0;
        }
    }
}
